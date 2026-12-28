"""yt-dlp download helper, bundled into the app via Chaquopy.

Download any supported link to a local file and return the on-disk path plus
probe info (duration/width/height) as JSON so the Kotlin side can build the
trim + aspect filter without a separate ffprobe pass.
"""
import json
import os
import re
import threading
import time
import urllib.error
import urllib.request

import sys


def _prefer_updated_engine():
    """Stage 5: use the engine EngineUpdater unpacked into filesDir/engine, if any.

    The bundled yt-dlp is frozen inside the APK, so a site change otherwise waits for a new
    build. The runtime copy sits earlier on sys.path and is ignored entirely when absent.
    """
    try:
        from com.chaquo.python import Python
        ctx = Python.getPlatform().getApplication()
        lib = os.path.join(str(ctx.getFilesDir()), "engine")
        if os.path.isdir(os.path.join(lib, "yt_dlp")) and lib not in sys.path:
            sys.path.insert(0, lib)
    except Exception:
        pass


_prefer_updated_engine()
import yt_dlp  # noqa: E402

_cancelled = False
_last_status = ""
_last_pct = -1
_last_t = 0.0
_progress_cb = None

# Per-job stop check, set on the thread that runs one download. Cancelling a single queue
# row must not abort the downloads running beside it, so the caller passes its own check
# instead of relying on the module-global _cancelled flag.
_job_state = threading.local()


def _set_cancel_check(cb):
    _job_state.cancel_check = cb


def _set_progress_cb(cb):
    """Per-job progress sink.

    `_progress_cb` is a module global, and downloads run in parallel: with three jobs in
    flight every job's percentages were written to the same slot and each poller read
    whichever job had written last — the log from a real device showed 22 %, 85 %, 23 %, 24 %
    interleaved inside one job. The callback belongs to the job's own thread.
    """
    _job_state.progress_cb = cb

_TWITTER_HOST = re.compile(
    r"(?:^|\.)(?:x\.com|twitter\.com|mobile\.twitter\.com|vxtwitter\.com|fxtwitter\.com)$",
    re.I,
)
_STATUS_RE = re.compile(r"(?:status|statuses|i/web/status)/(\d{5,})")


def set_cancelled(v):
    global _cancelled
    _cancelled = bool(v)


def get_status():
    return _last_status


class _Cancelled(Exception):
    pass


class NeedXLogin(Exception):
    pass


class NoVideoInTweet(Exception):
    pass


class XUnavailable(Exception):
    """X refused the request and it is not a cookie problem (private, deleted, rate limited)."""
    pass


_AUTH_HINTS = (
    "could not authenticate you",
    "could not authenticate",
    "auth_token",
    "unauthorized",
    "authentication",
    "sign in",
    "login required",
    "log in",
    "account is protected",
    "not authorized",
    "cookies",
)


def _is_auth_error(exc):
    """True when the failure smells like a cookie that X no longer accepts.

    A cookie file whose auth_token has expired makes **every** request fail
    ("Could not authenticate you") while guest access still works for public posts, so this
    is worth exactly one retry with the cookies removed.
    """
    low = str(exc).lower()
    if "no video" in low:
        return False
    return any(h in low for h in _AUTH_HINTS)


class HevcOnlyError(Exception):
    """Export path: only H.264 (avc1) is acceptable; source has none."""


class NoSingleFileError(Exception):
    """Merge is unavailable and the source has no progressive video+audio file."""


class IncompleteDownload(Exception):
    """The transfer ended early — a truncated file must never be reported as saved."""
    pass


def _verify_downloaded(path, info):
    """Reject a partial/short file before it can be handed to the app as a success.

    yt-dlp verifies Content-Length itself, but our own direct-download fallback and any
    close-delimited body it accepts do not, and the Kotlin save path used to trust the path
    blindly. Cutting the connection mid-transfer therefore produced "Saved" over a truncated
    file.
    """
    if not path or not os.path.isfile(path):
        raise FileNotFoundError("no file produced for %s" % path)
    base = os.path.basename(path)
    if base.endswith(".part") or ".part." in base:
        raise IncompleteDownload("Download incomplete (partial file)")
    size = os.path.getsize(path)
    if size < 1024:
        raise IncompleteDownload("Download incomplete (only %d bytes)" % size)
    exp = 0
    if isinstance(info, dict):
        exp = info.get("filesize") or info.get("filesize_approx") or 0
        if not exp:
            for f in (info.get("requested_formats") or []):
                if isinstance(f, dict):
                    exp += (f.get("filesize") or f.get("filesize_approx") or 0)
    try:
        exp = int(exp)
    except (TypeError, ValueError):
        exp = 0
    if exp > 0 and size * 10 < exp * 9:
        raise IncompleteDownload(
            "Download incomplete (%d of ~%d bytes) — the connection dropped" % (size, exp)
        )
    return size, exp


def _check_cancel():
    if _cancelled:
        raise _Cancelled("Cancelled")
    cb = getattr(_job_state, "cancel_check", None)
    if cb is not None:
        try:
            stopped = cb.invoke() if hasattr(cb, "invoke") else cb()
        except _Cancelled:
            raise
        except Exception:
            stopped = False
        if stopped:
            raise _Cancelled("Cancelled")


