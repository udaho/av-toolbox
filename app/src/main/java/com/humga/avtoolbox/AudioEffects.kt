package com.humga.avtoolbox

private const val MIN_LOUDNESS_DURATION_MS = 500L

internal enum class JoinFade(val label: String, val millis: Long) {
    OFF("Off", 0), SHORT("25 ms", 25), MEDIUM("75 ms", 75), LONG("150 ms", 150), SLOW("300 ms", 300),
}

internal enum class LoudnessTarget(val label: String, val lufs: Int?) {
    OFF("Off", null), LOUD("−14 LUFS", -14), BALANCED("−16 LUFS", -16),
    SOFT("−18 LUFS", -18), BROADCAST("−23 LUFS", -23),
}

internal data class AudioEffects(
    val fade: JoinFade = JoinFade.OFF,
    val loudness: LoudnessTarget = LoudnessTarget.OFF,
) {
    fun forDuration(millis: Long?): AudioEffects =
        if (millis != null && millis < MIN_LOUDNESS_DURATION_MS) copy(loudness = LoudnessTarget.OFF) else this

    fun durationNote(millis: Long?): String? = "Loudness normalization needs at least half a second of audio."
        .takeIf { loudness != LoudnessTarget.OFF && forDuration(millis).loudness == LoudnessTarget.OFF }

    fun requiresEncoding(joins: Boolean): Boolean = loudness != LoudnessTarget.OFF || (joins && fade != JoinFade.OFF)

    fun summary(joins: Boolean): String? {
        val items = listOfNotNull(fade.takeIf { joins && it != JoinFade.OFF }?.let { "${it.label} fades at joins" },
            loudness.takeIf { it != LoudnessTarget.OFF }?.let { "Loudness target ${it.label}" })
        return items.joinToString(" · ").takeIf { it.isNotEmpty() }
    }
}

internal fun JoinFade.filters(lengthMs: Long, index: Int, parts: Int): List<String> {
    val half = minOf(millis, lengthMs / 2)
    if (half <= 0 || parts < 2) return emptyList()
    return buildList {
        if (index > 0) add("afade=t=in:d=${ffmpegTime(half)}")
        if (index < parts - 1) add("afade=t=out:st=${ffmpegTime(lengthMs - half)}:d=${ffmpegTime(half)}")
    }
}

internal fun LoudnessTarget.filters(rate: Int, duration: Long?, channels: AppendChannels? = null): List<String> {
    val target = lufs ?: return emptyList()
    return buildList {
        channels?.let { add("aformat=channel_layouts=${it.layout}") }
        add("loudnorm=I=$target:TP=-1.5:LRA=11")
        add("aresample=$rate")
        add("asetpts=N/SR/TB")
        if (duration != null && duration > 0) add("atrim=duration=${ffmpegTime(duration)}")
    }
}
