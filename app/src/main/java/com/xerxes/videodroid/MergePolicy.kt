package com.xerxes.videodroid

/** Pure rules for the split-stream merge path (unit-testable without FFmpeg). */
object MergePolicy {
    /**
     * MP4 only when both fragments are MP4-family; anything else (webm/opus, mkv,
     * unknown) goes into Matroska so `-c copy` never produces a broken MP4.
     */
    fun containerFor(videoName: String, audioName: String): String {
        fun ext(n: String) = n.substringAfterLast('.', "").lowercase()
        val v = ext(videoName)
        val a = ext(audioName)
        val mp4Video = v in setOf("mp4", "m4v", "mov")
        val mp4Audio = a in setOf("m4a", "mp4", "aac", "mov")
        return if (mp4Video && mp4Audio) "mp4" else "mkv"
    }

    /** Build ffmpeg args: copy both streams, no shell, explicit stream mapping. */
    fun muxArgs(videoPath: String, audioPath: String, outputPath: String, container: String): Array<String> {
        val args = mutableListOf(
            "-y", "-v", "error",
            "-i", videoPath,
            "-i", audioPath,
            "-map", "0:v:0",
            "-map", "1:a:0",
            "-c", "copy",
        )
        if (container == "mp4") args.addAll(listOf("-movflags", "+faststart"))
        args.add(outputPath)
        return args.toTypedArray()
    }

    /** Build ffmpeg args to add downloaded subtitle files to a merged video. */
    fun subtitleArgs(
        videoPath: String,
        subtitlePaths: List<String>,
        outputPath: String,
        container: String,
    ): Array<String> {
        val args = mutableListOf(
            "-y", "-v", "error",
            "-i", videoPath,
        )
        for (s in subtitlePaths) args.addAll(listOf("-i", s))
        args.addAll(listOf("-map", "0:v:0", "-map", "0:a:0"))
        for (i in subtitlePaths.indices) args.addAll(listOf("-map", "${i + 1}:0"))
        args.addAll(listOf(
            "-c", "copy",
            "-c:s", if (container == "mp4") "mov_text" else "srt",
        ))
        subtitlePaths.forEachIndexed { i, p ->
            val token = p.substringBeforeLast('.').substringAfterLast('.')
            if (token.length in 2..3 && token.all { it.isLetterOrDigit() }) {
                args.addAll(listOf("-metadata:s:s:$i", "language=$token"))
            }
        }
        if (container == "mp4") args.addAll(listOf("-movflags", "+faststart"))
        args.add(outputPath)
        return args.toTypedArray()
    }

    /** Height actually produced, used for the filename instead of the requested chip. */
    fun heightTag(actualHeight: Int, fallbackQuality: String): String {
        if (actualHeight > 0) return "${actualHeight}p"
        val q = fallbackQuality.trim()
        if (q.equals("source", true)) return "source"
        val digits = q.filter { it.isDigit() }
        return if (digits.isNotEmpty()) "${digits}p" else q.replace(" ", "")
    }

    fun isPermanentPackagingError(message: String): Boolean {
        val m = message.lowercase()
        return m.contains("ffmpeg is not installed") ||
            m.contains("requested merging") ||
            m.contains("merge failed") ||
            m.contains("couldn't combine video and audio") ||
            m.contains("could not merge")
    }
}
