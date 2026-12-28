"""Deterministic unit checks for dl.py quality/retry rules (no network)."""
import importlib.util
import os
import sys
import types
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))))
DL_PATH = os.path.join(ROOT, "app", "src", "main", "python", "dl.py")


def load_dl():
    if "yt_dlp" not in sys.modules:
        mod = types.ModuleType("yt_dlp")

        class YoutubeDL:
            def __init__(self, *a, **k):
                pass

        mod.YoutubeDL = YoutubeDL
        mod.utils = types.SimpleNamespace()
        sys.modules["yt_dlp"] = mod
    spec = importlib.util.spec_from_file_location("videodroid_dl_test", DL_PATH)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class DlAuditTest(unittest.TestCase):
    def test_quality_caps_honor_each_chip(self):
        dl = load_dl()
        self.assertIsNone(dl._quality_cap("Source"))
        self.assertEqual(2160, dl._quality_cap("4K"))
        self.assertEqual(1080, dl._quality_cap("1080p"))
        self.assertEqual(720, dl._quality_cap("720p"))

    def test_export_spec_contains_selected_cap(self):
        dl = load_dl()
        self.assertIn("[height<=720]", dl.export_format_spec("720p"))
        self.assertIn("[width<=720]", dl.export_format_spec("720p"))
        self.assertIn("[height<=2160]", dl.export_format_spec("4K"))
        self.assertNotIn("height<=", dl.export_format_spec("Source"))
        self.assertIn("vcodec^=avc1", dl.export_format_spec("Source"))

    def test_hls_audio_only_with_unknown_acodec_is_audio(self):
        dl = load_dl()
        self.assertEqual((False, True), dl._stream_kind({"vcodec": "none", "acodec": None}))
        self.assertEqual((True, False), dl._stream_kind({"vcodec": None, "acodec": "none"}))
        self.assertEqual((False, True), dl._stream_kind({"vcodec": None, "acodec": "mp4a.40.2"}))

    def test_portrait_1080x1920_selected_for_1080p_not_720p(self):
        dl = load_dl()
        meta = {"formats": [
            {"format_id": "vp", "url": "https://x/v.mp4", "width": 1080, "height": 1920,
             "vcodec": "avc1.640028", "acodec": "none"},
            {"format_id": "ap", "url": "https://x/a.m4a", "vcodec": "none",
             "acodec": None, "ext": "m4a", "abr": 128},
        ]}
        picked = dl._split_pick_formats(meta, "1080p", False)
        self.assertIsNotNone(picked)
        self.assertEqual("split", picked["kind"])
        self.assertEqual("vp", picked["video"]["format_id"])
        self.assertIsNone(dl._split_pick_formats(meta, "720p", False))

    def test_subtitle_files_are_kept_apart_from_media(self):
        dl = load_dl()
        import tempfile
        with tempfile.TemporaryDirectory() as d:
            open(os.path.join(d, "source.video.mp4"), "wb").write(b"video")
            open(os.path.join(d, "source.video.en.srt"), "w", encoding="utf-8").write("1\n00:00:00,000 --> 00:00:01,000\nhi\n")
            open(os.path.join(d, "source.video.id.srt"), "w", encoding="utf-8").write("1\n")
            got = [os.path.basename(p) for p in dl._subtitle_files(d, "source.video.")]
            self.assertEqual(["source.video.en.srt", "source.video.id.srt"], got)

    def test_retries_are_finite(self):
        dl = load_dl()
        self.assertEqual(3, dl.MAX_NETWORK_RETRIES)
        with open(DL_PATH, encoding="utf-8") as f:
            src = f.read()
        self.assertNotIn('"retries": float("inf")', src)
        self.assertNotIn('"fragment_retries": float("inf")', src)


if __name__ == "__main__":
    unittest.main()