class _CancelAwareResponse:
    """Honor _cancelled between / during body reads after urlopen returns."""

    def __init__(self, resp):
        self._resp = resp

    def read(self, amt=None):
        _check_cancel()
        if amt is None:
            chunks = []
            while True:
                _check_cancel()
                part = self._resp.read(64 * 1024)
                if not part:
                    break
                chunks.append(part)
            _check_cancel()
            return b"".join(chunks)
        data = self._resp.read(amt)
        _check_cancel()
        return data

    def readline(self, *args, **kwargs):
        _check_cancel()
        data = self._resp.readline(*args, **kwargs)
        _check_cancel()
        return data

    def close(self):
        return self._resp.close()

    def __enter__(self):
        self._resp.__enter__()
        return self

    def __exit__(self, *exc):
        return self._resp.__exit__(*exc)

    def __iter__(self):
        return self

    def __next__(self):
        line = self.readline()
        if not line:
            raise StopIteration
        return line

    def __getattr__(self, name):
        return getattr(self._resp, name)


def _urlopen_cancellable(opener, *args, **kwargs):
    """Run urlopen off-thread so Cancel raises without waiting the full socket hang.

    In-flight socket still ends at socket_timeout; extract_info / GraphQL abort promptly.
    """
    _check_cancel()
    box = {"resp": None, "err": None}

    def run():
        try:
            box["resp"] = opener(*args, **kwargs)
        except Exception as e:
            box["err"] = e

    t = threading.Thread(target=run, daemon=True)
    t.start()
    while t.is_alive():
        t.join(0.2)
        if _cancelled:
            raise _Cancelled("Cancelled")
    if box["err"] is not None:
        _check_cancel()
        raise box["err"]
    _check_cancel()
    return _CancelAwareResponse(box["resp"])


class _AbortableYDL(yt_dlp.YoutubeDL):
    """urlopen is used for extract_info HTTP, not only progress_hooks."""

    def urlopen(self, req):
        return _urlopen_cancellable(super().urlopen, req)


def _emit(text):
    global _last_status
    _last_status = text
    cb = getattr(_job_state, "progress_cb", None) or _progress_cb
    if cb is None:
        return
    try:
        if hasattr(cb, "invoke"):
            cb.invoke(text)
        elif callable(cb):
            cb(text)
    except Exception:
        pass


