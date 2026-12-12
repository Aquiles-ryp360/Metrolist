package com.metrolist.shared.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class TempoEstimate(
    val bpm: Float,
    val confidence: Float, // 0..1, relative strength of the detected pulse
    val beatPhaseMs: Float, // offset of the first detected beat within the window
)

/**
 * Builds an onset-strength envelope from interleaved PCM16 [blocks], one value per [hopMs].
 *
 * The signal is downmixed to mono and split into three bands with cheap one-pole filters: a low
 * band (kick, below ~150 Hz), a mid band (the snare/clap body of a dembow, ~150 Hz–2 kHz) and a
 * high band (hats, above ~5 kHz). The per-hop half-wave-rectified energy flux of the three bands
 * is summed. Half-wave rectification keeps only rising energy, so sustained content (pads, vocals,
 * bass lines) contributes little flux while percussive transients spike, which makes the beat
 * pulse far clearer than a broadband envelope. Returns null without enough audio.
 */
fun onsetEnvelopePcm16(
    blocks: List<ByteArray>,
    channelCount: Int,
    sampleRate: Int,
    hopMs: Int = 10,
): FloatArray? {
    if (channelCount <= 0 || sampleRate <= 0 || hopMs <= 0) return null
    var totalShorts = 0
    for (data in blocks) totalShorts += data.size / 2
    val monoLen = totalShorts / channelCount
    if (monoLen < 64) return null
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
    val samplesPerHop = (sampleRate.toLong() * hopMs / 1000L).toInt().coerceAtLeast(1)
    val nHops = monoLen / samplesPerHop
    if (nHops <= 16) return null
    val aLow = exp(-2.0 * PI * 150.0 / sampleRate).toFloat()
    val aMid = exp(-2.0 * PI * 2000.0 / sampleRate).toFloat()
    val aHigh = exp(-2.0 * PI * 5000.0 / sampleRate).toFloat()
    val env = FloatArray(nHops)
    var lpLow = 0f
    var lpMid = 0f
    var lpHigh = 0f
    var sumLow = 0.0
    var sumMid = 0.0
    var sumHigh = 0.0
    var n = 0
    var hop = 0
    var prevLow = 0.0
    var prevMid = 0.0
    var prevHigh = 0.0
    for (idx in 0 until monoLen) {
        val v = mono[idx]
        lpLow = (1f - aLow) * v + aLow * lpLow
        lpMid = (1f - aMid) * v + aMid * lpMid
        lpHigh = (1f - aHigh) * v + aHigh * lpHigh
        val low = lpLow
        val mid = lpMid - lpLow
        val high = v - lpHigh
        sumLow += (low * low).toDouble()
        sumMid += (mid * mid).toDouble()
        sumHigh += (high * high).toDouble()
        n++
        if (n >= samplesPerHop) {
            val eLow = sqrt(sumLow / n)
            val eMid = sqrt(sumMid / n)
            val eHigh = sqrt(sumHigh / n)
            if (hop < nHops) {
                env[hop] =
                    (
                        (eLow - prevLow).coerceAtLeast(0.0) +
                            (eMid - prevMid).coerceAtLeast(0.0) +
                            (eHigh - prevHigh).coerceAtLeast(0.0)
                    ).toFloat()
            }
            prevLow = eLow
            prevMid = eMid
            prevHigh = eHigh
            sumLow = 0.0
            sumMid = 0.0
            sumHigh = 0.0
            n = 0
            hop++
        }
    }
    return env.takeIf { it.size > 16 }
}

/**
 * Estimates tempo (BPM), a 0..1 confidence and the first-beat phase from an [onset] envelope
 * sampled every [hopMs], folding octaves into [minBpm]..[maxBpm]. Returns null when the signal
 * has no usable periodicity.
 *
 * Tempo is chosen from a comb-reinforced normalized autocorrelation: each candidate lag is scored
 * together with its 2x/3x/4x multiples, so a real pulse (whose period repeats at every multiple)
 * beats an incidental correlation, and a gentle log-normal prior around 120 BPM breaks octave ties.
 * Confidence combines how dominant that pulse is (its autocorrelation strength and its contrast
 * against the other lags) with how spiky the onset envelope is (crest factor): a steady, percussive
 * beat scores high, while smooth or ambiguous material is pushed down so it falls below the gate.
 */
