package com.metrolist.android.playback

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import kotlin.math.abs

internal class AudioPlayoutTracker {
    @Volatile var waitingForStart = false

    @Volatile var fade: PcmCrossfade.Fade? = null
    val pcmOutput: OutputProgress? get() = output?.takeIf { it.crossfade != null }

    internal class OutputProgress(
        val config: AudioOutputProvider.OutputConfig,
        val audioOutput: AudioOutput,
    ) {
        val crossfade =
            if (config.encoding == C.ENCODING_PCM_16BIT && !config.isOffload && !config.isTunneling) PcmCrossfade(this) else null

        @Volatile var writtenBytes = 0L

        @Volatile private var position = Position(-1L, playing = false)
        val positionUs: Long get() = position.us

        fun updatePosition(
            positionUs: Long,
            playing: Boolean = position.playing,
        ) {
            position = Position(positionUs, playing)
        }

        // Media3 can go 250 ms between position reads, so carry the last one forward. Paused or starved output does not advance.
        fun currentPositionUs(speed: Float): Long {
            val last = position
            if (last.us <= 0L || !last.playing) return last.us.coerceAtLeast(0L)
            val rate = if (config.usePlaybackParameters) speed else 1f
            val estimateUs = last.us + ((SystemClock.elapsedRealtime() - last.readAtMs) * 1_000L * rate).toLong()
            return minOf(estimateUs, writtenDurationUs() ?: estimateUs).coerceAtLeast(last.us)
        }

        // AudioTrack positions already count media time when it applies the playback speed itself.
        fun mediaUs(
            outputUs: Long,
            speed: Float,
        ): Float = if (config.usePlaybackParameters) outputUs.toFloat() else outputUs * speed

        // The media time the sink reported for [anchorPositionUs]. Read and written on the playback thread only.
        var anchorMediaUs = C.TIME_UNSET
        var anchorPositionUs = 0L

        fun writtenDurationUs(): Long? =
            if (Util.isEncodingLinearPcm(config.encoding)) {
                Util.sampleCountToDurationUs(
                    writtenBytes / Util.getPcmFrameSize(config.encoding, Integer.bitCount(config.channelMask)),
                    config.sampleRate,
                )
            } else {
                null
            }
    }

    private class Position(
        val us: Long,
        val playing: Boolean,
    ) {
        val readAtMs = SystemClock.elapsedRealtime()
    }

    internal class Checkpoint(
        val output: OutputProgress?,
        @Volatile var endUs: Long? = null,
    )

    @Volatile private var output: OutputProgress? = null

    @Volatile private var sinkPositionUs = C.TIME_UNSET

    /** Media time, on the sink's clock, of the buffer the player is handing to the sink. Read on the playback thread. */
    var inputMediaUs = C.TIME_UNSET
        private set
    private var processingParameters = PlaybackParameters.DEFAULT
    private var pendingCheckpoint: Checkpoint? = null

    fun checkpoint(parameters: PlaybackParameters): Checkpoint {
        val current = output
        return Checkpoint(current).also { checkpoint ->
            if (current?.config?.usePlaybackParameters == true || processingParameters == parameters) {
                checkpoint.endUs = current?.writtenDurationUs()
            } else {
                pendingCheckpoint = checkpoint
            }
        }
    }

    fun hasPlayed(checkpoint: Checkpoint): Boolean =
        checkpoint.output == null || checkpoint.output !== output ||
            checkpoint.endUs?.let { checkpoint.output.positionUs > it } == true

    /** What the sink's clock reads when the player is at [playerPositionUs]; Media3 counts it from a large constant. */
    fun mediaClockOffsetUs(playerPositionUs: Long): Long {
        val sink = sinkPositionUs.takeIf { it != C.TIME_UNSET } ?: return MEDIA_CLOCK_OFFSET_US
        val measured = sink - playerPositionUs
        // Only an item that followed another in the same player has a different offset. The measurement carries the
        // jitter of reading two threads' clocks, so the exact constant is used whenever it explains what was read.
        return if (abs(measured - MEDIA_CLOCK_OFFSET_US) < MEDIA_CLOCK_TOLERANCE_US) MEDIA_CLOCK_OFFSET_US else measured
    }

