/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Everything the DJ needs to know about one stretch of a track, measured from a single decode: the beat and bar
 * grid, the key, how the harmony and the loudness move. Positions are in milliseconds of the track.
 */
@Serializable
class DjTrackAnalysis(
    val startMs: Double,
    val endMs: Double,
    val grid: DjBeatGrid?,
    val key: KeyEstimate?,
    val harmony: DjChroma,
) {
    val tempo: TempoEstimate?
        get() = grid?.let { TempoEstimate(it.bpm, it.confidence, (it.firstDownbeatMs - startMs).toFloat()) }
}

/**
 * Reads up to [windowMs] of [probe] from [startMs] and analyses it. The window starts where the decoder really
 * landed, not where it was asked to: a WebM seek can stop at a cue seconds away, and a beat phase counted from
 * the requested position would be off by that much. [keepGoing] is polled so a cancelled caller stops the decode.
 */
fun analyzeDjTrack(
    probe: DjPcmProbe,
    startMs: Long,
    windowMs: Long,
    keepGoing: () -> Boolean = { true },
): DjTrackAnalysis? {
    val durationMs = probe.durationMs.takeIf { it > 0L } ?: return null
    val start = startMs.coerceIn(0L, (durationMs - MIN_ANALYSIS_MS).coerceAtLeast(0L))
    probe.seekTo(start)
    val mono = FloatArray(((windowMs + MAX_SEEK_SLACK_MS) * probe.sampleRate / 1_000L).toInt())
    var size = 0
    var firstPtsMs: Long? = null
    val endMs = start + windowMs
    while (size < mono.size) {
        if (!keepGoing()) return null
        val pcm = probe.readPcmFrame() ?: break
        val ptsMs = probe.lastDecodedPtsMs ?: start
        if (firstPtsMs == null) firstPtsMs = ptsMs
        size = downmixPcm16(pcm, probe.channels, mono, size)
        if (ptsMs >= endMs) break
    }
    return analyzeDjSamples(mono, probe.sampleRate, (firstPtsMs ?: return null).toDouble(), size)
}

/** The analysis behind [analyzeDjTrack], for the first [count] of the [mono] samples in -1..1, which start at [startMs] of the track. */
fun analyzeDjSamples(
    mono: FloatArray,
    sampleRate: Int,
    startMs: Double,
    count: Int = mono.size,
): DjTrackAnalysis? {
    if (sampleRate <= 0 || count < sampleRate * MIN_ANALYSIS_MS / 1_000L) return null
    val harmony = djChroma(mono, sampleRate, count) ?: return null
    val onsets = djOnsets(mono, sampleRate, count) ?: return null
    return DjTrackAnalysis(
        startMs = startMs,
        endMs = startMs + count * 1_000.0 / sampleRate,
        grid = detectBeatGrid(onsets, startMs, harmony),
        key = detectKey(harmony.average),
        harmony = harmony,
    )
}

private fun downmixPcm16(
    pcm: ByteArray,
    channels: Int,
    into: FloatArray,
    offset: Int,
): Int {
    val frames = minOf(pcm.size / 2 / channels, into.size - offset)
    val scale = 1f / (32_768f * channels)
    var at = 0
    for (frame in 0 until frames) {
        var sum = 0
        repeat(channels) {
            sum += ((pcm[at].toInt() and 0xff) or (pcm[at + 1].toInt() shl 8)).toShort()
            at += 2
        }
        into[offset + frame] = sum * scale
    }
    return offset + frames
}

/** Pitch-class content and loudness of a window over time. Times are relative to the start of the window. */
@Serializable
class DjChroma(
    private val frames: Array<FloatArray>,
    private val levels: FloatArray,
    private val hopMs: Double,
) {
    /** The pitch classes of the whole window, summing to 1. */
    @Transient
    val average: FloatArray = meanBetween(0.0, frames.size * hopMs)

    @Transient
    val peakLevel: Float = levels.sortedArray().let { it[(it.size - 1) * 95 / 100] }

    fun meanBetween(
        fromMs: Double,
        toMs: Double,
    ): FloatArray {
        val sum = FloatArray(12)
        for (i in range(fromMs, toMs)) for (pc in 0 until 12) sum[pc] += frames[i][pc]
        val total = sum.sum()
        if (total > 0f) for (pc in 0 until 12) sum[pc] /= total
        return sum
    }

    /** RMS level between two moments, 0..1 of full scale. */
    fun levelBetween(
        fromMs: Double,
        toMs: Double,
    ): Float {
        val range = range(fromMs, toMs)
        if (range.isEmpty()) return 0f
        var sum = 0f
        for (i in range) sum += levels[i] * levels[i]
        return sqrt(sum / (range.last - range.first + 1))
    }

    /** How different the harmony is [spanMs] before and after [atMs]: 0 for the same notes, 1 for none in common. */
    fun changeAt(
        atMs: Double,
        spanMs: Double,
    ): Double = 1.0 - similarity(meanBetween(atMs - spanMs, atMs), meanBetween(atMs, atMs + spanMs))

    /** How many decibels the level moves at [atMs], up or down, comparing [spanMs] on each side. */
    fun levelChangeAt(
        atMs: Double,
        spanMs: Double,
    ): Double {
        val before = levelBetween(atMs - spanMs, atMs).coerceAtLeast(SILENT_LEVEL)
        val after = levelBetween(atMs, atMs + spanMs).coerceAtLeast(SILENT_LEVEL)
        return abs(20.0 * log10(after / before)).coerceAtMost(24.0)
    }

    // A frame belongs to the moment at the centre of its window, which is one hop after it starts.
    private fun range(
        fromMs: Double,
        toMs: Double,
    ): IntRange {
        val first = round(fromMs / hopMs - 0.5).toInt().coerceIn(0, frames.size)
        val last = round(toMs / hopMs - 0.5).toInt().coerceIn(first, frames.size)
        return first until last
    }

    private companion object {
        const val SILENT_LEVEL = 0.001f
    }
}