def _human_bytes(n):
    try:
        n = int(n)
    except (TypeError, ValueError):
        return ""
    if n < 0:
        return ""
    if n < 1024:
        return "%d B" % n
    if n < 1024 * 1024:
        return "%d KB" % (n // 1024)
    if n < 1024 * 1024 * 1024:
        mb = n / (1024.0 * 1024.0)
        if mb >= 10:
            return "%d MB" % int(mb)
        return "%.1f MB" % mb
    return "%.2f GB" % (n / (1024.0 * 1024.0 * 1024.0))


_TRANSIENT_HINTS = (
    "timed out",
    "timeout",
    "connection reset",
    "connection aborted",
    "connection refused",
    "connection error",
    "remote end closed",
    "temporary failure in name resolution",
    "name or service not known",
    "network is unreachable",
    "no route to host",
    "getaddrinfo",
    "eof occurred",
    "incompleteread",
    "broken pipe",
    "ssl",
    "handshake",
    "unable to download webpage",
    "read timed out",
)


def _is_network_error(exc):
    """True when retrying later could plausibly succeed."""
    msg = str(exc).lower()
    if "certificate_verify" in msg or "certificate verify failed" in msg:
        return False
    return any(h in msg for h in _TRANSIENT_HINTS)


class NotEnoughSpace(Exception):
    """Disk full: permanent, never retried, reported with both numbers."""


SPACE_FLOOR = 512 * 1024 * 1024

# Network retries are bounded: a dead connection must fail in a truthful,
# finite time instead of sleeping forever in the queue.
MAX_NETWORK_RETRIES = 3
MAX_RETRY_DELAY_S = 20


def _quality_cap(quality):
    q = str(quality or "").strip().lower()
    if q in ("source", "best", "4k"):
        return 2160 if q == "4k" else None
    if q == "720p":
        return 720
    if q == "1080p":
        return 1080
    m = re.search(r"(\d{3,4})", q)
    return int(m.group(1)) if m else 1080


def export_format_spec(quality):
    """H.264-only format selector for Re-encode ON, honoring the chip cap.

    A 1080p portrait clip is 1080x1920: its long side is 1920, so a height-only
    gate would reject it. Accept either side at or below the cap.
    """
    cap = _quality_cap(quality)
    if cap is None:
        return "bv*[vcodec^=avc1]+ba/bv*[vcodec^=avc1]"
    h = "[height<=%d]" % cap
    w = "[width<=%d]" % cap
    return ("bv*[vcodec^=avc1]%s+ba/bv*[vcodec^=avc1]%s+ba/"
            "bv*[vcodec^=avc1]%s/bv*[vcodec^=avc1]%s") % (h, w, h, w)


SUBTITLE_EXTS = (".srt", ".vtt", ".ass", ".ssa", ".lrc")


def _stream_kind(f):
    """Return (has_video, has_audio) for one yt-dlp format dict.

    HLS/DASH extractors often emit audio-only renditions with acodec=None and
    video-only renditions with a blank vcodec. Trust the explicit "none" side.
    """
    v = (f.get("vcodec") or "").lower()
    a = (f.get("acodec") or "").lower()
    has_v = bool(v) and v != "none"
    has_a = bool(a) and a != "none"
    if not has_a and v == "none":
        has_a = True
    if not has_v and a == "none" and not v:
        has_v = True
    return has_v, has_a


def _split_pick_formats(meta, quality, export_enabled, prefer_single=False):
    """Pure format chooser for video-only + audio-only or one progressive file."""
    if not isinstance(meta, dict):
        return None
    if meta.get("_type") == "playlist":
        entries = [e for e in (meta.get("entries") or []) if isinstance(e, dict)]
        if not entries:
            return None
        meta = entries[0]
    formats = [f for f in (meta.get("formats") or []) if isinstance(f, dict) and f.get("url")]
    if not formats:
        return None
    cap = _quality_cap(quality)
    if str(quality or "").lower() in ("source", "best"):
        cap = None

    def ok_height(f):
        w = int(f.get("width") or 0)
        h = int(f.get("height") or 0)
        side = min(w, h) if w > 0 and h > 0 else h
        return cap is None or side <= 0 or side <= cap

    def ok_codec(f):
        if not export_enabled:
            return True
        return str(f.get("vcodec") or "").lower().startswith("avc1")

    vids = []
    auds = []
    combos = []
    for f in formats:
        has_v, has_a = _stream_kind(f)
        if has_v and not has_a and ok_height(f) and ok_codec(f):
            vids.append(f)
        elif has_a and not has_v:
            auds.append(f)
        elif has_v and has_a and ok_height(f) and ok_codec(f):
            combos.append(f)

    def vid_key(f):
        return (int(f.get("height") or 0), int(f.get("tbr") or 0),
                int(f.get("filesize") or f.get("filesize_approx") or 0))

    def combo_key(f):
        return (int(f.get("height") or 0), int(f.get("tbr") or 0),
                int(f.get("filesize") or f.get("filesize_approx") or 0))

    def aud_key(f):
        ext = str(f.get("ext") or "").lower()
        return (1 if ext in ("m4a", "mp4") else 0, int(f.get("abr") or f.get("tbr") or 0),
                int(f.get("filesize") or f.get("filesize_approx") or 0))

    vbest = max(vids, key=vid_key) if vids else None
    abest = max(auds, key=aud_key) if auds else None
    cbest = max(combos, key=combo_key) if combos else None
    if prefer_single:
        if cbest:
            return {"kind": "single", "format": cbest, "meta": meta}
        return {"kind": "none", "meta": meta}
    if vbest and abest:
        return {"kind": "split", "video": vbest, "audio": abest, "meta": meta}
    if cbest:
        return {"kind": "single", "format": cbest, "meta": meta}
    if export_enabled:
        usable_video = [f for f in formats if _stream_kind(f)[0] and ok_height(f)]
        if usable_video and not any(ok_codec(f) for f in usable_video):
            return {"kind": "hevc", "meta": meta}
    return None


def _subtitle_files(outdir, prefix):
    found = []
    try:
        names = os.listdir(outdir)
    except OSError:
        return found
    for name in names:
        if not name.startswith(prefix):
            continue
        if not name.lower().endswith(SUBTITLE_EXTS):
            continue
        p = os.path.join(outdir, name)
        if os.path.isfile(p) and os.path.getsize(p) > 0:
            found.append(p)
    return sorted(found)


def _free_bytes(path):
    try:
        st = os.statvfs(path)
        return st.f_bavail * st.f_frsize
    except (AttributeError, OSError):
        return None


def _space_guard(outdir, need_bytes):
    """Refuse before the disk is full, not after. `need_bytes` 0 = floor only."""
    free = _free_bytes(outdir)
    if free is None:
        return
    required = max(SPACE_FLOOR, int(need_bytes * 1.25)) if need_bytes > 0 else SPACE_FLOOR
    if free < required:
        raise NotEnoughSpace(
            "Not enough space — needs about %s, only %s free"
            % (_human_bytes(required), _human_bytes(free))
        )


def _hook_status_line(d):
    """Honest status. Never a numeric % unless total_bytes or estimate is known."""
    downloaded = d.get("downloaded_bytes") or 0
    try:
        downloaded = int(downloaded)
    except (TypeError, ValueError):
        downloaded = 0
    total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
    try:
        total = int(total)
    except (TypeError, ValueError):
        total = 0
    if total > 0:
        pct = int(downloaded * 100.0 / total)
        pct = max(0, min(100, pct))
        return "Downloading %d%%" % pct, pct
    human = _human_bytes(downloaded)
    if human and downloaded > 0:
        return "Downloading %s" % human, None
    return "Downloading…", None


def _hook(d):
    _check_cancel()
    # Publish the real title as soon as yt-dlp knows it, so the queue row stops showing the URL.
    if not getattr(_job_state, "title_sent", False):
        title = ((d.get("info_dict") or {}).get("title") or "").strip()
        if title:
            _job_state.title_sent = True
            _emit("TITLE:" + title.replace("\n", " ").replace("\r", " ")[:300])
    # Size-aware space check, once per job: yt-dlp knows the total only after probing.
    if not getattr(_job_state, "space_checked", False):
        total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
        try:
            total = int(total)
        except (TypeError, ValueError):
            total = 0
        if total > 0:
            _job_state.space_checked = True
            _space_guard(getattr(_job_state, "outdir", "."), total)
    if d.get("status") != "downloading":
        return
    text, pct = _hook_status_line(d)
    now = time.monotonic()
    # Throttle per job: a shared last_pct/last_t let one download suppress another's updates.
    last_pct = getattr(_job_state, "last_pct", -1)
    last_t = getattr(_job_state, "last_t", 0.0)
    if pct is not None:
        if pct < last_pct + 2 and (now - last_t) < 0.5 and pct < 100:
            return
        _job_state.last_pct = pct
        _job_state.last_t = now
        _emit(text)
        return
    if (now - last_t) < 0.5 and _last_status.startswith("Downloading"):
        return
    _job_state.last_t = now
    _emit(text)


def _twitter_status_id(url):
    try:
        from urllib.parse import urlparse
        p = urlparse(url)
        host = (p.netloc or "").split(":")[0].lower()
        if host.startswith("www."):
            host = host[4:]
        if not _TWITTER_HOST.search(host) and "twitter" not in host and host != "x.com":
            if not _STATUS_RE.search(url):
                return None
        m = _STATUS_RE.search(p.path or "")
        if m:
            return m.group(1)
    except Exception:
        pass
    m = _STATUS_RE.search(url or "")
    return m.group(1) if m else None


def _http_json(url, timeout=12):
    _check_cancel()
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 VideoDroid/1.4.2",
            "Accept": "application/json",
        },
    )
    with _urlopen_cancellable(urllib.request.urlopen, req, timeout=timeout) as resp:
        raw = resp.read()
        _check_cancel()
        return json.loads(raw.decode("utf-8", "replace"))


