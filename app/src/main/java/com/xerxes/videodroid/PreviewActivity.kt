package com.xerxes.videodroid

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView

/**
 * Look before you commit: plays the exact stream the download will read, so a wrong link is
 * caught in three seconds instead of after a 400 MB download.
 *
 * Resolving happens in the engine (`dl.probe`), which is read-only and writes nothing.
 */
class PreviewActivity : Activity() {

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var status: TextView
    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        val quality = intent.getStringExtra(EXTRA_QUALITY) ?: "1080p"

        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(32, 40, 32, 40)
            text = "Reading the link…"
        }
        playerView = PlayerView(this).apply {
            useController = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
            setBackgroundColor(Color.BLACK)
            visibility = ViewGroup.VISIBLE
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(
                playerView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0).apply { weight = 1f },
            )
            addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val frame = FrameLayout(this).apply { addView(root) }
        setContentView(frame)
        playerView.visibility = ViewGroup.INVISIBLE

        if (url.isEmpty()) {
            status.text = "No link to preview"
            return
        }
        probe(url, quality)
    }

    private fun probe(url: String, quality: String) {
        Thread {
            val raw = runCatching {
                val py = com.chaquo.python.Python.getInstance()
                val module = py.getModule("dl")
                module.callAttr("probe", url, quality, XCookies.pathOrNull(this)).toString()
            }.getOrElse { t -> "\u001f" + (t.message ?: "Could not read that link") }
            ui.post { apply(PreviewProbe.parse(raw)) }
        }.start()
    }

    private fun apply(outcome: PreviewProbe.Outcome) {
        when (outcome) {
            is PreviewProbe.Outcome.Fail -> {
                playerView.visibility = ViewGroup.INVISIBLE
                status.text = outcome.message
            }
            is PreviewProbe.Outcome.Ok -> {
                val clip = outcome.clip
                val caption = PreviewProbe.caption(clip)
                status.text = if (caption.isEmpty()) clip.title else "${clip.title}\n$caption"
                play(clip)
            }
        }
    }

    private fun play(clip: PreviewProbe.Clip) {
        val dataSource = DefaultHttpDataSource.Factory().apply {
            if (clip.headers.isNotEmpty()) setDefaultRequestProperties(clip.headers)
        }
        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
            .build()
        player = exo
        playerView.player = exo
        playerView.visibility = ViewGroup.VISIBLE
        exo.setMediaItem(MediaItem.fromUri(clip.url))
        exo.prepare()
        exo.playWhenReady = true
        exo.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                status.text = "Preview could not play this stream — download it instead"
            }
        })
    }

    override fun onStop() {
        player?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_QUALITY = "quality"

        fun start(ctx: Context, url: String, quality: String) {
            ctx.startActivity(
                Intent(ctx, PreviewActivity::class.java)
                    .putExtra(EXTRA_URL, url)
                    .putExtra(EXTRA_QUALITY, quality)
            )
        }
    }
}