fun detectTempo(
    onset: FloatArray,
    hopMs: Int,
    minBpm: Float = 80f,
    maxBpm: Float = 160f,
): TempoEstimate? {
    if (onset.size < 32 || hopMs <= 0) return null
    // Smooth the envelope (3-tap moving average) to tame per-hop noise, then remove the mean.
    val smoothed =
        FloatArray(onset.size) { i ->
            val a = onset[if (i > 0) i - 1 else 0]
            val b = onset[i]
            val c = onset[if (i < onset.size - 1) i + 1 else onset.size - 1]
            (a + b + c) / 3f
        }
    val mean = smoothed.average().toFloat()
    val x = FloatArray(smoothed.size) { smoothed[it] - mean }

    val hopsPerMinute = 60_000f / hopMs
    val minLag = (hopsPerMinute / 185f).roundToInt().coerceAtLeast(1)
    val maxLag = (hopsPerMinute / 55f).roundToInt().coerceAtMost(x.size - 1)
    if (maxLag <= minLag) return null

    // Normalized autocorrelation up to 4x the slowest lag, so comb harmonics can be read off.
    val maxNeeded = (maxLag * 4).coerceAtMost(x.size - 1)
    val r = DoubleArray(maxNeeded + 1)
    for (lag in 1..maxNeeded) {
        var cross = 0.0
        var energyA = 0.0
        var energyB = 0.0
        var i = lag
        while (i < x.size) {
            val a = x[i].toDouble()
            val b = x[i - lag].toDouble()
            cross += a * b
            energyA += a * a
            energyB += b * b
            i++
        }
        val denom = sqrt(energyA * energyB)
        r[lag] = if (denom > 0.0) cross / denom else 0.0
    }

    // Comb score (lag reinforced by its multiples) weighted by a gentle prior around 120 BPM.
    val priorCenter = ln(120.0)
    val priorSigma = 0.9
    val comb = DoubleArray(maxLag + 1)
    var bestLag = -1
    var bestComb = -1.0
    for (lag in minLag..maxLag) {
        var s = r[lag]
        var count = 1
        for (m in intArrayOf(2, 3, 4)) {
            val ll = lag * m
            if (ll <= maxNeeded) {
                s += r[ll]
                count++
            }
        }
        s /= count
        val bpm = (hopsPerMinute / lag).toDouble()
        val z = (ln(bpm) - priorCenter) / priorSigma
        val w = exp(-0.5 * z * z)
        val score = s * (0.6 + 0.4 * w)
        comb[lag] = score
        if (score > bestComb) {
            bestComb = score
            bestLag = lag
        }
    }
    if (bestLag <= 0 || bestComb <= 0.0) return null

    // Contrast: how far the winning comb score stands above the median of the candidates.
    val positives = ArrayList<Double>()
    for (lag in minLag..maxLag) if (comb[lag] > 0.0) positives.add(comb[lag])
    positives.sort()
    val median = if (positives.isEmpty()) 0.0 else positives[positives.size / 2]
    val contrast = ((bestComb - median) / (bestComb + 1e-9)).coerceIn(0.0, 1.0)
    val strength = r[bestLag].coerceAtLeast(0.0)
    val confRaw = 0.5 * strength + 0.5 * contrast

    // Peakiness: a percussive beat gives a spiky envelope (high crest factor); pads and swells
    // stay smooth. This is what separates a true beat from mere periodicity in sustained content.
    val pos = ArrayList<Float>()
    for (v in x) if (v > 0f) pos.add(v)
    if (pos.isEmpty()) return null
    pos.sort()
    val p99 = pos[((pos.size - 1) * 99) / 100]
    var meanPos = 0.0
    for (v in pos) meanPos += v
    meanPos /= pos.size
    val crest = p99 / (meanPos + 1e-9)
    // Compressed, limited masters (modern pop, reggaeton, trap) keep a low crest factor even with a
    // hard beat, so peakiness attenuates rather than annihilates: it holds a 0.4 floor and only
    // pulls the confidence down when the envelope is genuinely smooth, letting confRaw (pulse
    // dominance) lead. Smooth, beatless content still has both a weak confRaw and a low floor.
    val peakiness = 0.4 + 0.6 * ((crest - 2.0) / (6.0 - 2.0)).coerceIn(0.0, 1.0)
    val confidence = (confRaw * peakiness).coerceIn(0.0, 1.0).toFloat()

    var bpm = hopsPerMinute / bestLag
    while (bpm < minBpm) bpm *= 2f
    while (bpm > maxBpm) bpm /= 2f

    println(
        "[DJ-DSP] bpm=${bpm.roundToInt()} conf=${(confidence * 100).toInt()}% " +
            "strength=${(strength * 100).toInt()} contrast=${(contrast * 100).toInt()} " +
            "crest=${(crest * 10).roundToInt() / 10.0} peakiness=${(peakiness * 100).toInt()} " +
            "confRaw=${(confRaw * 100).toInt()}",
    )

    // First-beat phase: the pulse-train offset (period bestLag) with the most onset energy.
    var bestPhase = 0
    var bestPhaseScore = -1.0
    for (phase in 0 until bestLag) {
        var acc = 0.0
        var i = phase
        while (i < onset.size) {
            acc += onset[i]
            i += bestLag
        }
        if (acc > bestPhaseScore) {
            bestPhaseScore = acc
            bestPhase = phase
        }
    }
    return TempoEstimate(bpm, confidence, bestPhase.toFloat() * hopMs)
}

