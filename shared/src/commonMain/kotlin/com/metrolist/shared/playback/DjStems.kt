/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** The voice of a stretch of a track, or everything but the voice, as interleaved PCM16 that begins at [startMs] of the track. */
class DjStem(
    val startMs: Double,
    val sampleRate: Int,
    val channels: Int,
    val samples: ShortArray,
) {
    val frames: Int get() = samples.size / channels
}

/** This stem at [rate], so that it can take the place of a track's own samples one by one. */
fun DjStem.resampled(rate: Int): DjStem {
    if (rate == sampleRate) return this
    val step = sampleRate.toDouble() / rate
    val cutoff = minOf(1.0, rate.toDouble() / sampleRate)
    val count = (frames / step).toInt()
    // One filter per fraction of an input sample. Between two of them the difference is below the 16 bits of the output.
    val filters =
        Array(SINC_PHASES) { phase ->
            val fraction = phase.toDouble() / SINC_PHASES
            val taps =
                DoubleArray(2 * SINC_REACH) { tap ->
                    val x = tap - SINC_REACH + 1 - fraction
                    val sinc = if (abs(x) < 1e-9) 1.0 else sin(PI * x * cutoff) / (PI * x * cutoff)
                    sinc * (0.5 + 0.5 * cos(PI * x / (SINC_REACH + 1)))
                }
            val sum = taps.sum()
            FloatArray(taps.size) { (taps[it] / sum).toFloat() }
        }
    val out = ShortArray(count * channels)
    for (frame in 0 until count) {
        val at = (frame * step * SINC_PHASES).roundToLong()
        val first = (at / SINC_PHASES).toInt() - SINC_REACH + 1
        val filter = filters[(at % SINC_PHASES).toInt()]
        for (channel in 0 until channels) {
            var sum = 0f
            for (tap in filter.indices) {
                val i = first + tap
                if (i in 0 until frames) sum += filter[tap] * samples[i * channels + channel]
            }
            out[frame * channels + channel] = sum.coerceIn(-32_768f, 32_767f).roundToInt().toShort()
        }
    }
    return DjStem(startMs, rate, channels, out)
}

/**
 * This stem made [ratio] times as long with its pitch kept, by joining short pieces where their waves line up. Meant for a
 * single voice and small steps, where the joins stay unheard.
 */
private fun DjStem.stretched(ratio: Double): DjStem {
    val piece = sampleRate * PIECE_MS / 1_000 / 2 * 2
    val hop = piece / 2
    val reach = sampleRate * PIECE_SEARCH_MS / 1_000
    val mono = FloatArray(frames) { frame -> monoAt(frame) }
    val fade = FloatArray(hop) { (0.5 - 0.5 * cos(PI * (it + 0.5) / hop)).toFloat() }
    val stretched = FloatArray((ceil(frames * ratio).toInt() + 2 * piece) * channels)
    val pieces = (frames * ratio / hop).toInt()
    var from = 0
    for (n in 0..pieces) {
        val wanted = (n * hop / ratio).toInt()
        // The piece that carries on best from the one before is the one that looks like what would have followed it.
        val start = if (n == 0) 0 else bestJoin(mono, from + hop, wanted, reach, hop)
        for (i in 0 until piece) {
            val into = (n * hop + i) * channels
            val at = start + i
            if (at !in 0 until frames || into + channels > stretched.size) continue
            val gain = if (i < hop) fade[i] else fade[piece - 1 - i]
            for (channel in 0 until channels) stretched[into + channel] += samples[at * channels + channel] * gain
        }
        from = start
    }
    val out = ShortArray((frames * ratio).toInt() * channels) { stretched[it].coerceIn(-32_768f, 32_767f).toInt().toShort() }
    return DjStem(startMs, sampleRate, channels, out)
}