    /** Media time, on the sink's clock, of the next sample written to [progress]; null until the sink has reported a position. */
    private fun writtenMediaUs(progress: OutputProgress): Long? {
        if (progress.anchorMediaUs == C.TIME_UNSET) return null
        val aheadUs = (progress.writtenDurationUs() ?: return null) - progress.anchorPositionUs
        val speed = if (progress.config.usePlaybackParameters) 1f else processingParameters.speed
        return progress.anchorMediaUs + (aheadUs * speed.toDouble()).toLong()
    }

    /** Pairs every media position the sink computes with the output position it came from. */
    fun wrap(sink: AudioSink): AudioSink =
        object : ForwardingAudioSink(sink) {
            override fun getCurrentPositionUs(sourceEnded: Boolean): Long =
                super.getCurrentPositionUs(sourceEnded).also { mediaUs ->
                    if (mediaUs == AudioSink.CURRENT_POSITION_NOT_SET) return@also
                    sinkPositionUs = mediaUs
                    output?.let {
                        it.anchorMediaUs = mediaUs
                        it.anchorPositionUs = it.positionUs.coerceAtLeast(0L)
                    }
                }

            override fun handleBuffer(
                buffer: ByteBuffer,
                presentationTimeUs: Long,
                encodedAccessUnitCount: Int,
            ): Boolean {
                inputMediaUs = presentationTimeUs
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            }

            override fun flush() {
                sinkPositionUs = C.TIME_UNSET
                super.flush()
            }
        }

    fun wrap(processors: AudioProcessorChain): AudioProcessorChain =
        object : AudioProcessorChain by processors {
            override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters =
                processors.applyPlaybackParameters(playbackParameters).also { applied ->
                    processingParameters = applied
                    // Media3 calls this only after writing the previous processors' tails to the output.
                    pendingCheckpoint?.let { checkpoint ->
                        checkpoint.endUs = output?.writtenDurationUs()
                        pendingCheckpoint = null
                    }
                }
        }

    fun wrap(provider: AudioOutputProvider): AudioOutputProvider =
        object : ForwardingAudioOutputProvider(provider) {
            override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
                val delegate = super.getAudioOutput(config)
                var progress = OutputProgress(config, delegate).also { output = it }
                return object : ForwardingAudioOutput(delegate) {
                    override fun write(
                        buffer: ByteBuffer,
                        encodedAccessUnitCount: Int,
                        presentationTimeUs: Long,
                    ): Boolean {
                        val before = buffer.position()
                        val handled =
                            progress.crossfade?.write(
                                buffer,
                                waitingForStart,
                                fade,
                                writtenMediaUs(progress),
                                encodedAccessUnitCount,
                                presentationTimeUs,
                            )
                                ?: super.write(buffer, encodedAccessUnitCount, presentationTimeUs)
                        progress.writtenBytes += buffer.position() - before
                        return handled
                    }

                    override fun getPositionUs(): Long = super.getPositionUs().also { progress.updatePosition(it) }

                    override fun play() {
                        super.play()
                        progress.updatePosition(super.getPositionUs(), playing = true)
                    }

                    override fun pause() {
                        super.pause()
                        progress.updatePosition(super.getPositionUs(), playing = false)
                    }

                    override fun flush() {
                        super.flush()
                        progress = OutputProgress(config, delegate).also { output = it }
                    }

                    override fun release() {
                        super.release()
                        if (output === progress) output = null
                    }
                }
            }
        }

    private companion object {
        // ExoPlayer's renderer clock for the first item of a player starts here instead of at 0.
        const val MEDIA_CLOCK_OFFSET_US = 1_000_000_000_000L
        const val MEDIA_CLOCK_TOLERANCE_US = 300_000L
    }
}
