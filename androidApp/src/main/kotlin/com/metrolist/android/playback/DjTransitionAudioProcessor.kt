package com.metrolist.android.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.metrolist.shared.playback.DjTransitionFilter
import java.nio.ByteBuffer
import timber.log.Timber

/**
 * Applies the DJ-mode bass-swap low-shelf and "filter out" high-pass to one player's output during a
 * transition. The crossfade loop pushes [lowShelfGainDb] and [highPassCutoffHz]; at 0 dB / 0 Hz the
 * PCM passes through untouched, so the processor stays in the chain cheaply when DJ mode is idle.
 * Bypasses non-16-bit PCM to avoid failing playback on unsupported formats.
 */
@OptIn(UnstableApi::class)
internal class DjTransitionAudioProcessor : BaseAudioProcessor() {
    @Volatile
    var lowShelfGainDb = 0f

    @Volatile
    var highPassCutoffHz = 0f

    private var filter: DjTransitionFilter? = null
    private var samples = ShortArray(0)

    // Diagnostic: confirm the filter actually touches audio once per transition.
    private var loggedActive = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) return AudioProcessor.AudioFormat.NOT_SET
        filter = DjTransitionFilter(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val output = replaceOutputBuffer(size)
        val filter = filter
        val count = size / 2
        if (samples.size < count) samples = ShortArray(count)
        // Media3 PCM buffers use native byte order, which the short view inherits.
        inputBuffer.asShortBuffer().get(samples, 0, count)
        inputBuffer.position(inputBuffer.limit())
        if (filter != null) {
            filter.bassSwapGainDb = lowShelfGainDb
            filter.highPassCutoffHz = highPassCutoffHz
            filter.processPcm16(samples, count)
            if (!loggedActive && (lowShelfGainDb != 0f || highPassCutoffHz != 0f)) {
                loggedActive = true
                Timber.tag("MusicService").d(
                    "[DJ-A3] filter processing audio: lowShelf=%.1fdB highPass=%.0fHz",
                    lowShelfGainDb,
                    highPassCutoffHz,
                )
            }
        }
        output.asShortBuffer().put(samples, 0, count)
        output.position(count * 2)
        output.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        filter?.reset()
        loggedActive = false
    }

    override fun onReset() {
        filter = null
    }
}
