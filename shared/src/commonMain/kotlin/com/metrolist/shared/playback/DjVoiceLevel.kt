package com.metrolist.shared.playback

import kotlin.math.log10
import kotlin.math.pow

/** How loud the DJ brain wants a spoken line. [offsetDb] is small enough that every line stays clear over the lowered music. */
enum class DjLineVolume(
    val id: String,
    val offsetDb: Float,
) {
    SOFTER("softer", -3f),
    NORMAL("normal", 0f),
    LOUDER("louder", 3f),
}

/**
 * Measures how loud somebody speaks in 16-bit audio. Pauses do not count, so a line with long breaks is not taken for a quiet
 * one.
 */
class DjSpeechMeter(
    sampleRate: Int,
    channels: Int,
) {
    private val blockSamples = (sampleRate / BLOCKS_PER_SECOND * channels).coerceAtLeast(1)
    private val blocks = ArrayList<Double>()
    private var energy = 0.0
    private var filled = 0

    fun add(samples: ShortArray) {
        for (sample in samples) {
            val value = sample / FULL_SCALE
            energy += value * value
            if (++filled == blockSamples) {
                blocks += energy / blockSamples
                energy = 0.0
                filled = 0
            }
        }
    }

    /** In dB below full scale, null when nothing is heard. */
    fun levelDb(): Float? {
        val heard = blocks.filter { it > SILENCE }.ifEmpty { return null }
        val spoken = heard.filter { it > heard.average() * PAUSE }
        return (10 * log10(spoken.average())).toFloat()
    }

    private companion object {
        const val FULL_SCALE = 32_768.0
        const val BLOCKS_PER_SECOND = 10

        // As energies: -55 dB, and 12 dB below the average.
        const val SILENCE = 3.2e-6
        const val PAUSE = 0.063
    }
}

/** The gain that brings a line spoken at [levelDb] to the level all voices share, or as [volume] asks a little off it. */
fun voiceoverGainDb(
    levelDb: Float?,
    volume: DjLineVolume,
): Float = ((levelDb?.let { VOICEOVER_LEVEL_DB - it } ?: 0f) + volume.offsetDb).coerceIn(-MAX_VOICEOVER_GAIN_DB, MAX_VOICEOVER_GAIN_DB)

/** The gain of the music on its way down to where a line is spoken over it. [progress] goes from 0 to 1. */
fun voiceoverDuckGain(progress: Float): Float {
    val eased = progress * progress * (3f - 2f * progress)
    return VOICEOVER_DUCK_GAIN.pow(eased)
}

private const val VOICEOVER_DUCK_GAIN = 0.18f
private const val VOICEOVER_LEVEL_DB = -16f
private const val MAX_VOICEOVER_GAIN_DB = 12f