def _pick_twitter_mp4(media_item, quality):
    variants = []
    for src in (
        media_item.get("formats") or [],
        media_item.get("variants") or [],
    ):
        for v in src:
            if not isinstance(v, dict):
                continue
            u = v.get("url") or ""
            if ".mp4" not in u:
                continue
            br = v.get("bitrate") or 0
            try:
                br = int(br)
            except (TypeError, ValueError):
                br = 0
            variants.append((br, u))
    if not variants:
        u = media_item.get("url") or ""
        if ".mp4" in u:
            variants.append((0, u))
    if not variants:
        return None
    variants.sort()
    cap = {"720p": 2200000, "1080p": 5000000}.get(quality)
    if quality in ("best", "Source") or cap is None:
        return variants[-1][1]
    chosen = variants[0][1]
    for br, u in variants:
        if br <= cap:
            chosen = u
    return chosen


def _twitter_fallback_info(status_id, quality):
    """Resolve amplify/quoted video via public FxTwitter JSON. Never send cookies."""
    last_err = None
    data = None
    for base in (
        "https://api.fxtwitter.com/status/",
        "https://api.vxtwitter.com/Twitter/status/",
    ):
        _check_cancel()
        try:
            data = _http_json(base + status_id)
            break
        except urllib.error.HTTPError as e:
            # A blocked or rate-limited fallback service is not a login problem; let the
            # caller classify the real yt-dlp error instead of sending the owner to Settings.
            last_err = e
            continue
        except Exception as e:
            last_err = e
            continue
    if data is None:
        raise XUnavailable("X fallback service unavailable")

    tweet = data.get("tweet") if isinstance(data, dict) else None
    if tweet is None and isinstance(data, dict) and data.get("media_extended"):
        tweet = data
    if not isinstance(tweet, dict):
        raise NoVideoInTweet("No video in this tweet")

    media = tweet.get("media") or {}
    items = []
    if isinstance(media, dict):
        items.extend(media.get("videos") or media.get("all") or [])
    items.extend(tweet.get("media_extended") or [])
    videos = [m for m in items if isinstance(m, dict) and (
        m.get("type") in ("video", "gif") or ".mp4" in str(m.get("url") or "")
    )]
    if not videos:
        raise NoVideoInTweet("No video in this tweet")

    chosen = videos[0]
    mp4 = _pick_twitter_mp4(chosen, quality)
    if not mp4:
        raise NoVideoInTweet("No video in this tweet")
    return {
        "url": mp4,
        "duration": chosen.get("duration") or tweet.get("duration") or 0,
        "width": chosen.get("width") or 0,
        "height": chosen.get("height") or 0,
        "title": tweet.get("text") or tweet.get("altText") or "",
    }


