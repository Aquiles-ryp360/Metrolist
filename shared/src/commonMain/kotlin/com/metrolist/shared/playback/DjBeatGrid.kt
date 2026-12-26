/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

const val DJ_BEATS_PER_BAR = 4

/**
 * Where the beats and bars of a track fall, in milliseconds of the track itself. [detectTempo] rounds the
 * beat to whole 10 ms hops, which drifts by several beats' worth of phase across a 30 s window; the grid keeps
 * a fractional [beatMs] so a position read at one end of the window still lands on the beat at the other.
 *
 * [firstDownbeatMs] is the first beat 1 of a 4/4 bar inside the analysed window. [confidence] rates the beat
 * itself and [downbeatConfidence] how clearly one of the four beats stands out as the start of the bar.
 */
@Serializable
data class DjBeatGrid(
    val beatMs: Double,
    val firstDownbeatMs: Double,
    val confidence: Float,
    val downbeatConfidence: Float,
) {
    val bpm: Float get() = (60_000.0 / beatMs).toFloat()
    val barMs: Double get() = beatMs * DJ_BEATS_PER_BAR

    /** Whether the bars of [other], measured somewhere else in the same track, start on the same beat as these. */
    fun sharesBarsWith(other: DjBeatGrid): Boolean {
        val bars = (other.firstDownbeatMs - firstDownbeatMs) / barMs
        return abs(bars - round(bars)) * DJ_BEATS_PER_BAR < 0.35
    }

    fun downbeatAtOrAfter(positionMs: Double): Double = firstDownbeatMs + ceil((positionMs - firstDownbeatMs) / barMs - 1e-6) * barMs
}

/** Onset strength of a window, one value per [DJ_ONSET_HOP_MS], for the whole mix and for its kick and snare ranges. */
class DjOnsets(
    val full: FloatArray,
    val low: FloatArray,
    val mid: FloatArray,
)

const val DJ_ONSET_HOP_MS = 5

/**
 * Onset strength from [mono] samples in -1..1. Each band's level is compressed logarithmically before its rises
 * are kept, so a hat over a loud limited mix still counts and one huge hit does not hide the steady pulse.
 */
fun djOnsets(
    mono: FloatArray,
    sampleRate: Int,
    size: Int = mono.size,
): DjOnsets? {
    val hop = sampleRate * DJ_ONSET_HOP_MS / 1_000
    if (hop <= 0) return null
    val hops = size / hop
    if (hops < 400) return null
    val low = FloatArray(hops)
    val mid = FloatArray(hops)
    val high = FloatArray(hops)
    val kLow = 1f - exp(-2.0 * PI * 150.0 / sampleRate).toFloat()
    val kMid = 1f - exp(-2.0 * PI * 2_500.0 / sampleRate).toFloat()
    val kHigh = 1f - exp(-2.0 * PI * 5_000.0 / sampleRate).toFloat()
    var low1 = 0f
    var low2 = 0f
    var midPass = 0f
    var highPass = 0f
    for (h in 0 until hops) {
        var sumLow = 0f
        var sumMid = 0f
        var sumHigh = 0f
        for (i in h * hop until (h + 1) * hop) {
            val v = mono[i]
            low1 += kLow * (v - low1)
            low2 += kLow * (low1 - low2)
            midPass += kMid * (v - midPass)
            highPass += kHigh * (v - highPass)
            val m = midPass - low1
            val t = v - highPass
            sumLow += low2 * low2
            sumMid += m * m
            sumHigh += t * t
        }
        low[h] = sumLow / hop
        mid[h] = sumMid / hop
        high[h] = sumHigh / hop
    }
    // A 40 Hz kick has a 25 ms period, so its band needs a longer average than the others to not pulse by itself.
    val lowFlux = flux(low, averageHops = 5, logarithmic = true)
    val midFlux = flux(mid, averageHops = 2, logarithmic = true)
    val highFlux = flux(high, averageHops = 2, logarithmic = true)
    return DjOnsets(
        full = FloatArray(hops) { lowFlux[it] + midFlux[it] + 0.7f * highFlux[it] },
        low = flux(low, averageHops = 5, logarithmic = false),
        mid = flux(mid, averageHops = 2, logarithmic = false),
    )
}

