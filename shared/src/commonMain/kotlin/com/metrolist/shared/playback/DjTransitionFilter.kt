package com.metrolist.shared.playback

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The DJ-mode transition filters, shared by every platform. A 200 Hz RBJ low-shelf swaps the bass
 * between the outgoing and incoming tracks so two full basslines never overlap, and an RBJ high-pass
 * "filters out" the outgoing track as it leaves, the way a DJ sweeps a low-cut. Both are driven from
 * the crossfade progress through [djBassSwapGainsDb] and [djOutgoingHighPassHz], and are independent
 * of the user's MetroEQ profile. Each biquad is bypassed at 0 dB / at or below [HIGH_PASS_BYPASS_HZ],
 * so an idle filter leaves the PCM untouched. Not thread-safe; callers serialize access.
 */
class DjTransitionFilter(
    private val sampleRate: Int,
    private val channelCount: Int,
) {
    private val lowShelf = Biquad(channelCount)
    private val highPass = Biquad(channelCount)

    var bassSwapGainDb: Float = 0f
        set(value) {
            val clamped = value.coerceIn(LOW_SHELF_MIN_DB, 0f)
            if (clamped != field) {
                field = clamped
                if (clamped == 0f) {
                    lowShelf.bypass()
                } else {
                    lowShelf.setLowShelf(sampleRate, LOW_SHELF_HZ, clamped.toDouble(), Q)
                }
            }
        }

    var highPassCutoffHz: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, sampleRate / 2f - 1f)
            if (clamped != field) {
                field = clamped
                if (clamped <= HIGH_PASS_BYPASS_HZ) {
                    highPass.bypass()
                } else {
                    highPass.setHighPass(sampleRate, clamped.toDouble(), Q)
                }
            }
        }

    /** Filters interleaved PCM16 [samples] in place. [count] is the sample total (frames * channels). */
    fun processPcm16(
        samples: ShortArray,
        count: Int,
    ) {
        if (!lowShelf.bypassed) lowShelf.process(samples, count, channelCount)
        if (!highPass.bypassed) highPass.process(samples, count, channelCount)
    }

    fun reset() {
        lowShelf.resetState()
        highPass.resetState()
    }

    private companion object {
        const val LOW_SHELF_HZ = 200.0
        const val Q = 0.707
        const val LOW_SHELF_MIN_DB = -48f
        const val HIGH_PASS_BYPASS_HZ = 25f
    }
}

/**
 * A single stateful RBJ biquad over interleaved PCM16, with per-channel history. The coefficient
 * formulas match the validated desktop transition filters; the processing runs on PCM16 shorts so
 * Android's [androidx.media3.common.audio.AudioProcessor] chain and the shared analyzers reuse it.
 */
internal class Biquad(
    channelCount: Int,
) {
    var bypassed = true
        private set

    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0

    // Per channel: x1, x2, y1, y2.
    private val state = DoubleArray(channelCount * 4)

    fun bypass() {
        bypassed = true
        state.fill(0.0)
    }

    fun resetState() {
        state.fill(0.0)
    }

    fun setLowShelf(
        sampleRate: Int,
        freqHz: Double,
        gainDb: Double,
        q: Double,
    ) {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * freqHz / sampleRate
        val cosW = cos(w)
        val alpha = sin(w) / (2.0 * q)
        val shelf = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1) + (a - 1) * cosW + shelf
        b0 = a * ((a + 1) - (a - 1) * cosW + shelf) / a0
        b1 = 2 * a * ((a - 1) - (a + 1) * cosW) / a0
        b2 = a * ((a + 1) - (a - 1) * cosW - shelf) / a0
        a1 = -2 * ((a - 1) + (a + 1) * cosW) / a0
        a2 = ((a + 1) + (a - 1) * cosW - shelf) / a0
        bypassed = false
    }

    fun setHighPass(
        sampleRate: Int,
        cutoffHz: Double,
        q: Double,
    ) {
        val w = 2.0 * PI * cutoffHz / sampleRate
        val cosW = cos(w)
        val alpha = sin(w) / (2.0 * q)
        val a0 = 1 + alpha
        b0 = ((1 + cosW) / 2) / a0
        b1 = (-(1 + cosW)) / a0
        b2 = ((1 + cosW) / 2) / a0
        a1 = (-2 * cosW) / a0
        a2 = (1 - alpha) / a0
        bypassed = false
    }

    fun setPeaking(
        sampleRate: Int,
        freqHz: Double,
        gainDb: Double,
        q: Double,
    ) {
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * freqHz / sampleRate
        val alpha = sin(w) / (2.0 * q)
        val a0 = 1 + alpha / a
        b0 = (1 + alpha * a) / a0
        b1 = -2 * cos(w) / a0
        b2 = (1 - alpha * a) / a0
        a1 = b1
        a2 = (1 - alpha / a) / a0
        bypassed = false
    }

    fun process(
        samples: FloatArray,
        count: Int,
        channelCount: Int,
    ) {
        for (ch in 0 until channelCount) {
            val o = ch * 4
            var i = ch
            while (i < count) {
                val x = samples[i].toDouble()
                val y = b0 * x + b1 * state[o] + b2 * state[o + 1] - a1 * state[o + 2] - a2 * state[o + 3]
                state[o + 1] = state[o]
                state[o] = x
                state[o + 3] = state[o + 2]
                state[o + 2] = y
                samples[i] = y.toFloat()
                i += channelCount
            }
        }
    }

    fun process(
        samples: ShortArray,
        count: Int,
        channelCount: Int,
    ) {
        for (ch in 0 until channelCount) {
            val o = ch * 4
            var x1 = state[o]
            var x2 = state[o + 1]
            var y1 = state[o + 2]
            var y2 = state[o + 3]
            var i = ch
            while (i < count) {
                val x = samples[i].toDouble()
                val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                x2 = x1
                x1 = x
                y2 = y1
                y1 = y
                samples[i] = y.coerceIn(-32768.0, 32767.0).toInt().toShort()
                i += channelCount
            }
            state[o] = x1
            state[o + 1] = x2
            state[o + 2] = y1
            state[o + 3] = y2
        }
    }
}