def _download_direct(url, dest_base, duration=0, width=0, height=0, title=""):
    _check_cancel()
    dest = dest_base + ".mp4"
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "Mozilla/5.0 VideoDroid/1.4.2"},
    )
    with urllib.request.urlopen(req, timeout=20) as resp, open(dest, "wb") as out:
        total = 0
        try:
            total = int(resp.headers.get("Content-Length") or 0)
        except (TypeError, ValueError):
            total = 0
        got = 0
        last_emit = 0.0
        while True:
            _check_cancel()
            chunk = resp.read(64 * 1024)
            if not chunk:
                break
            out.write(chunk)
            got += len(chunk)
            now = time.monotonic()
            if total > 0 and (now - last_emit) >= 0.4:
                last_emit = now
                _emit("Downloading %d%%" % min(100, int(got * 100.0 / total)))
    if not os.path.isfile(dest) or os.path.getsize(dest) < 64:
        raise FileNotFoundError("no file produced")
    # urllib happily ends the read when the peer closes early; with a Content-Length that is
    # a truncated file, not a finished download.
    got = os.path.getsize(dest)
    if total > 0 and got < total:
        raise IncompleteDownload(
            "Download incomplete (%d of %d bytes) — the connection dropped" % (got, total)
        )
    return {
        "path": dest,
        "duration": duration or 0,
        "width": width or 0,
        "height": height or 0,
        "title": title or "",
        "size": got,
        "expected": total,
    }


def _classify_twitter_error(err, had_cookies):
    """Turn an X failure into the honest reason.

    Only messages that actually talk about authentication may say "Need X login" — a 401/403
    or a protected/deleted post used to be reported as a login problem, which sent the owner
    to the login screen for nothing (and, being permanent, the row never retried).
    """
    msg = str(err)
    low = msg.lower()
    if "cancel" in low:
        raise _Cancelled("Cancelled")
    authish = any(x in low for x in (
        "could not authenticate", "auth_token", "cookies", "sign in", "log in",
        "login required", "not authorized", "authentication",
    ))
    if authish:
        raise NeedXLogin("Need X login")
    if "no video" in low:
        raise NoVideoInTweet("No video in this tweet")
    if any(x in low for x in ("401", "403", "protected", "private", "not available",
                              "rate limit", "429", "suspended", "withheld")):
        raise XUnavailable(
            "X refused this request — the post may be private, deleted, or rate limited"
        )
    raise err


