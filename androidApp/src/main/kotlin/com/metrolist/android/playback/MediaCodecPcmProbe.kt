package com.metrolist.android.playback

import android.content.Context
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.core.net.toUri
import com.metrolist.innertubex.sabr.ExperimentalSabrApi
import com.metrolist.shared.playback.DjPcmProbe
import com.metrolist.shared.playback.SeekableMediaSource
import com.metrolist.shared.playback.ffmpeg.DirectPlaybackCache
import com.metrolist.shared.playback.ffmpeg.HttpRangeInputStream
import com.metrolist.shared.playback.ffmpeg.SabrInputStream
import com.metrolist.shared.youtube.playback.PlaybackResource
import com.metrolist.shared.youtube.playback.sabrAudioPlaybackChunks
import io.ktor.client.HttpClient
import java.io.File
import java.io.IOException
import kotlin.math.abs

/**
 * Decodes short windows of a [PlaybackResource] into PCM16 so the shared DJ probes can estimate tempo,
 * key and envelope on Android without FFmpeg. It reuses the app's own SABR/range sources (the ones the
 * player streams through) behind a [MediaDataSource] fed to [MediaExtractor] + [MediaCodec], so the
 * SABR protocol and range logic are not duplicated. Detection only; it never touches playback.
 */
internal class MediaCodecPcmProbe private constructor(
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    private val source: SeekableMediaSource?,
    private val dataSource: SeekableSourceMediaDataSource?,
    override val sampleRate: Int,
    override val channels: Int,
    override val durationMs: Long,
) : DjPcmProbe,
    AutoCloseable {
    private val bufferInfo = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false
    private var unsupportedEncoding = false

    override var lastDecodedPtsMs: Long? = null
        private set

    /** Why the stream stopped delivering, if it did. */
    val streamFailure: Throwable? get() = dataSource?.failure

    override fun seekTo(positionMs: Long) {
        // SABR sends media around the playback position it is told. Left at 0, it never reached the end of a track:
        // the read waited out its timeout and the outgoing tempo was never measured.
        source?.updatePlaybackPosition(positionMs.coerceAtLeast(0L))
        extractor.seekTo(positionMs.coerceAtLeast(0L) * 1_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        // In synchronous mode the codec resumes from the Flushed sub-state on the next dequeue; calling
        // start() again here would be illegal.
        codec.flush()
        inputDone = false
        outputDone = false
        lastDecodedPtsMs = null
    }

    override fun readPcmFrame(): ByteArray? {
        if (outputDone || unsupportedEncoding) return null
        var emptyWaits = 0
        while (true) {
            // Hand over every free input buffer before waiting for output. Feeding one 20 ms packet at a time and
            // waiting for it to come back made the decoder's round trip, not its speed, set how long a window took.
            while (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(0L)
                if (inIndex < 0) break
                val inBuf = codec.getInputBuffer(inIndex)
                val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                if (sampleSize < 0) {
                    codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    codec.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
            when {
                outIndex >= 0 -> {
                    val endOfStream = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (bufferInfo.size > 0 && !unsupportedEncoding) {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null) {
                            val frame = ByteArray(bufferInfo.size)
                            outBuf.position(bufferInfo.offset)
                            outBuf.get(frame, 0, bufferInfo.size)
                            codec.releaseOutputBuffer(outIndex, false)
                            if (bufferInfo.presentationTimeUs > 0) {
                                lastDecodedPtsMs =
                                    (bufferInfo.presentationTimeUs / 1_000L).also { source?.updatePlaybackPosition(it) }
                            }
                            if (endOfStream) outputDone = true
                            return frame
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (endOfStream) {
                        outputDone = true
                        return null
                    }
                }

                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    if (format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        format.getInteger(MediaFormat.KEY_PCM_ENCODING) != ENCODING_PCM_16BIT
                    ) {
                        unsupportedEncoding = true
                        return null
                    }
                }

                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    // Packets already queued still come out after the last one went in.
                    if (inputDone && ++emptyWaits >= MAX_EMPTY_WAITS) return null
                }
            }
        }
    }

    override fun close() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { extractor.release() }
        runCatching { dataSource?.close() }
        runCatching { source?.close() }
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
        private const val MAX_EMPTY_WAITS = 50

        // One probe runs at a time, so a stalled stream must not hold up the others as long as playback would wait.
        private const val READ_TIMEOUT_MS = 20_000L

        // A window is about a megabyte of a song. Playback's larger chunks would hold most of the song in memory for it.
        private const val CHUNK_BYTES = 1024 * 1024

        // android.media.AudioFormat.ENCODING_PCM_16BIT, avoided as an import to keep the probe self-contained.
        private const val ENCODING_PCM_16BIT = 2

        fun open(
            context: Context,
            resource: PlaybackResource,
            httpClient: HttpClient,
            onFailure: (Throwable) -> Unit = {},
        ): MediaCodecPcmProbe? {
            val source =
                try {
                    openProbeSource(context, resource, httpClient)
                } catch (error: Exception) {
                    onFailure(error)
                    return null
                }
            val dataSource = source?.let(::SeekableSourceMediaDataSource)
            return open(source, dataSource, resource.durationSeconds?.times(1_000L) ?: 0L, onFailure) { extractor ->
                if (dataSource != null) {
                    extractor.setDataSource(dataSource)
                } else {
                    // No reusable seekable source (plain direct file): let the extractor open the URL itself.
                    extractor.setDataSource(context, resource.url.ifBlank { throw IOException("no url") }.toUri(), resource.headers)
                }
            }
        }

        fun open(file: File): MediaCodecPcmProbe? = open(null, null, 0L, {}) { it.setDataSource(file.path) }

        private fun open(
            source: SeekableMediaSource?,
            dataSource: SeekableSourceMediaDataSource?,
            fallbackDurationMs: Long,
            onFailure: (Throwable) -> Unit,
            setSource: (MediaExtractor) -> Unit,
        ): MediaCodecPcmProbe? {
            val extractor = MediaExtractor()
            try {
                setSource(extractor)
                val trackIndex =
                    (0 until extractor.trackCount).firstOrNull {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    } ?: return failOpen(extractor, dataSource, source)
                extractor.selectTrack(trackIndex)
                val format = extractor.getTrackFormat(trackIndex)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: return failOpen(extractor, dataSource, source)
                val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val durationMs =
                    if (format.containsKey(MediaFormat.KEY_DURATION)) {
                        format.getLong(MediaFormat.KEY_DURATION) / 1_000L
                    } else {
                        fallbackDurationMs
                    }
                val codec = MediaCodec.createDecoderByType(mime)
                codec.configure(format, null, null, 0)
                codec.start()
                return MediaCodecPcmProbe(extractor, codec, source, dataSource, sampleRate, channels, durationMs)
            } catch (error: Throwable) {
                onFailure(dataSource?.failure ?: error)
                return failOpen(extractor, dataSource, source)
            }
        }

        private fun failOpen(
            extractor: MediaExtractor,
            dataSource: MediaDataSource?,
            source: SeekableMediaSource?,
        ): MediaCodecPcmProbe? {
            runCatching { extractor.release() }
            runCatching { dataSource?.close() }
            runCatching { source?.close() }
            return null
        }

        @OptIn(ExperimentalSabrApi::class)
        private fun openProbeSource(
            context: Context,
            resource: PlaybackResource,
            httpClient: HttpClient,
        ): SeekableMediaSource? {
            // A track that is already on disk needs no second download.
            DirectPlaybackCache.openComplete(resource)?.let { return it }
            return when {
                resource.url.startsWith("${LegacyAudioFile.SCHEME}:") -> {
                    resource.url
                        .toUri()
                        .path
                        ?.let { LegacyAudioFile.fromPath(context, it) }
                        ?.let(::LegacyAudioSource)
                }

                resource.isSabr -> {
                    val bootstrap = resource.sabrBootstrap ?: return null
                    SabrInputStream(
                        mediaSize = bootstrap.contentLengthBytes ?: resource.contentLengthBytes,
                        expectedDurationMs = bootstrap.durationMs,
                        streamFactory = { initial, position ->
                            sabrAudioPlaybackChunks(
                                httpClient = httpClient,
                                bootstrap = bootstrap,
                                tokenSupplier = resource.sabrTokenSupplier,
                                onAttestationPending = resource.onSabrAttestationPending,
                                playbackPositionMs = position,
                                initialPlayerTimeMs = initial,
                            )
                        },
                        readTimeoutMs = READ_TIMEOUT_MS,
                        tempDirectory = context.cacheDir,
                    )
                }

                resource.contentLengthBytes?.let { it > 0L } == true && resource.url.startsWith("https://") -> {
                    HttpRangeInputStream(
                        url = resource.url,
                        requestHeaders = resource.headers,
                        mediaSize = resource.contentLengthBytes!!,
                        chunkSize = CHUNK_BYTES,
                    )
                }

                else -> {
                    null
                }
            }
        }
    }
}

/** Adapts a [SeekableMediaSource] to the random-access [MediaDataSource] that [MediaExtractor] consumes. */
private class SeekableSourceMediaDataSource(
    private val source: SeekableMediaSource,
) : MediaDataSource() {
    private var nextPosition = 0L

    @Volatile var failure: Throwable? = null
        private set

    override fun readAt(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        size: Int,
    ): Int {
        if (size == 0) return 0
        try {
            // A seek tells a SABR stream to continue from the playback position instead of from where it was. The
            // extractor also hops between block headers, which is no reason to start another request.
            if (abs(position - nextPosition) > SEEK_DISTANCE_BYTES && source is SabrInputStream) source.seekToMediaPosition(position)
            val read = source.readAtMediaPosition(position, buffer, offset, size)
            if (read <= 0) return -1
            nextPosition = position + read
            return read
        } catch (error: IOException) {
            failure = error
            throw error
        }
    }

    override fun getSize(): Long = source.mediaSize ?: -1L

    override fun close() {
        runCatching { source.close() }
    }

    private companion object {
        const val SEEK_DISTANCE_BYTES = 256L * 1024L
    }
}