/**
 * DJ beatmatch (Phase 2b): the playback-speed factor to apply to the incoming track so its tempo
 * matches the outgoing one. The incoming BPM is folded by octaves toward the outgoing before the
 * ratio is taken (so 90 vs 180 are treated as the same tempo). Returns null when matching would
 * need a stretch beyond [tolerance] (default ±6%), i.e. the two tempos are too far apart to blend.
 */
fun beatmatchSpeed(
    outgoingBpm: Float,
    incomingBpm: Float,
    tolerance: Float = 0.06f,
): Float? {
    if (!outgoingBpm.isFinite() || !incomingBpm.isFinite() || outgoingBpm <= 0f || incomingBpm <= 0f) return null
    var folded = incomingBpm
    while (folded < outgoingBpm / 1.414f) folded *= 2f
    while (folded > outgoingBpm * 1.414f) folded /= 2f
    val speed = outgoingBpm / folded
    return if (abs(speed - 1f) <= tolerance) speed.coerceIn(0.5f, 2f) else null
}

/**
 * DJ beatmatch (Phase 2c): how long to hold the incoming track back (ms, in `[0, periodMs)`) before
 * it starts, so its beats land on the outgoing track's beats through the crossfade. Returns null
 * when the inputs are unusable.
 *
 * Everything is in the outgoing track's wall clock, with t=0 the instant the fade begins. The
 * outgoing beat grid is reconstructed from the window its phase was measured in
 * ([outgoingWindowStartMs] + [outgoingBeatPhaseMs] + k*period) and read at the current
 * [outgoingPositionMs]; its next beat falls at `(outgoingWindowStartMs + outgoingBeatPhaseMs -
 * outgoingPositionMs) mod period`. The incoming is measured from its own position 0 and plays at
 * [incomingSpeed] (the beatmatch factor), so its first beat lands at `incomingBeatPhaseMs/speed`
 * after it starts. The delay shifts the incoming so those two grids coincide. Phases are measured
 * at the transition itself (incoming start, outgoing end), so no long tempo extrapolation is needed.
 */
fun beatAlignDelayMs(
    outgoingWindowStartMs: Float,
    outgoingBeatPhaseMs: Float,
    outgoingPositionMs: Float,
    incomingBeatPhaseMs: Float,
    incomingSpeed: Float,
    periodMs: Float,
): Float? {
    if (!periodMs.isFinite() || periodMs <= 0f || incomingSpeed <= 0f) return null
    if (!outgoingWindowStartMs.isFinite() || !outgoingBeatPhaseMs.isFinite() ||
        !outgoingPositionMs.isFinite() || !incomingBeatPhaseMs.isFinite()
    ) {
        return null
    }
    val raw = (outgoingWindowStartMs + outgoingBeatPhaseMs - outgoingPositionMs) - incomingBeatPhaseMs / incomingSpeed
    var d = raw % periodMs
    if (d < 0f) d += periodMs
    return d
}

/**
 * DJ mode (Phase 2, online second opinion): raises the confidence of a [detected] tempo when an
 * independent [externalBpm] (e.g. from an AI/web lookup) agrees with it, after folding octaves so
 * half-time and double-time count as agreement. The DSP estimate remains the source of truth for
 * the BPM value; the external opinion only corroborates it. On agreement the confidence is lifted
 * to at least [corroboratedFloor]; on disagreement or a missing value it is returned unchanged, so
 * a wrong lookup can never push a track past the beatmatch gate on its own.
 */
fun corroboratedConfidence(
    detected: TempoEstimate,
    externalBpm: Float?,
    tolerance: Float = 0.06f,
    corroboratedFloor: Float = 0.9f,
): Float {
    if (externalBpm == null || !externalBpm.isFinite() || externalBpm <= 0f || detected.bpm <= 0f) {
        return detected.confidence
    }
    var folded = externalBpm
    while (folded < detected.bpm / 1.414f) folded *= 2f
    while (folded > detected.bpm * 1.414f) folded /= 2f
    val agrees = abs(folded - detected.bpm) <= detected.bpm * tolerance
    return if (agrees) maxOf(detected.confidence, corroboratedFloor) else detected.confidence
}