def download(url, quality, outdir, filename="source", cookiefile=None,
             export_enabled=False, progress=None, referer=None,
             user_agent=None, page_title=None, force_generic=False,
             cancel_check=None, audio_only=False, subs_mode="off", subs_lang="en",
             separate_streams=True, prefer_single=False):
    """Download one item.

    audio_only  -> take the best audio stream (m4a, else opus, else whatever exists) and
                   never touch the video pipeline; the caller saves it as an audio file.
    subs_mode   -> "off" | "auto" | "all". "auto" asks the site for its own/auto-generated
                    tracks in subtitleslangs; "all" asks for every language the site offers.
    subs_lang   -> preferred language tag (falls back to English inside the options).
    """
    if audio_only:
        # Audio only: m4a first (plays everywhere), then opus, then anything.
        fmt = "bestaudio[ext=m4a]/bestaudio[ext=opus]/bestaudio/best"
    elif export_enabled:
        # Export ON: H.264-REQUIRED, no any-codec fallback. The phone's ffmpeg
        # build cannot decode HEVC at all (rc=69 invalid data even in software),
        # so never download HEVC here — fail fast instead (1.6.25).
        # Honor each selected chip's cap: Source uncapped, 4K 2160, 1080p 1080,
        # 720p 720. The old code hard-capped every non-Source chip at 1080.
        fmt = export_format_spec(quality)
    else:
        # Export OFF: presets unchanged, may grab HEVC (no convert needed).
        fmt = {
            "best": "bv*[vcodec^=avc1][height<=1080]+ba/b[height<=1080]/b",
            "4K": "bv*[height<=2160]+ba/b",
            "1080p": "bv*[height<=1080]+ba/b[height<=1080]/bv*[height<=1080]/b",
            "720p": "bv*[height<=720]+ba/b[height<=720]/bv*[height<=720]/b",
            "Source": "bv*+ba/b",
        }.get("Source" if quality == "480p" else quality,
              "bv*[height<=1080]+ba/b[height<=1080]/bv*[height<=1080]/b")

    global _progress_cb, _last_status, _last_pct, _last_t
    _progress_cb = progress
    _set_progress_cb(progress)
    _job_state.outdir = outdir
    _job_state.space_checked = False
    _space_guard(outdir, 0)
    _set_cancel_check(cancel_check)
    _last_status = "Downloading..."
    _last_pct = -1
    _last_t = 0.0
    _check_cancel()

    cookie_ok = bool(cookiefile and os.path.isfile(cookiefile))
    twid = _twitter_status_id(url)

    opts = {
        "format": fmt,
        "outtmpl": os.path.join(outdir, filename + ".%(ext)s"),
        # Subtitles: yt-dlp embeds them during post-processing when the container allows it
        # (mp4/mkv), and leaves a .srt next to the file when it does not. Nothing is uploaded.
        "writesubtitles": subs_mode in ("all", "auto"),
        "writeautomaticsub": subs_mode in ("all", "auto"),
        "subtitleslangs": (["all"] if subs_mode == "all" else [subs_lang or "en"]),
        "subtitlesformat": "srt/best",
        "postprocessors": ([{"key": "FFmpegEmbedSubtitle", "already_have_subtitle": False}]
                           if subs_mode in ("all", "auto") and not audio_only else []),
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        # Never give up on a drop: the retry loop below waits for the network
        # to come back instead of failing the job.
        "retries": MAX_NETWORK_RETRIES,
        "fragment_retries": MAX_NETWORK_RETRIES,
        # Keep the .part file and resume it on retry/restart instead of
        # restarting the transfer from zero (where the server allows ranges).
        "continuedl": True,
        "nopart": False,
        # Generous enough to survive a tunnel / lift / handover without
        # declaring the connection dead.
        "socket_timeout": 30,
        "progress_hooks": [_hook],
        "merge_output_format": "mp4",
        "extractor_args": {
            "youtube": {"player_client": ["android", "ios", "web"]},
            "twitter": {"api": ["graphql"]},
        },
    }
    if cookie_ok:
        opts["cookiefile"] = cookiefile

    _headers = {}
    if referer:
        _headers["Referer"] = referer
        _parts = referer.split("/", 3)
        if len(_parts) >= 3:
            _headers["Origin"] = _parts[0] + "//" + _parts[2]
    if user_agent:
        _headers["User-Agent"] = user_agent
    if _headers:
        opts["http_headers"] = _headers
    if force_generic:
        # No extractor for this site: let yt-dlp's generic extractor try the page.
        opts["force_generic_extractor"] = True

    dest_base = os.path.join(outdir, filename)
    info = None
    ytdlp_err = None
    # Set when a stale cookie file was dropped for this job (see _extract).
    state = {"dropped_cookies": False}

    def _extract(format_spec, download=True, outtmpl=None, overrides=None):
        run_opts = dict(opts)
        if format_spec is None:
            run_opts.pop("format", None)
        else:
            run_opts["format"] = format_spec
        if outtmpl is not None:
            run_opts["outtmpl"] = outtmpl
        if overrides:
            run_opts.update(overrides)
        for key in [k for k, v in run_opts.items() if v is None]:
            run_opts.pop(key, None)
        _check_cancel()
        attempt = 0
        while True:
            try:
                with _AbortableYDL(run_opts) as ydl:
                    return ydl.extract_info(url, download=download)
            except (_Cancelled, NeedXLogin, NoVideoInTweet, XUnavailable):
                raise
            except Exception as exc:
                if "not enough space" in str(exc).lower():
                    # yt-dlp wraps hook exceptions in DownloadError; keep the numbers.
                    raise NotEnoughSpace(str(exc))
                if (
                    cookie_ok
                    and not state["dropped_cookies"]
                    and _is_auth_error(exc)
                ):
                    # The cookie file exists but X no longer accepts it. Every request fails
                    # while guest access still works for public posts, so drop the cookies for
                    # THIS job, try once more, and tell the caller so the stale file can be
                    # cleared instead of poisoning every future download.
                    state["dropped_cookies"] = True
                    run_opts.pop("cookiefile", None)
                    _emit("X login expired — retrying without it")
                    _check_cancel()
                    continue
                if _cancelled or not _is_network_error(exc):
                    raise
                attempt += 1
                if attempt > MAX_NETWORK_RETRIES:
                    _emit("No network after %d attempts" % MAX_NETWORK_RETRIES)
                    raise
                # 2, 4, 8 seconds — bounded; no infinite wait in the queue.
                delay = min(MAX_RETRY_DELAY_S, 2 ** attempt)
                _emit("Waiting for connection… (retry %d/%d)" % (attempt, MAX_NETWORK_RETRIES))
                time.sleep(delay)
                _check_cancel()

    def _split_pick(meta):
        """Pick video-only + audio-only, or one progressive file — never a merge."""
        return _split_pick_formats(meta, quality, export_enabled, prefer_single)

    def _produced(prefix):
        cands = []
        for name in os.listdir(outdir):
            if not name.startswith(prefix):
                continue
            if ".part" in name or name.endswith(".ytdl"):
                continue
            if name.lower().endswith(SUBTITLE_EXTS):
                continue
            p = os.path.join(outdir, name)
            if os.path.isfile(p):
                cands.append(p)
        if not cands:
            return None
        return max(cands, key=lambda p: os.path.getsize(p))

    def _download_exact(fmt_id, suffix, with_subs=False):
        _check_cancel()
        outtmpl = os.path.join(outdir, filename + suffix + ".%(ext)s")
        want_subs = bool(with_subs and subs_mode in ("all", "auto") and not audio_only)
        safe = {
            "outtmpl": outtmpl,
            "postprocessors": [],
            "writesubtitles": want_subs,
            "writeautomaticsub": want_subs,
            "subtitleslangs": (["all"] if subs_mode == "all" else [subs_lang or "en"]),
            "subtitlesformat": "srt/best",
        }
        safe.pop("merge_output_format", None)
        # _extract copies opts then updates overrides; remove merge_output_format too.
        run_over = dict(safe)
        run_over["merge_output_format"] = None
        _extract(fmt_id, download=True, overrides=run_over)
        # yt-dlp treats None as "no value"; remove the key for safety after copy.
        return _produced(filename + suffix + ".")

    def _split_result(choice):
        meta = choice.get("meta") or {}
        base = {
            "title": meta.get("title") or (page_title or ""),
            "duration": meta.get("duration") or 0,
            "stale_cookies": state["dropped_cookies"],
        }
        if choice["kind"] == "hevc":
            raise HevcOnlyError(
                "This source is HEVC-only. Cannot convert for %s on this phone. "
                "Try another source." % quality
            )
        if choice["kind"] == "none":
            raise NoSingleFileError(
                "No single-file version available. Merging is unavailable on this build."
            )
        if choice["kind"] == "single":
            f = choice["format"]
            _emit("Downloading (single file)...")
            want_subs = subs_mode in ("all", "auto") and not audio_only
            path = _download_exact(str(f["format_id"]), "", with_subs=want_subs)
            if not path:
                return None
            size, expected = _verify_downloaded(path, f)
            out = dict(base)
            out.update({
                "path": path,
                "width": int(f.get("width") or meta.get("width") or 0),
                "height": int(f.get("height") or meta.get("height") or 0),
                "size": size,
                "expected": expected,
                "subtitle_paths": _subtitle_files(outdir, filename + ".") if want_subs else [],
            })
            return out

        vf = choice["video"]
        af = choice["audio"]
        want_subs = subs_mode in ("all", "auto") and not audio_only
        _emit("Downloading video stream...")
        vpath = _download_exact(str(vf["format_id"]), ".video", with_subs=want_subs)
        if not vpath:
            return None
        subs = _subtitle_files(outdir, filename + ".video.") if want_subs else []
        _check_cancel()
        _emit("Downloading audio stream...")
        apath = _download_exact(str(af["format_id"]), ".audio")
        if not apath:
            return None
        _check_cancel()
        vsize, _ = _verify_downloaded(vpath, vf)
        asize, _ = _verify_downloaded(apath, af)
        expected = int(vf.get("filesize") or vf.get("filesize_approx") or 0) + \
            int(af.get("filesize") or af.get("filesize_approx") or 0)
        out = dict(base)
        out.update({
            "path": vpath,
            "video_path": vpath,
            "audio_path": apath,
            "merge_required": True,
            "width": int(vf.get("width") or meta.get("width") or 0),
            "height": int(vf.get("height") or meta.get("height") or 0),
            "size": vsize + asize,
            "expected": expected,
            "subtitle_paths": subs,
        })
        return out

    if separate_streams and not audio_only:
        try:
            meta_info = _extract(None, download=False)
            choice = _split_pick(meta_info)
            if choice is not None:
                picked = _split_result(choice)
                if picked is not None:
                    return json.dumps(picked)
        except (_Cancelled, NeedXLogin, NoVideoInTweet, XUnavailable,
                NotEnoughSpace, HevcOnlyError, NoSingleFileError):
            raise
        except Exception:
            # Metadata probing is optional; fall through to the legacy path for
            # odd extractors that only work when downloading.
            pass

    try:
        info = _extract(fmt)
    except (_Cancelled, NeedXLogin, NoVideoInTweet):
        raise
    except Exception as e:
        low = str(e).lower()
        if "format is not available" in low:
            # A format filter can only match metadata yt-dlp actually has. A direct MP4,
            # a generic-extractor result or many HLS manifests report no vcodec/height, so
            # "bv*[vcodec^=avc1][height<=1080]" matches nothing and yt-dlp answers
            # "Requested format is not available" — which is NOT a codec verdict. Retry
            # without the codec gate and let the encode stage judge; only a source that
            # actually reports HEVC may be reported as HEVC-only (2.1.4).
            last_err = e
            for alt in ("best*/bv*+ba/b", None):
                try:
                    info = _extract(alt)
                    break
                except (_Cancelled, NeedXLogin, NoVideoInTweet):
                    raise
                except Exception as e2:
                    last_err = e2
                    if "format is not available" not in str(e2).lower():
                        # A real failure (network, geo, auth) — do not mask it with a
                        # codec story, and let the Twitter classifier see it.
                        break
            if info is None:
                alt_msg = str(last_err).lower()
                if export_enabled and any(
                    t in alt_msg for t in ("hevc", "hev1", "h265", "h.265")
                ):
                    raise HevcOnlyError(
                        "This source is HEVC-only. Cannot convert for %s on this phone. "
                        "Try another source." % quality
                    )
                ytdlp_err = last_err
        else:
            ytdlp_err = e
        if ytdlp_err is not None:
            if twid:
                try:
                    _classify_twitter_error(ytdlp_err, cookie_ok)
                except (NeedXLogin, NoVideoInTweet, _Cancelled):
                    pass
                except Exception:
                    pass
            else:
                raise ytdlp_err

    if info is None and twid:
        _check_cancel()
        try:
            fb = _twitter_fallback_info(twid, quality)
            return json.dumps(_download_direct(
                fb["url"], dest_base,
                duration=fb.get("duration") or 0,
                width=fb.get("width") or 0,
                height=fb.get("height") or 0,
                title=fb.get("title") or "",
            ))
        except (_Cancelled, NeedXLogin, NoVideoInTweet):
            raise
        except Exception:
            if ytdlp_err is not None:
                _classify_twitter_error(ytdlp_err, cookie_ok)
            raise NoVideoInTweet("No video in this tweet")

    if info is None and ytdlp_err is not None:
        raise ytdlp_err

    _check_cancel()
    for f in sorted(os.listdir(outdir)):
        if f.startswith(filename + "."):
            dest = os.path.join(outdir, f)
            # Never report a truncated or partial file as a success.
            size, expected = _verify_downloaded(dest, info)
            return json.dumps({
                "path": dest,
                "duration": (info or {}).get("duration") or 0,
                "width": (info or {}).get("width") or 0,
                "height": (info or {}).get("height") or 0,
                "title": (info or {}).get("title") or (page_title or ""),
                "size": size,
                "expected": expected,
                "stale_cookies": state["dropped_cookies"],
            })
    if twid:
        raise NoVideoInTweet("No video in this tweet")
    raise FileNotFoundError("no file produced for " + url)


