package com.metrolist.shared.playback

import kotlin.math.sqrt

enum class TrackEndingType {
    /** The track fades or breaks down to simple beats before it ends. */
    OUTRO,

    /** The track plays at full level right up to a cold stop. */
    ABRUPT,

    /** Not enough information; use the configured blend length. */
    UNKNOWN,
}

data class DjEndingSuggestion(
    val type: TrackEndingType,
    val blendMs: Long,
)

/**
 * Builds a per-block RMS envelope (0..1 of full scale) from interleaved PCM16 of a
 * track's final seconds. Returns null when there is no usable audio.
 */
fun pcm16RmsEnvelope(
    blocks: List<ByteArray>,
    channelCount: Int,
    sampleRate: Int,
    blockMs: Int,
): FloatArray? {
    if (channelCount <= 0 || sampleRate <= 0 || blockMs <= 0) return null
    val samplesPerBlock = (sampleRate.toLong() * channelCount * blockMs / 1000L).toInt().coerceAtLeast(1)
    val levels = ArrayList<Float>()
    var sumSquares = 0.0
    var sampleCount = 0
    for (data in blocks) {
        val samples = data.size / 2
        for (i in 0 until samples) {
            val s = ((data[2 * i].toInt() and 0xff) or (data[2 * i + 1].toInt() shl 8)).toShort().toInt()
            val norm = s / 32768.0
            sumSquares += norm * norm
            sampleCount++
            if (sampleCount >= samplesPerBlock) {
                levels.add(sqrt(sumSquares / sampleCount).toFloat())
                sumSquares = 0.0
                sampleCount = 0
            }
        }
    }
    if (sampleCount > 0) levels.add(sqrt(sumSquares / sampleCount).toFloat())
    return levels.toFloatArray().takeIf { it.isNotEmpty() }
}

/**
 * Classifies a track's ending from the RMS [levels] of its final seconds (oldest→newest,
 * each covering [blockMs]) and suggests how long the DJ blend should be. A long, decaying
 * tail is an outro and earns a long blend up to [maxBlendMs]; a tail that stays loud to the
 * end is a cold stop and earns only a short overlap of [minBlendMs].
 */
fun suggestDjBlend(
    levels: FloatArray,
    blockMs: Int,
    maxBlendMs: Long,
    minBlendMs: Long = 3_000L,
    quietFraction: Float = 0.12f,
    musicEndFraction: Float = 0.5f,
): DjEndingSuggestion {
    if (levels.isEmpty() || blockMs <= 0) return DjEndingSuggestion(TrackEndingType.UNKNOWN, maxBlendMs)
    val peak = levels.max()
    if (peak <= 0f) return DjEndingSuggestion(TrackEndingType.UNKNOWN, maxBlendMs)

    // Skip trailing near-silence: the music ends before the file does.
    var lastAudible = levels.lastIndex
    while (lastAudible >= 0 && levels[lastAudible] <= quietFraction * peak) lastAudible--
    if (lastAudible < 0) return DjEndingSuggestion(TrackEndingType.UNKNOWN, maxBlendMs)

    // Walk back through the trailing ramp that stays below the "music present" level; that is the outro.
    var musicEnd = lastAudible
    while (musicEnd > 0 && levels[musicEnd] < musicEndFraction * peak) musicEnd--
    val outroMs = (lastAudible - musicEnd).toLong() * blockMs

    return if (outroMs >= minBlendMs) {
        DjEndingSuggestion(TrackEndingType.OUTRO, outroMs.coerceIn(minBlendMs, maxBlendMs))
    } else {
        DjEndingSuggestion(TrackEndingType.ABRUPT, minBlendMs.coerceAtMost(maxBlendMs))
    }
}