private fun flux(
    power: FloatArray,
    averageHops: Int,
    logarithmic: Boolean,
): FloatArray {
    val mean = power.average().toFloat()
    if (mean <= 0f) return FloatArray(power.size)
    val level = FloatArray(power.size)
    var sum = 0f
    for (i in power.indices) {
        sum += power[i]
        if (i >= averageHops) sum -= power[i - averageHops]
        val amplitude = sqrt((sum / averageHops).coerceAtLeast(0f) / mean)
        level[i] = if (logarithmic) ln(1f + 10f * amplitude) else amplitude
    }
    return FloatArray(power.size) { if (it < 2) 0f else (level[it] - level[it - 2]).coerceAtLeast(0f) }
}

/** A beat period in hops with the strength of its pulse train. */
private class Pulse(
    val period: Double,
    val phase: Double,
    val strength: Double,
)

/**
 * Finds the beat and bar grid of a window that starts at [windowStartMs] of the track. [harmony] is the optional
 * chroma of the same window, whose chord changes help to tell beat 1 from beat 3. Returns null without a pulse.
 */
fun detectBeatGrid(
    onsets: DjOnsets,
    windowStartMs: Double,
    harmony: DjChroma? = null,
): DjBeatGrid? {
    val x = sharpenOnsets(onsets.full)
    val lags = pulseCandidates(x)
    if (lags.isEmpty()) return null
    val smooth = triangular(x, SMOOTH_HOPS)
    val pulses = lags.map { refinePulse(x, smooth, it.first) to it.second }
    val (best, bestComb) = pulses.maxBy { (pulse, comb) -> pulse.strength * comb }
    if (best.strength <= 0.0) return null

    // Another tempo that explains the onsets almost as well, and is not just half or double time, means a guess.
    val rival =
        pulses
            .filter { (pulse, _) -> !sameTempo(pulse.period, best.period) }
            .maxOfOrNull { (pulse, comb) -> pulse.strength * comb } ?: 0.0
    val dominance = (1.0 - rival / (best.strength * bestComb)).coerceIn(0.0, 1.0)

    var period = best.period
    while (period * DJ_ONSET_HOP_MS > MAX_BEAT_MS) period /= 2
    while (period * DJ_ONSET_HOP_MS < MIN_BEAT_MS) period *= 2
    val phase = beatPhase(onsets, smooth, period)
    val clarity = ((pulseContrast(x, period, phase) - 1.15) / 1.35).coerceIn(0.0, 1.0)
    val steadiness = pulseSteadiness(x, period)
    val confidence = sqrt(clarity * steadiness) * (0.75 + 0.25 * (dominance * 4).coerceAtMost(1.0))

    val beats = ((x.size - 1 - phase) / period).toInt() + 1
    val bar = barPhase(onsets, harmony, period, phase, beats)
    return DjBeatGrid(
        beatMs = period * DJ_ONSET_HOP_MS,
        firstDownbeatMs = windowStartMs + (phase + bar.first * period) * DJ_ONSET_HOP_MS,
        confidence = confidence.toFloat(),
        downbeatConfidence = bar.second,
    )
}

/** Removes the slow level of the envelope so only what stands above its surroundings counts as an onset. */
private fun sharpenOnsets(onsets: FloatArray): FloatArray {
    val half = LOCAL_MEAN_HOPS
    val prefix = DoubleArray(onsets.size + 1)
    for (i in onsets.indices) prefix[i + 1] = prefix[i] + onsets[i]
    return FloatArray(onsets.size) { i ->
        val from = (i - half).coerceAtLeast(0)
        val to = (i + half + 1).coerceAtMost(onsets.size)
        (onsets[i] - (prefix[to] - prefix[from]) / (to - from)).toFloat().coerceAtLeast(0f)
    }
}

