package com.metrolist.shared.playback

import com.metrolist.shared.playback.ffmpeg.AudioDecoder

/** Backs [DjPcmProbe] with the desktop FFmpeg [AudioDecoder] used by the detection probes. */
internal class AudioDecoderPcmProbe(
    private val decoder: AudioDecoder,
) : DjPcmProbe {
    override val sampleRate: Int get() = decoder.sampleRate
    override val channels: Int get() = decoder.audioChannels
    override val durationMs: Long get() = decoder.duration
    override val lastDecodedPtsMs: Long? get() = decoder.lastDecodedPtsMs

    override fun seekTo(positionMs: Long) = decoder.seekTo(positionMs)

    override fun readPcmFrame(): ByteArray? = decoder.readPCMFrame()
}
