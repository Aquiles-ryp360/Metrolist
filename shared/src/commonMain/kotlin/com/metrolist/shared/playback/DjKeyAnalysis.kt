/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * DJ harmonic mixing (Phase 3): the estimated musical key of a track.
 *
 * [pitchClass] is the tonic (0 = C, 1 = C#, ... 11 = B), [major] its mode, and [confidence] how
 * clearly this key beat the alternatives (0..1). [camelot] is the Camelot-wheel code DJs use to
 * judge harmonic compatibility (e.g. 8B = C major, 8A = A minor).
 */
@Serializable
data class KeyEstimate(
    val pitchClass: Int,
    val major: Boolean,
    val confidence: Float,
) {
    val camelot: String get() = "${camelotNumber(pitchClass, major)}${if (major) "B" else "A"}"

    val keyName: String get() = "${NOTE_NAMES[pitchClass]} ${if (major) "maj" else "min"}"
}

/**
 * Builds a 12-bin chromagram (energy per pitch class, octaves folded) from interleaved PCM16
 * [blocks]. The signal is downmixed to mono, framed with a Hann window and transformed with an FFT;
 * each spectral bin in the musical range is mapped to its nearest pitch class and its magnitude
 * accumulated. The result is normalized to sum to 1, so it describes the track's tonal balance
 * independently of loudness. Returns null without enough audio for one frame.
 *
 * The window is large (8192) so the low bins are narrower than a semitone, and the range starts at
 * [MIN_FREQ_HZ]: below it the bins are wider than a semitone and cannot be told apart, so a bass-heavy
 * mix (808s, sub kicks) would otherwise smear into a fixed phantom key regardless of the real one.
 */
fun chromagramPcm16(
    blocks: List<ByteArray>,
    channelCount: Int,
    sampleRate: Int,
    fftSize: Int = 8192,
    hopSize: Int = 4096,
): FloatArray? {
    if (channelCount <= 0 || sampleRate <= 0 || fftSize < 64 || hopSize <= 0) return null
    var totalShorts = 0
    for (data in blocks) totalShorts += data.size / 2
    val monoLen = totalShorts / channelCount
    if (monoLen < fftSize) return null
    val mono = FloatArray(monoLen)
    var acc = 0.0
    var ch = 0
    var mi = 0
    for (data in blocks) {
        val count = data.size / 2
        for (i in 0 until count) {
            val s = ((data[2 * i].toInt() and 0xff) or (data[2 * i + 1].toInt() shl 8)).toShort().toInt()
            acc += s / 32768.0
            ch++
            if (ch >= channelCount) {
                if (mi < monoLen) mono[mi] = (acc / channelCount).toFloat()
                mi++
                acc = 0.0
                ch = 0
            }
        }
    }

    val window = DoubleArray(fftSize) { 0.5 * (1.0 - cos(2.0 * PI * it / (fftSize - 1))) }
    val minBin = ((MIN_FREQ_HZ * fftSize) / sampleRate).toInt().coerceAtLeast(1)
    val maxBin = ((MAX_FREQ_HZ * fftSize) / sampleRate).toInt().coerceAtMost(fftSize / 2)
    if (maxBin <= minBin) return null
    val chroma = DoubleArray(12)
    val re = DoubleArray(fftSize)
    val im = DoubleArray(fftSize)
    var frames = 0
    var start = 0
    while (start + fftSize <= monoLen) {
        for (i in 0 until fftSize) {
            re[i] = mono[start + i] * window[i]
            im[i] = 0.0
        }
        fftInPlace(re, im)
        for (bin in minBin..maxBin) {
            val mag = sqrt(re[bin] * re[bin] + im[bin] * im[bin])
            if (mag <= 0.0) continue
            val freq = bin.toDouble() * sampleRate / fftSize
            val pc = ((round(12.0 * log2(freq / C0)).toInt() % 12) + 12) % 12
            chroma[pc] += mag
        }
        frames++
        start += hopSize
    }
    if (frames == 0) return null
    val sum = chroma.sum()
    if (sum <= 0.0) return null
    return FloatArray(12) { (chroma[it] / sum).toFloat() }
}

/**
 * Estimates the musical key from a 12-bin [chroma] profile by correlating it against the 24
 * Krumhansl-Schmuckler key templates (12 tonics x major/minor) and taking the best match. The
 * confidence blends how well the winning template correlates with how far it stands above the next
 * best, so a clearly tonal track scores high and ambiguous or atonal material scores low. Returns
 * null for an empty profile.
 */
fun detectKey(chroma: FloatArray): KeyEstimate? {
    if (chroma.size != 12) return null
    var any = false
    for (v in chroma) if (v != 0f) any = true
    if (!any) return null

    var bestScore = Double.NEGATIVE_INFINITY
    var secondScore = Double.NEGATIVE_INFINITY
    var bestPc = 0
    var bestMajor = true
    for (tonic in 0..11) {
        for (major in booleanArrayOf(true, false)) {
            val profile = if (major) MAJOR_PROFILE else MINOR_PROFILE
            val score = correlation(chroma, profile, tonic)
            if (score > bestScore) {
                secondScore = bestScore
                bestScore = score
                bestPc = tonic
                bestMajor = major
            } else if (score > secondScore) {
                secondScore = score
            }
        }
    }
    if (!bestScore.isFinite()) return null
    val margin = if (bestScore > 0.0) ((bestScore - secondScore) / bestScore).coerceIn(0.0, 1.0) else 0.0
    val confidence = (0.5 * bestScore.coerceIn(0.0, 1.0) + 0.5 * margin).toFloat()
    return KeyEstimate(bestPc, bestMajor, confidence)
}

/**
 * DJ harmonic mixing (Phase 3): whether two keys blend without clashing, by the classic Camelot
 * rule. Compatible when they are the same key, relative major/minor (same number, other letter), or
 * one step apart on the wheel in the same mode (same letter, adjacent number). Anything else clashes.
 */
fun camelotCompatible(
    a: KeyEstimate,
    b: KeyEstimate,
): Boolean {
    val na = camelotNumber(a.pitchClass, a.major)
    val nb = camelotNumber(b.pitchClass, b.major)
    val diff = (((na - nb) % 12) + 12) % 12
    return when {
        na == nb -> true

        // same key or relative major/minor
        a.major == b.major && (diff == 1 || diff == 11) -> true

        // one hour apart, same mode
        else -> false
    }
}

private fun correlation(
    chroma: FloatArray,
    profile: DoubleArray,
    tonic: Int,
): Double {
    var meanC = 0.0
    var meanP = 0.0
    for (i in 0..11) {
        meanC += chroma[i]
        meanP += profile[i]
    }
    meanC /= 12.0
    meanP /= 12.0
    var num = 0.0
    var devC = 0.0
    var devP = 0.0
    for (i in 0..11) {
        val c = chroma[i] - meanC
        val p = profile[(((i - tonic) % 12) + 12) % 12] - meanP
        num += c * p
        devC += c * c
        devP += p * p
    }
    val den = sqrt(devC * devP)
    return if (den > 0.0) num / den else 0.0
}

private fun camelotNumber(
    pitchClass: Int,
    major: Boolean,
): Int = if (major) MAJOR_CAMELOT[pitchClass] else MINOR_CAMELOT[pitchClass]

// Iterative radix-2 Cooley-Tukey FFT in place; [re].size must be a power of two.
internal fun fftInPlace(
    re: DoubleArray,
    im: DoubleArray,
) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) {
            j = j xor bit
            bit = bit shr 1
        }
        j = j or bit
        if (i < j) {
            val tr = re[i]
            re[i] = re[j]
            re[j] = tr
            val ti = im[i]
            im[i] = im[j]
            im[j] = ti
        }
    }
    var len = 2
    while (len <= n) {
        val ang = -2.0 * PI / len
        val wLenRe = cos(ang)
        val wLenIm = sin(ang)
        var i = 0
        while (i < n) {
            var wRe = 1.0
            var wIm = 0.0
            val half = len / 2
            for (k in 0 until half) {
                val reK = re[i + k]
                val imK = im[i + k]
                val reL = re[i + k + half] * wRe - im[i + k + half] * wIm
                val imL = re[i + k + half] * wIm + im[i + k + half] * wRe
                re[i + k] = reK + reL
                im[i + k] = imK + imL
                re[i + k + half] = reK - reL
                im[i + k + half] = imK - imL
                val nextWRe = wRe * wLenRe - wIm * wLenIm
                wIm = wRe * wLenIm + wIm * wLenRe
                wRe = nextWRe
            }
            i += len
        }
        len = len shl 1
    }
}

// Frequency of C0 (MIDI note 12), the octave anchor for folding spectral bins into pitch classes.
private const val C0 = 16.351597831287414
private const val MIN_FREQ_HZ = 130.0
private const val MAX_FREQ_HZ = 2000.0

private val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

// Krumhansl-Schmuckler key profiles, index 0 = tonic. Rotated per candidate tonic when correlating.
private val MAJOR_PROFILE = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
private val MINOR_PROFILE = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

// Camelot-wheel number per pitch class (0 = C). Letter is B for major, A for minor; relative
// major/minor share the number (e.g. C major and A minor are both 8).
private val MAJOR_CAMELOT = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)
private val MINOR_CAMELOT = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)