/** This stem as it is until [fromMs], and made [ratio] times as long from there on. */
internal fun DjStem.stretchedFrom(
    fromMs: Double,
    ratio: Double,
): DjStem {
    if (ratio == 1.0) return this
    val before = ((fromMs - startMs) * sampleRate / 1_000).roundToInt().coerceIn(0, frames)
    val rest = DjStem(startMs + before * 1_000.0 / sampleRate, sampleRate, channels, samples.copyOfRange(before * channels, samples.size))
    val moved = rest.stretched(ratio).samples
    val join = minOf(sampleRate * JOIN_MS / 1_000, before, moved.size / channels, rest.frames) * channels
    val out = samples.copyOf(before * channels + moved.size)
    moved.copyInto(out, before * channels)
    // Both are the same voice at that moment, so a short fade between them hides the seam.
    for (i in 0 until join) {
        val t = i / channels * channels / join.toFloat()
        out[before * channels + i] = (rest.samples[i] * (1 - t) + moved[i] * t).toInt().toShort()
    }
    return DjStem(startMs, sampleRate, channels, out)
}

private fun bestJoin(
    mono: FloatArray,
    follows: Int,
    wanted: Int,
    reach: Int,
    length: Int,
): Int {
    fun likeness(start: Int): Float {
        var dot = 0f
        var power = 1e-6f
        for (i in 0 until length step JOIN_STRIDE) {
            val a = mono.getOrElse(follows + i) { 0f }
            val b = mono.getOrElse(start + i) { 0f }
            dot += a * b
            power += b * b
        }
        return dot / sqrt(power)
    }
    val rough = (wanted - reach..wanted + reach step JOIN_STRIDE).maxBy(::likeness)
    return (rough - JOIN_STRIDE + 1 until rough + JOIN_STRIDE).maxBy(::likeness)
}

/** How loud the stem is between two positions of the track while it sounds, 0..1, so that pauses do not count. 0 for silence. */
fun DjStem.levelBetween(
    fromMs: Double,
    untilMs: Double,
): Float {
    val hop = sampleRate * ACTIVITY_HOP_MS / 1_000
    val first = ((fromMs - startMs) / ACTIVITY_HOP_MS).toInt().coerceAtLeast(0)
    val last = minOf(((untilMs - startMs) / ACTIVITY_HOP_MS).toInt(), frames / hop)
    val levels = (first until last).map { levelOf(it * hop, hop) }
    val loud = levels.filter { it > SUNG_LEVEL * levels.max() }
    return if (loud.isEmpty()) 0f else sqrt(loud.sumOf { (it * it).toDouble() } / loud.size).toFloat()
}

private fun DjStem.levelOf(
    firstFrame: Int,
    count: Int,
): Float {
    var power = 0f
    for (frame in firstFrame until firstFrame + count) monoAt(frame).let { power += it * it }
    return sqrt(power / count)
}

private fun DjStem.monoAt(frame: Int): Float {
    var sum = 0
    for (channel in 0 until channels) sum += samples[frame * channels + channel]
    return sum / (32_768f * channels)
}