private fun triangular(
    x: FloatArray,
    radius: Int,
): FloatArray {
    val out = FloatArray(x.size)
    for (i in x.indices) {
        var sum = 0f
        for (d in -radius..radius) if (i + d in x.indices) sum += x[i + d] * (radius + 1 - abs(d))
        out[i] = sum / ((radius + 1) * (radius + 1))
    }
    return out
}

/** The strongest beat periods (in hops) of the comb-reinforced autocorrelation, with their relative score. */
private fun pulseCandidates(x: FloatArray): List<Pair<Double, Double>> {
    val smooth = triangular(x, 3)
    val mean = smooth.average()
    val v = DoubleArray(smooth.size) { smooth[it] - mean }
    val minLag = (60_000.0 / MAX_SEARCH_BPM / DJ_ONSET_HOP_MS).toInt()
    val maxLag = (60_000.0 / MIN_SEARCH_BPM / DJ_ONSET_HOP_MS).toInt()
    val longest = (maxLag * 4 + 4).coerceAtMost(v.size - 1)
    val energy = v.sumOf { it * it }
    if (energy <= 0.0) return emptyList()
    val r = DoubleArray(longest + 1)
    for (lag in minLag - 1..longest) {
        var cross = 0.0
        for (i in lag until v.size) cross += v[i] * v[i - lag]
        r[lag] = cross / energy * v.size / (v.size - lag)
    }
    val score = DoubleArray(maxLag + 2)
    for (lag in minLag..maxLag) {
        var sum = 0.0
        var count = 0
        for (m in 1..4) {
            val centre = lag * m
            if (centre + m > longest) break
            // The m-th multiple of a fractional period can sit up to m/2 hops away from the multiple of its integer lag.
            var peak = r[centre]
            for (d in -(m / 2)..(m / 2)) peak = maxOf(peak, r[centre + d])
            sum += peak
            count++
        }
        val octaves = ln(60_000.0 / DJ_ONSET_HOP_MS / lag / 115.0) / 0.9
        score[lag] = sum / count * (0.6 + 0.4 * exp(-0.5 * octaves * octaves))
    }
    return (minLag..maxLag)
        .filter { score[it] > 0.0 && score[it] >= score[(it - 1).coerceAtLeast(minLag)] && score[it] >= score[it + 1] }
        .sortedByDescending { score[it] }
        .take(MAX_CANDIDATES)
        .map { it.toDouble() to score[it] }
}

/** Narrows a whole-hop period to a fraction of a hop by following the pulse across the full window. */
private fun refinePulse(
    x: FloatArray,
    smooth: FloatArray,
    lag: Double,
): Pulse {
    var period = lag
    var best = -1.0
    var span = 0.02 * lag
    // The first pass must not step over the peak, whose width shrinks as the window holds more beats.
    var step = lag * lag / x.size / 4
    repeat(2) {
        val centre = period
        var candidate = centre - span
        while (candidate <= centre + span) {
            val power = harmonicPower(x, candidate)
            if (power > best) {
                best = power
                period = candidate
            }
            candidate += step
        }
        span = step
        step /= 12
    }
    val (phase, strength) = strongestPhase(smooth, period)
    return Pulse(period, phase, strength)
}

private fun harmonicPower(
    x: FloatArray,
    period: Double,
): Double {
    var power = 0.0
    for (harmonic in 1..4) {
        val (re, im) = phasor(x, 0, x.size, period / harmonic)
        power += (re * re + im * im) / harmonic
    }
    return power
}

private fun phasor(
    x: FloatArray,
    from: Int,
    to: Int,
    period: Double,
): Pair<Double, Double> {
    val step = 2.0 * PI / period
    val stepRe = cos(step)
    val stepIm = sin(step)
    var re = cos(step * from)
    var im = sin(step * from)
    var sumRe = 0.0
    var sumIm = 0.0
    for (i in from until to) {
        sumRe += x[i] * re
        sumIm += x[i] * im
        val next = re * stepRe - im * stepIm
        im = re * stepIm + im * stepRe
        re = next
    }
    return sumRe to sumIm
}