# --- preview -----------------------------------------------------------------------------
# Read-only: resolve one progressive stream so the app can show a frame-accurate preview
# before committing to a download. Nothing is written, no job state is touched.

def download_single(url, quality, outdir, filename="source", cookiefile=None,
                    export_enabled=False, progress=None, referer=None,
                    user_agent=None, page_title=None, force_generic=False,
                    cancel_check=None):
    """Safe fallback after a failed merge: download the best pre-merged single file."""
    return download(
        url, quality, outdir, filename=filename, cookiefile=cookiefile,
        export_enabled=export_enabled, progress=progress, referer=referer,
        user_agent=user_agent, page_title=page_title, force_generic=force_generic,
        cancel_check=cancel_check, separate_streams=True, prefer_single=True,
    )


def _preview_headers(fmt, info):
    h = dict(fmt.get("http_headers") or {})
    for k, v in (info.get("http_headers") or {}).items():
        h.setdefault(k, v)
    return {str(k): str(v) for k, v in h.items() if v}


def probe(url, quality="1080p", cookiefile=None):
    """Return a JSON string: {ok, url, height, ext, title, duration, headers, error}."""
    def fail(msg):
        clean = str(msg or "").replace("\x1f", " ").replace("\x1e", " ").replace("\n", " ")
        return "\x1f".join(["0", clean[:300]])

    try:
        want = 1080
        m = re.search(r"(\d{3,4})", str(quality or ""))
        if m:
            want = int(m.group(1))
        elif str(quality or "").lower() in ("source", "best", "4k"):
            want = 100000  # Source: no height cap
    except (TypeError, ValueError):
        want = 1080

    opts = {
        "quiet": True,
        "no_warnings": True,
        "noplaylist": True,
        "skip_download": True,
        "socket_timeout": 20,
        "extract_flat": False,
    }
    if cookiefile:
        opts["cookiefile"] = cookiefile
    try:
        with yt_dlp.YoutubeDL(opts) as ydl:
            info = ydl.extract_info(url, download=False)
    except Exception as exc:  # noqa: BLE001 - reported verbatim to the sheet
        return fail(str(exc)[:300] or "Could not read that link")

    if not info:
        return fail("Could not read that link")
    if info.get("_type") == "playlist":
        entries = [e for e in (info.get("entries") or []) if e]
        if not entries:
            return fail("Nothing playable in that link")
        info = entries[0]

    def pick(progressive_only):
        chosen = None
        for f in info.get("formats") or []:
            if not f.get("url"):
                continue
            if (f.get("vcodec") or "") in ("", "none"):
                continue
            if progressive_only and (f.get("acodec") or "") in ("", "none"):
                continue
            proto = str(f.get("protocol") or "").lower()
            if "m3u8" in proto:
                continue  # HLS needs a playlist reader; the preview plays a plain URL
            h = f.get("height") or 0
            if h and want and h > want:
                continue
            if chosen is None or (f.get("height") or 0) > (chosen.get("height") or 0):
                chosen = f
        return chosen

    # Prefer a stream that carries its own sound; fall back to video-only (silent) because
    # YouTube and most modern sites only offer separate audio/video for anything above 360p.
    best = pick(True) or pick(False)
    if best is None:
        return fail("This link has no stream the preview can play — download it instead")
    muted = (best.get("acodec") or "") in ("", "none")

    # Flat record, unit-separator delimited: parsing it needs no JSON library on the Kotlin
    # side, so the parse is covered by plain JVM unit tests.
    hdrs = ";".join("%s=%s" % (k, v) for k, v in _preview_headers(best, info).items())
    clean = lambda t: str(t or "").replace("\x1f", " ").replace("\x1e", " ").replace("\n", " ")
    return "\x1f".join([
        "1",
        str(int(best.get("height") or 0)),
        "1" if muted else "0",
        clean(info.get("title")),
        str(int(info.get("duration") or 0)),
        clean(hdrs),
        clean(best["url"]),
    ])
