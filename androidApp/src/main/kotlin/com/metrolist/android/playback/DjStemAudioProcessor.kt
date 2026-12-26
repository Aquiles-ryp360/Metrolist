package com.metrolist.android.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.metrolist.shared.playback.DjStem
import com.metrolist.shared.playback.DjStemSwap
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Plays a separated voice, or the music without it, in place of the samples of one player's track. It sits first in the
 * chain, before the equalizer, the volume normalization and the change of speed, so all of them treat the stem like the
 * track it came from. [inputMediaUs] is the media time, on the sink's clock, of the buffer the player is handing over.
 */
internal class DjStemAudioProcessor(
    private val inputMediaUs: () -> Long,
) : BaseAudioProcessor() {
    private class Active(
        val swap: DjStemSwap,
        val mediaClockOffsetUs: Long,
    )

    @Volatile private var active: Active? = null

    /** Media time, on the sink's clock, of the next sample. */
    @Volatile private var nextUs = C.TIME_UNSET

    @Volatile private var format = AudioProcessor.AudioFormat.NOT_SET
    private var samples = ShortArray(0)

    fun accepts(stem: DjStem): Boolean = format.sampleRate == stem.sampleRate && format.channelCount == stem.channels

    fun play(
        swap: DjStemSwap,
        mediaClockOffsetUs: Long,
    ) {
        active = Active(swap, mediaClockOffsetUs)
    }

    /** Whether nothing that [swap] should replace has gone through yet. */
    fun isAhead(
        swap: DjStemSwap,
        mediaClockOffsetUs: Long,
    ): Boolean = nextUs.let { it == C.TIME_UNSET || swap.startsAfter((it - mediaClockOffsetUs) / 1_000.0) }

    fun stop() {
        active = null
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val frames = size / inputAudioFormat.bytesPerFrame
        val readUs = inputMediaUs()
        // Counting samples is exact. The time of the buffer only matters after a jump, and can be one buffer ahead otherwise.
        val expectedUs = nextUs
        val startUs = if (expectedUs == C.TIME_UNSET || abs(readUs - expectedUs) > MAX_CLOCK_GAP_US) readUs else expectedUs
        nextUs = startUs + frames * C.MICROS_PER_SECOND / inputAudioFormat.sampleRate
        val output = replaceOutputBuffer(size)
        val playing = active
        if (playing == null || !accepts(playing.swap.stem)) {
            output.put(inputBuffer)
        } else {
            val count = size / 2
            if (samples.size < count) samples = ShortArray(count)
            // Media3 PCM buffers use native byte order, which the short view inherits.
            inputBuffer.asShortBuffer().get(samples, 0, count)
            inputBuffer.position(inputBuffer.limit())
            playing.swap.process(samples, frames, (startUs - playing.mediaClockOffsetUs) / 1_000.0)
            output.asShortBuffer().put(samples, 0, count)
            output.position(size)
        }
        output.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        nextUs = C.TIME_UNSET
        format = inputAudioFormat
    }

    override fun onReset() {
        nextUs = C.TIME_UNSET
        format = AudioProcessor.AudioFormat.NOT_SET
    }

    private companion object {
        const val MAX_CLOCK_GAP_US = 30_000L
    }
}