/** Cosine similarity of two pitch-class profiles: 1 for the same balance of notes. */
fun similarity(
    a: FloatArray,
    b: FloatArray,
): Double {
    var dot = 0.0
    var aa = 0.0
    var bb = 0.0
    for (i in a.indices) {
        dot += a[i] * b[i]
        aa += a[i] * a[i]
        bb += b[i] * b[i]
    }
    return if (aa <= 0.0 || bb <= 0.0) 1.0 else dot / sqrt(aa * bb)
}

/**
 * The [DjChroma] of the first [size] samples of [mono]. Only spectral peaks count: drums raise every bin at once, so taking just the bins that
 * stand above their neighbours keeps the notes and drops most of the percussion.
 */
fun djChroma(
    mono: FloatArray,
    sampleRate: Int,
    size: Int = mono.size,
): DjChroma? {
    // Notes are read below 2 kHz, so a quarter of the rate is enough and makes the transforms four times smaller.
    val factor = (sampleRate / 11_000).coerceAtLeast(1)
    val rate = sampleRate.toDouble() / factor
    val samples = FloatArray(size / factor)
    for (i in samples.indices) {
        var sum = 0f
        for (k in 0 until factor) sum += mono[i * factor + k]
        samples[i] = sum / factor
    }
    val count = (samples.size - CHROMA_FFT) / CHROMA_HOP + 1
    if (count < 8) return null
    val window = DoubleArray(CHROMA_FFT) { 0.5 * (1.0 - cos(2.0 * PI * it / (CHROMA_FFT - 1))) }
    val firstBin = (CHROMA_MIN_HZ * CHROMA_FFT / rate).toInt().coerceAtLeast(1)
    val lastBin = (CHROMA_MAX_HZ * CHROMA_FFT / rate).toInt().coerceAtMost(CHROMA_FFT / 2 - 1)
    val pitchClass =
        IntArray(CHROMA_FFT / 2) { bin ->
            if (bin == 0) 0 else ((round(12.0 * log2(bin * rate / CHROMA_FFT / C0_HZ)).toInt() % 12) + 12) % 12
        }
    val re = DoubleArray(CHROMA_FFT)
    val im = DoubleArray(CHROMA_FFT)
    val magnitude = DoubleArray(CHROMA_FFT / 2)
    val levels = FloatArray(count)
    val frames =
        Array(count) { frame ->
            val at = frame * CHROMA_HOP
            var power = 0.0
            for (i in 0 until CHROMA_FFT) {
                val v = samples[at + i]
                power += v * v
                re[i] = v * window[i]
                im[i] = 0.0
            }
            levels[frame] = sqrt(power / CHROMA_FFT).toFloat()
            fftInPlace(re, im)
            for (bin in firstBin - 1..lastBin + 1) magnitude[bin] = sqrt(re[bin] * re[bin] + im[bin] * im[bin])
            val chroma = FloatArray(12)
            for (bin in firstBin..lastBin) {
                val m = magnitude[bin]
                if (m > magnitude[bin - 1] && m >= magnitude[bin + 1]) chroma[pitchClass[bin]] += sqrt(m).toFloat()
            }
            chroma
        }
    return DjChroma(frames, levels, CHROMA_HOP * 1_000.0 / rate)
}

private const val MIN_ANALYSIS_MS = 8_000L
private const val MAX_SEEK_SLACK_MS = 12_000L
private const val CHROMA_FFT = 2_048
private const val CHROMA_HOP = 1_024
private const val CHROMA_MIN_HZ = 130.0
private const val CHROMA_MAX_HZ = 2_000.0
private const val C0_HZ = 16.351597831287414