/** The offset of the pulse train that collects the most onset strength, and the mean strength it collects per beat. */
private fun strongestPhase(
    smooth: FloatArray,
    period: Double,
): Pair<Double, Double> {
    var bestPhase = 0.0
    var best = -1.0
    var phase = 0.0
    while (phase < period) {
        val mean = pulseMean(smooth, period, phase)
        if (mean > best) {
            best = mean
            bestPhase = phase
        }
        phase += 0.25
    }
    return bestPhase to best
}

/**
 * [strongestPhase] can lock onto the off-beat, where house puts its hats, bass and stabs. The kick and the snare
 * decide between the quarters of the beat instead, since that is what a listener taps along to.
 */
private fun beatPhase(
    onsets: DjOnsets,
    smooth: FloatArray,
    period: Double,
): Double {
    val base = strongestPhase(smooth, period).first
    val low = triangular(sharpenOnsets(onsets.low), SMOOTH_HOPS)
    val mid = triangular(sharpenOnsets(onsets.mid), SMOOTH_HOPS)
    val options = List(2) { (base + it * period / 2) % period }
    val lows = options.map { pulseMean(low, period, it) }
    val mids = options.map { pulseMean(mid, period, it) }
    val fulls = options.map { pulseMean(smooth, period, it) }

    fun share(
        values: List<Double>,
        i: Int,
    ): Double = values[i] / values.sum().coerceAtLeast(1e-9)
    val best = options.indices.maxBy { share(lows, it) + 0.7 * share(mids, it) + 0.7 * share(fulls, it) }
    if (best == 0) return base
    // The quarter only tells which part of the beat it is; the onsets around it tell where exactly.
    val centre = options[best]
    val reach = SMOOTH_HOPS * 2.0
    var refined = centre
    var strongest = -1.0
    var offset = -reach
    while (offset <= reach) {
        val at = (centre + offset + period) % period
        val mean = pulseMean(smooth, period, at)
        if (mean > strongest) {
            strongest = mean
            refined = at
        }
        offset += 0.25
    }
    return refined
}

private fun pulseMean(
    smooth: FloatArray,
    period: Double,
    phase: Double,
): Double {
    var sum = 0.0
    var count = 0
    var at = phase
    while (at < smooth.size - 1) {
        val i = at.toInt()
        val t = at - i
        sum += smooth[i] * (1 - t) + smooth[i + 1] * t
        count++
        at += period
    }
    return if (count == 0) 0.0 else sum / count
}

/** How much stronger the onsets on the beat are than those at any other moment: 1 is no beat at all. */
private fun pulseContrast(
    x: FloatArray,
    period: Double,
    phase: Double,
): Double {
    val peaks =
        FloatArray(x.size) { i ->
            var peak = 0f
            for (d in -4..4) if (i + d in x.indices) peak = maxOf(peak, x[i + d])
            peak
        }
    val average = peaks.average()
    if (average <= 0.0) return 0.0
    var sum = 0.0
    var count = 0
    var at = phase
    while (round(at) < peaks.size) {
        sum += peaks[at.roundToInt()]
        count++
        at += period
    }
    return if (count == 0) 0.0 else sum / count / average
}

/** 1 when every part of the window agrees on where the beat falls, 0 when the phase wanders. */
private fun pulseSteadiness(
    x: FloatArray,
    period: Double,
): Double {
    var best = 0.0
    // A dembow or an off-beat bass can weaken the beat itself, but then its double-time pulse stays steady.
    for (harmonic in 1..2) {
        var sumRe = 0.0
        var sumIm = 0.0
        var total = 0.0
        val segment = x.size / STEADINESS_SEGMENTS
        for (s in 0 until STEADINESS_SEGMENTS) {
            val (re, im) = phasor(x, s * segment, (s + 1) * segment, period / harmonic)
            sumRe += re
            sumIm += im
            total += hypot(re, im)
        }
        if (total > 0.0) best = maxOf(best, hypot(sumRe, sumIm) / total)
    }
    return ((best - 0.8) / 0.15).coerceIn(0.0, 1.0)
}

