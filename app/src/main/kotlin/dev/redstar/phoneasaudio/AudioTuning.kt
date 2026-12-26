package dev.redstar.phoneasaudio

/** Independent user settings. Zero means automatic only for the hardware-dependent
 * fields; a zero feedback limit explicitly turns off adaptive USB clock trim. */
data class AudioTuning(
    val prebufferMs: Int = 100,
    val playbackMs: Int = 140,
    val queueMs: Int = 160,
    val recordMs: Int = 40,
    val lowLatency: Boolean = false,
    val gameUsage: Boolean = false,
    val blockFrames: Int = 0,
    val capturePeriods: Int = 0,
    val playbackPeriods: Int = 0,
    val requests: Int = 0,
    val pollMs: Int = 0,
    val micBlocks: Int = 4,
    val feedbackPpm: Int = 500,
) {
    private fun block(q: AudioQuality) = if (blockFrames == 0) q.blockFrames else blockFrames

    // Aim for the previous ~40 ms ALSA ring when a period count isn't specified.
    private fun autoPeriods(q: AudioQuality, frames: Int) =
        ((q.framesForMs(40) + frames / 2) / frames).coerceIn(4, 16)

    fun maxPollMs(quality: AudioQuality): Int {
        // Also called from an editor while the user is typing invalid values.
        val frames = block(quality).coerceIn(1, 480)
        val auto = autoPeriods(quality, frames)
        val periods = minOf(if (capturePeriods == 0) auto else capturePeriods,
            if (playbackPeriods == 0) auto else playbackPeriods).coerceIn(4, 16)
        return (1000 * frames * periods / (2 * quality.sampleRate)).coerceIn(1, 5)
    }

    fun error(quality: AudioQuality): String? {
        val min = quality.framesForMs(1)
        val max = minOf(480, quality.sampleRate / 100)
        return when {
            prebufferMs !in 5..300 -> "起播预缓冲需为 5–300 ms"
            playbackMs !in 10..500 -> "播放缓冲需为 10–500 ms"
            prebufferMs > playbackMs -> "起播预缓冲不能超过播放缓冲，请调整其中一项"
            queueMs !in 10..500 -> "播放队列需为 10–500 ms"
            recordMs !in 5..300 -> "录音缓冲需为 5–300 ms"
            blockFrames != 0 && blockFrames !in min..max ->
                "当前采样率下，每块需为 $min–$max 帧，或设为自动"
            capturePeriods != 0 && capturePeriods !in 4..16 -> "电脑到手机的周期数需为 4–16 或自动"
            playbackPeriods != 0 && playbackPeriods !in 4..16 -> "手机到电脑的周期数需为 4–16 或自动"
            requests != 0 && requests !in 2..64 -> "USB 请求数需为 2–64 或自动"
            pollMs !in 0..maxPollMs(quality) -> "当前周期下，轮询间隔需为 1–${maxPollMs(quality)} ms 或自动"
            micBlocks !in 2..32 -> "麦克风队列需为 2–32 块"
            feedbackPpm !in 0..1000 -> "时钟微调需为 0–1000 ppm"
            else -> null
        }
    }

    /** Resolve auto fields once, not when saving. Explicit values are never clamped. */
    fun effective(quality: AudioQuality): AudioTuning {
        require(error(quality) == null)
        val frames = block(quality)
        val periods = autoPeriods(quality, frames)
        val highRate = quality.sampleRate > 96_000
        return copy(
            blockFrames = frames,
            capturePeriods = if (capturePeriods == 0) periods else capturePeriods,
            playbackPeriods = if (playbackPeriods == 0) periods else playbackPeriods,
            requests = if (requests == 0) (if (highRate) 32 else 16) else requests,
            pollMs = if (pollMs == 0) minOf(if (highRate) 2 else 3, maxPollMs(quality)) else pollMs,
        )
    }

    // Stable field names keep older installations and independently saved options compatible.
    fun asSettings(): Map<String, Any> = mapOf(
        "prebufferMs" to prebufferMs, "playbackMs" to playbackMs, "queueMs" to queueMs,
        "recordMs" to recordMs, "lowLatency" to lowLatency, "gameUsage" to gameUsage,
        "blockFrames" to blockFrames, "capturePeriods" to capturePeriods,
        "playbackPeriods" to playbackPeriods, "requests" to requests, "pollMs" to pollMs,
        "micBlocks" to micBlocks, "feedbackPpm" to feedbackPpm,
    )

    companion object {
        val Default = AudioTuning()

        fun fromSettings(prefs: Map<String, *>, quality: AudioQuality): AudioTuning {
            fun number(key: String, range: IntRange) = (prefs[key] as? Int)?.takeIf { it in range }
            val d = Default
            val buffer = number("playbackMs", 10..500) ?: d.playbackMs
            val draft = AudioTuning(
                prebufferMs = number("prebufferMs", 5..minOf(300, buffer)) ?: minOf(d.prebufferMs, buffer),
                playbackMs = buffer, queueMs = number("queueMs", 10..500) ?: d.queueMs,
                recordMs = number("recordMs", 5..300) ?: d.recordMs,
                lowLatency = prefs["lowLatency"] as? Boolean ?: d.lowLatency,
                gameUsage = prefs["gameUsage"] as? Boolean ?: d.gameUsage,
                blockFrames = number("blockFrames", quality.framesForMs(1)..minOf(480, quality.sampleRate / 100)) ?: 0,
                capturePeriods = number("capturePeriods", 4..16) ?: 0,
                playbackPeriods = number("playbackPeriods", 4..16) ?: 0,
                requests = number("requests", 2..64) ?: 0,
                micBlocks = number("micBlocks", 2..32) ?: d.micBlocks,
                feedbackPpm = number("feedbackPpm", 0..1000) ?: d.feedbackPpm,
            )
            return draft.copy(pollMs = number("pollMs", 1..draft.maxPollMs(quality)) ?: 0)
        }
    }
}

/** One immutable, validated geometry shared by both directions of a session. */
internal class AudioSessionConfig(val quality: AudioQuality, settings: AudioTuning) {
    val tuning = settings.effective(quality)
    val micBytes = tuning.blockFrames * quality.bytesPerSample
    val stereoBytes = 2 * micBytes
    val prebufferFrames = quality.framesForMs(tuning.prebufferMs)
    val playbackFrames = quality.framesForMs(tuning.playbackMs)
    val queueFrames = quality.framesForMs(tuning.queueMs)

    /** Report the negotiated Android values, not an estimate of end-to-end latency. */
    fun playbackInfo(threshold: Int, buffer: Int, fast: Boolean, underruns: Int, dropped: Long) = buildString {
        append("起播 ${quality.msForFrames(threshold)} ms · 播放缓冲 ${quality.msForFrames(buffer)} ms")
        if (fast) append(" · 低延迟已启用")
        else if (tuning.lowLatency) append(" · 系统未启用低延迟")
        if (underruns > 0 || dropped > 0) append("\n缓冲欠载 $underruns 次 · 队列丢弃 $dropped 帧")
    }

    // Numeric arguments only. Native code validates each value again before touching USB.
    val helperArguments = with(tuning) {
        listOf(quality.sampleRate, quality.bitDepth, blockFrames, capturePeriods, playbackPeriods,
            requests, pollMs, micBlocks, feedbackPpm).joinToString(" ")
    }
}