/** When there is singing in a voice stem. [mixLevel] is the peak level of the whole track, 0..1, to tell a voice from leftovers. */
class DjVoiceActivity private constructor(
    val startMs: Double,
    val endMs: Double,
    private val sung: BooleanArray,
) {
    /** Whether the track has a voice at all. */
    val hasVoice: Boolean = sung.any { it }

    /** The share of the time between two positions of the track in which somebody sings. */
    fun between(
        fromMs: Double,
        untilMs: Double,
    ): Double {
        val first = ((fromMs - startMs) / ACTIVITY_HOP_MS).roundToInt()
        val last = ((untilMs - startMs) / ACTIVITY_HOP_MS).roundToInt()
        if (last <= first) return 0.0
        return (first until last).count { sung.getOrElse(it) { false } }.toDouble() / (last - first)
    }

    /** How much is sung in the stretches of four seconds up to [untilMs] and in the one after it, for the diagnostics. */
    fun describe(untilMs: Double): String =
        (-4..0).joinToString(" ", prefix = "sung ", postfix = " around ${untilMs.toLong()}ms") {
            val fromMs = untilMs + it * 4_000.0
            "${(100 * between(fromMs, fromMs + 4_000.0)).roundToInt()}%"
        }

    companion object {
        /** From a separated [voice]. [mixLevel] is how loud the whole track gets, to tell a voice from what leaks into it. */
        fun of(
            voice: DjStem,
            mixLevel: Float,
        ): DjVoiceActivity {
            val hop = voice.sampleRate * ACTIVITY_HOP_MS / 1_000
            val levels =
                FloatArray(voice.frames / hop) { i -> voice.levelOf(i * hop, hop) }
            val loud = if (levels.isEmpty()) 0f else levels.sortedArray().let { it[(it.size - 1) * 95 / 100] }
            val hasVoice = loud > maxOf(0.01f, VOICE_OVER_MIX * mixLevel)
            return DjVoiceActivity(
                startMs = voice.startMs,
                endMs = voice.startMs + voice.frames * 1_000.0 / voice.sampleRate,
                sung = BooleanArray(levels.size) { hasVoice && levels[it] > SUNG_LEVEL * loud },
            )
        }

        /** From the times in the lyrics, before anything is separated. */
        fun of(
            startMs: Double,
            endMs: Double,
            lines: List<DjLyricLine>,
        ): DjVoiceActivity {
            val sung = BooleanArray(((endMs - startMs) / ACTIVITY_HOP_MS).toInt().coerceAtLeast(0))
            for (line in lines) {
                val first = ((line.startMs - startMs) / ACTIVITY_HOP_MS).roundToInt().coerceAtLeast(0)
                val last = ((line.endMs - startMs) / ACTIVITY_HOP_MS).roundToInt().coerceAtMost(sung.size)
                for (i in first until last) sung[i] = true
            }
            return DjVoiceActivity(startMs, endMs, sung)
        }
    }
}

/**
 * Plays [stem] instead of the track it came from between two positions of it. Works on the decoded samples, before any
 * change of speed, so the stem stays glued to the track's own clock. Not thread-safe.
 */
class DjStemSwap(
    val stem: DjStem,
    private val fromMs: Double,
    private val untilMs: Double,
    fadeInMs: Double = SWAP_FADE_MS,
) {
    private val fadeInMs = fadeInMs.coerceAtLeast(SWAP_FADE_MS)

    fun startsAfter(positionMs: Double): Boolean = fromMs > positionMs

    /** Replaces what belongs to the stem in [frames] interleaved frames. The first of them is at [positionMs] of the track. */
    fun process(
        samples: ShortArray,
        frames: Int,
        positionMs: Double,
    ) {
        val msPerFrame = 1_000.0 / stem.sampleRate
        if (positionMs >= untilMs + SWAP_FADE_MS || positionMs + frames * msPerFrame <= fromMs) return
        val channels = stem.channels
        val first = ((positionMs - stem.startMs) / msPerFrame).roundToInt()
        for (frame in 0 until frames) {
            val at = positionMs + frame * msPerFrame
            val amount = minOf((at - fromMs) / fadeInMs, (untilMs + SWAP_FADE_MS - at) / SWAP_FADE_MS)
            if (amount <= 0.0) continue
            val weight = minOf(amount, 1.0).toFloat()
            for (channel in 0 until channels) {
                val i = frame * channels + channel
                val from = (first + frame) * channels + channel
                val replacement = if (from in stem.samples.indices) stem.samples[from].toFloat() else 0f
                samples[i] = (samples[i] + (replacement - samples[i]) * weight).toInt().toShort()
            }
        }
    }
}

private const val SINC_REACH = 12
private const val SINC_PHASES = 512
private const val PIECE_MS = 32
private const val PIECE_SEARCH_MS = 9
private const val JOIN_STRIDE = 6
private const val JOIN_MS = 15
private const val ACTIVITY_HOP_MS = 20
private const val SUNG_LEVEL = 0.12f
private const val VOICE_OVER_MIX = 0.12f
private const val SWAP_FADE_MS = 10.0
