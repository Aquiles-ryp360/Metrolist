package com.metrolist.shared.playback.ffmpeg

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A single RBJ high-pass biquad used only during DJ-mode transitions to "filter out" the
 * outgoing track: raising the cutoff thins the track so it lifts away as it leaves, the way
 * a DJ sweeps a low-cut (high-pass) filter. Bypassed at or below [BYPASS_HZ]. Independent of
 * the user's MetroEQ profile. Not thread-safe; callers serialize access through the renderer lock.
 */
internal class TransitionHighPass(
    private val sampleRate: Int,
    private val channelCount: Int,
) {
    var cutoffHz: Double = 0.0
        set(value) {
            val clamped = value.coerceIn(0.0, sampleRate / 2.0 - 1.0)
            if (clamped != field) {
                field = clamped
                recompute()
            }
        }

    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0

    // Per channel: x1, x2, y1, y2.
    private val state = DoubleArray(channelCount * 4)
    private var output = ByteArray(0)

    private val bypassed: Boolean get() = cutoffHz <= BYPASS_HZ

    private fun recompute() {
        if (bypassed) {
            state.fill(0.0)
            return
        }
        val w = 2.0 * PI * cutoffHz / sampleRate
        val cosW = cos(w)
        val alpha = sin(w) / (2.0 * Q)
        val a0 = 1 + alpha
        b0 = ((1 + cosW) / 2) / a0
        b1 = (-(1 + cosW)) / a0
        b2 = ((1 + cosW) / 2) / a0
        a1 = (-2 * cosW) / a0
        a2 = (1 - alpha) / a0
    }

    /** Filters PCM16 [data] in a reused buffer, or returns it unchanged when bypassed. */
    fun process(data: ByteArray): ByteArray {
        if (bypassed) return data
        val count = data.size / 2
        if (output.size < data.size) output = ByteArray(data.size)
        if (data.size % 2 != 0) output[data.size - 1] = data[data.size - 1]
        for (ch in 0 until channelCount) {
            val o = ch * 4
            var x1 = state[o]
            var x2 = state[o + 1]
            var y1 = state[o + 2]
            var y2 = state[o + 3]
            var i = ch
            while (i < count) {
                val idx = 2 * i
                val x = ((data[idx].toInt() and 0xff) or (data[idx + 1].toInt() shl 8)).toShort().toDouble()
                val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                x2 = x1
                x1 = x
                y2 = y1
                y1 = y
                val s = y.coerceIn(-32768.0, 32767.0).toInt()
                output[idx] = (s and 0xff).toByte()
                output[idx + 1] = ((s shr 8) and 0xff).toByte()
                i += channelCount
            }
            state[o] = x1
            state[o + 1] = x2
            state[o + 2] = y1
            state[o + 3] = y2
        }
        return output
    }

    private companion object {
        const val Q = 0.707
        const val BYPASS_HZ = 25.0
    }
}