private fun sameTempo(
    a: Double,
    b: Double,
): Boolean {
    var ratio = a / b
    while (ratio < 0.7071) ratio *= 2
    while (ratio > 1.4142) ratio /= 2
    return abs(ratio - 1.0) < 0.03
}

/**
 * Picks which of the four beats opens the bar. Bars usually start on a kick, chords and sections change on beat
 * 1, and the backbeat snare falls on 2 and 4. Each cue votes in units of its own noise, so a cue that says
 * nothing in this track (four identical kicks, a held chord) does not drown the ones that do.
 */
private fun barPhase(
    onsets: DjOnsets,
    harmony: DjChroma?,
    period: Double,
    phase: Double,
    beats: Int,
): Pair<Int, Float> {
    if (beats < DJ_BEATS_PER_BAR * 4) return 0 to 0f
    val kick = DoubleArray(beats) { peakNear(onsets.low, phase + it * period) }
    val snare = DoubleArray(beats) { peakNear(onsets.mid, phase + it * period) }
    val votes = DoubleArray(DJ_BEATS_PER_BAR)
    addVotes(votes, kick, weight = 0.6)
    addVotes(votes, snare, weight = -0.5)
    if (harmony != null) {
        val span = 2 * period * DJ_ONSET_HOP_MS
        val change = DoubleArray(beats) { harmony.changeAt((phase + it * period) * DJ_ONSET_HOP_MS, span) }
        addVotes(votes, change, weight = 1.0)
        val level = DoubleArray(beats) { harmony.levelChangeAt((phase + it * period) * DJ_ONSET_HOP_MS, span) }
        addVotes(votes, level, weight = 0.5)
    }
    val order = votes.indices.sortedByDescending { votes[it] }
    val margin = votes[order[0]] - votes[order[1]]
    return order[0] to (margin / DOWNBEAT_SURE_MARGIN).coerceIn(0.0, 1.0).toFloat()
}

private fun peakNear(
    x: FloatArray,
    at: Double,
): Double {
    val centre = at.roundToInt()
    var peak = 0f
    for (i in centre - 4..centre + 6) if (i in x.indices) peak = maxOf(peak, x[i])
    return peak.toDouble()
}

private fun addVotes(
    votes: DoubleArray,
    perBeat: DoubleArray,
    weight: Double,
) {
    val n = perBeat.size / DJ_BEATS_PER_BAR
    val means = DoubleArray(DJ_BEATS_PER_BAR)
    for (i in 0 until n * DJ_BEATS_PER_BAR) means[i % DJ_BEATS_PER_BAR] += perBeat[i] / n
    var residual = 0.0
    for (i in 0 until n * DJ_BEATS_PER_BAR) {
        val d = perBeat[i] - means[i % DJ_BEATS_PER_BAR]
        residual += d * d
    }
    val error = sqrt(residual / (n * DJ_BEATS_PER_BAR - DJ_BEATS_PER_BAR) / n)
    val overall = means.average()
    // The floor keeps a perfectly quantized loop, whose residual is almost zero, from outvoting everything else.
    val scale = maxOf(error, 0.03 * abs(overall), 1e-9)
    for (j in votes.indices) votes[j] += weight * ((means[j] - overall) / scale).coerceIn(-MAX_VOTE, MAX_VOTE)
}

private const val MIN_SEARCH_BPM = 55.0
private const val MAX_SEARCH_BPM = 185.0
private const val MIN_BEAT_MS = 60_000.0 / 160
private const val MAX_BEAT_MS = 60_000.0 / 80
private const val MAX_CANDIDATES = 6
private const val SMOOTH_HOPS = 4
private const val LOCAL_MEAN_HOPS = 40
private const val STEADINESS_SEGMENTS = 8
private const val MAX_VOTE = 8.0
private const val DOWNBEAT_SURE_MARGIN = 6.0
