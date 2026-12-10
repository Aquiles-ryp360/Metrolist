package com.metrolist.shared.playback.ffmpeg

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A single RBJ low-shelf biquad used only during DJ-mode transitions to swap the
 * bass between the outgoing and incoming tracks, so two full basslines never play
 * at once. It is independent of the user's MetroEQ profile and is bypassed at 0 dB.
 * Not thread-safe; callers serialize access through the renderer's lock.
 */
internal class TransitionLowShelf(
    private val sampleRate: Int,
    private val channelCount: Int,
) {
    var gainDb: Double = 0.0
        set(value) {
            val clamped = value.coerceIn(-48.0, 0.0)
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

    private fun recompute() {
        if (gainDb == 0.0) {
            state.fill(0.0)
            return
        }
        val a = 10.0.pow(gainDb / 40.0)
        val w = 2.0 * PI * FREQUENCY_HZ / sampleRate
        val cosW = cos(w)
        val alpha = sin(w) / (2.0 * Q)
        val shelf = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1) + (a - 1) * cosW + shelf
        b0 = a * ((a + 1) - (a - 1) * cosW + shelf) / a0
        b1 = 2 * a * ((a - 1) - (a + 1) * cosW) / a0
        b2 = a * ((a + 1) - (a - 1) * cosW - shelf) / a0
        a1 = -2 * ((a - 1) + (a + 1) * cosW) / a0
        a2 = ((a + 1) + (a - 1) * cosW - shelf) / a0
    }

    /** Filters PCM16 [data] in a reused buffer, or returns it unchanged when bypassed. */
    fun process(data: ByteArray): ByteArray {
        if (gainDb == 0.0) return data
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
        const val FREQUENCY_HZ = 200.0
        const val Q = 0.707
    }
}
