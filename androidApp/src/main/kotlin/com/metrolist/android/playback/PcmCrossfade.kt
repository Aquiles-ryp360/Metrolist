package com.metrolist.android.playback

import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.Util
import com.metrolist.shared.playback.DjDeckProcessor
import com.metrolist.shared.playback.DjTimedMix
import com.metrolist.shared.playback.playbackCrossfadeGains
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

// A system effect can take volume control for the entire audio session. Fade each track before Android mixes them.
internal class PcmCrossfade(
    private val output: AudioPlayoutTracker.OutputProgress,
) {
    class Fade(
        val incoming: Boolean,
        val progress: Float,
        val durationMs: Long,
        val speed: Float,
        private val outgoing: AudioPlayoutTracker.OutputProgress,
        val deck: Deck? = null,
    ) {
        private val startUs = outgoing.currentPositionUs(speed)

        // Both tracks follow the outgoing playout clock between updates. The fade keeps moving while the main thread is busy
        // and holds while playback is paused or the outgoing track is stalled.
        fun progressAfter(queuedMediaUs: Float): Float =
            progress + (outgoing.mediaUs(outgoing.currentPositionUs(speed) - startUs, speed) + queuedMediaUs) / (durationMs * 1_000f)
    }

    /** One side of a [DjTimedMix], which shapes the samples by the media time they play at instead of by [Fade.progress]. */
    class Deck(
        val mix: DjTimedMix,
        val mediaClockOffsetUs: Long,
    )

    private val channels = Integer.bitCount(output.config.channelMask)
    private val frameBytes = channels * 2
    private var scratch = AudioProcessor.EMPTY_BUFFER
    private var lastGain = 1f
    private var pending: ByteBuffer? = null
    private var deckProcessor: DjDeckProcessor? = null
    private var deckSamples = ShortArray(0)
    private var nextMixMs = Double.NaN

    fun write(
        buffer: ByteBuffer,
        waiting: Boolean,
        fade: Fade?,
        mediaUs: Long?,
        encodedAccessUnitCount: Int,
        presentationTimeUs: Long,
    ): Boolean {
        val data =
            pending ?: when {
                waiting -> {
                    // Media3 needs pending audio to become ready. Leave the rest unscaled until we know if this is a fade or a skip.
                    if (output.writtenBytes > 0) return false
                    lastGain = 0f
                    scale(buffer, 1, 0f).also { lastGain = 1f }
                }

                fade == null -> {
                    deckProcessor = null
                    // A fade can end a few steps early, so ramp the rest instead of jumping to full level.
                    if (lastGain == 1f) buffer else scale(buffer, buffer.remaining() / frameBytes, 1f)
                }

                fade.deck != null -> {
                    playDeck(buffer, fade.deck, fade.incoming, mediaUs)
                }

                else -> {
                    // Target the end of this block on the playout clock, including PCM already queued in AudioTrack.
                    val frames = buffer.remaining() / frameBytes
                    val endUs = Util.sampleCountToDurationUs(output.writtenBytes / frameBytes + frames, output.config.sampleRate)
                    val queuedUs = (endUs - output.currentPositionUs(fade.speed)).coerceAtLeast(0L)
                    val gains = playbackCrossfadeGains(fade.progressAfter(output.mediaUs(queuedUs, fade.speed)))
                    if (output.writtenBytes <= frameBytes && fade.incoming) lastGain = 0f
                    scale(buffer, frames, if (fade.incoming) gains.second else gains.first)
                }
            }
        // A nonblocking write can consume only part of the block. Retry those exact samples without scaling them twice.
        val start = data.position()
        val handled = output.audioOutput.write(data, encodedAccessUnitCount, presentationTimeUs)
        pending = if (handled) null else data
        if (data !== buffer) buffer.position(buffer.position() + (data.position() - start))
        return handled && !buffer.hasRemaining()
    }

    private fun playDeck(
        input: ByteBuffer,
        deck: Deck,
        incoming: Boolean,
        mediaUs: Long?,
    ): ByteBuffer {
        val mix = deck.mix
        val sampleRate = output.config.sampleRate
        val processor =
            deckProcessor?.takeIf { it.mix == mix } ?: DjDeckProcessor(mix, incoming, sampleRate, channels).also {
                deckProcessor = it
                nextMixMs = Double.NaN
            }
        val count = input.remaining() / 2
        val frames = count / channels
        val readMixMs =
            if (mediaUs == null) {
                // Audio queued before playback starts belongs to the run-up, which is silent for the incoming track.
                Double.NEGATIVE_INFINITY
            } else {
                val mediaMs = (mediaUs - deck.mediaClockOffsetUs) / 1_000.0
                if (incoming) (mediaMs - mix.inDropMs) / mix.speed else mediaMs - mix.outDropMs
            }
        // The playout clock is read in steps of a few milliseconds. Following it slowly keeps the sweeps smooth.
        val drift = readMixMs - nextMixMs
        val mixMs = if (abs(drift) < MAX_CLOCK_DRIFT_MS) nextMixMs + drift * CLOCK_FOLLOW else readMixMs
        nextMixMs = mixMs + frames * 1_000.0 / sampleRate
        if (deckSamples.size < count) deckSamples = ShortArray(count)
        input.asShortBuffer().get(deckSamples, 0, count)
        processor.process(deckSamples, frames, mixMs)
        if (scratch.capacity() < count * 2) scratch = ByteBuffer.allocateDirect(count * 2).order(ByteOrder.nativeOrder())
        scratch.clear()
        scratch.asShortBuffer().put(deckSamples, 0, count)
        scratch.limit(count * 2)
        lastGain = processor.level
        return scratch
    }

    private fun scale(
        input: ByteBuffer,
        frames: Int,
        gain: Float,
    ): ByteBuffer {
        val size = frames * frameBytes
        if (scratch.capacity() < size) scratch = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        scratch.clear()
        var offset = input.position()
        val step = (gain - lastGain) / frames
        repeat(frames) { frame ->
            val level = lastGain + step * (frame + 1)
            repeat(channels) {
                scratch.putShort((input.getShort(offset) * level).toInt().toShort())
                offset += 2
            }
        }
        lastGain = gain
        scratch.flip()
        return scratch
    }

    private companion object {
        const val MAX_CLOCK_DRIFT_MS = 12.0
        const val CLOCK_FOLLOW = 0.05
    }
}
