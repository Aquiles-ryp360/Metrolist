package com.metrolist.android.playback

import android.content.Context
import android.os.SystemClock
import com.metrolist.shared.api.stems.DjStemClient
import com.metrolist.shared.api.stems.DjStemJobState
import com.metrolist.shared.api.stems.DjStemKind
import com.metrolist.shared.api.stems.DjStemServerStatus
import com.metrolist.shared.playback.DjDiagnostics
import com.metrolist.shared.playback.DjStem
import com.metrolist.shared.playback.resampled
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The voice and the music of one stretch of a song, kept as files. [sampleRate] is that of the song, which the stems return to. */
internal class DjSeparatedClip(
    private val directory: File,
    private val startMs: Double,
    private val sampleRate: Int,
) {
    /** What [DjStemSeparator.kept] finds it by. */
    val name: String get() = directory.name

    /** Null when the file cannot be decoded. */
    suspend fun load(kind: DjStemKind): DjStem? =
        withContext(Dispatchers.IO) {
            val probe = MediaCodecPcmProbe.open(File(directory, kind.fileName)) ?: return@withContext null
            try {
                val pcm = readAll(probe) ?: return@withContext null
                DjStem(startMs, probe.sampleRate, probe.channels, pcm).resampled(sampleRate)
            } catch (error: IllegalStateException) {
                // What a broken or reclaimed MediaCodec throws.
                DjDiagnostics.log { "stems: $name could not be decoded, ${DjDiagnostics.describeError(error)}" }
                null
            } finally {
                probe.close()
            }
        }

    private fun readAll(probe: MediaCodecPcmProbe): ShortArray? {
        val samples = ShortArray((probe.durationMs * probe.sampleRate / 1_000L + probe.sampleRate).toInt() * probe.channels)
        var size = 0
        while (true) {
            val frame = probe.readPcmFrame() ?: break
            val count = minOf(frame.size / 2, samples.size - size)
            ByteBuffer
                .wrap(frame)
                .order(ByteOrder.nativeOrder())
                .asShortBuffer()
                .get(samples, size, count)
            size += count
        }
        return samples.copyOf(size).takeIf { size > 0 }
    }
}

/** A stretch of a song to separate. [open] decodes the song; only one is open at a time. */
internal class DjClipRequest(
    val songId: String,
    val startMs: Long,
    val windowMs: Long,
    val kinds: Set<DjStemKind>,
    val open: () -> MediaCodecPcmProbe?,
) {
    val name: String get() = "$songId@$startMs+$windowMs".replace(Regex("[^A-Za-z0-9@+_-]"), "_")
}

/**
 * Gets songs separated by the user's server ahead of a mix, and keeps the results. It waits out short network failures, and
 * after a longer one, or when the app was closed, it asks for the job it had started instead of sending the audio again. A
 * clip that the server or the decoder cannot handle is not sent again in this session.
 */
internal class DjStemSeparator(
    context: Context,
    private val client: DjStemClient,
    private val probeMutex: Mutex,
) {
    private val root = File(context.cacheDir, "dj-stems")
    private val failed = HashSet<String>()

    /** Whether asking for a separation has a chance now. Jobs for the [plannedSongs] are never too old to be asked for. */
    suspend fun isAvailable(plannedSongs: Set<String>): Boolean {
        val settings = Settings.shared
        if (!settings.djStemsEnabled || settings.djStemsServerUrl.isBlank()) return false
        val status = client.check()
        if (status !is DjStemServerStatus.Ready) {
            DjDiagnostics.log { "stems: server not usable, $status" }
            return false
        }
        DjDiagnostics.log { "stems: server ready, model=${status.model} device=${status.device}" }
        withContext(Dispatchers.IO) {
            keepOnlyFrom(status.model)
            deleteForgottenJobs(plannedSongs)
        }
        return true
    }

    /** A clip separated earlier, null when any of its [kinds] is gone. */
    suspend fun kept(
        name: String,
        kinds: Set<DjStemKind>,
    ): DjSeparatedClip? = withContext(Dispatchers.IO) { cached(File(root, name), kinds) }

    /**
     * Separates every clip, or none: null when one can never be had or [keepWaiting] says that nobody wants it any more. Throws
     * an [IOException] when the server could not be reached for a while; what was finished by then is kept for the next try.
     */
    suspend fun separate(
        requests: List<DjClipRequest>,
        keepWaiting: suspend () -> Boolean,
    ): List<DjSeparatedClip>? =
        withContext(Dispatchers.IO) {
            val jobs = HashMap<DjClipRequest, String>()
            var isPostponed = false
            var serverFreeAt = 0L
            var current: DjClipRequest? = null
            val startedAt = SystemClock.elapsedRealtime()
            try {
                val missing = requests.filter { cached(it) == null }
                DjDiagnostics.log { "stems: ${requests.size - missing.size} clips kept from before, ${missing.size} to separate" }
                if (missing.any { it.name in failed }) {
                    DjDiagnostics.log { "stems: given up, one of these clips already failed" }
                    return@withContext null
                }
                for (request in missing) {
                    current = request
                    val started = startedJob(request)
                    if (started != null) {
                        DjDiagnostics.log { "stems: ${request.name} was asked for before" }
                        jobs[request] = started
                        continue
                    }
                    val cutAt = SystemClock.elapsedRealtime()
                    val clip = probeMutex.withLock { cut(request) } ?: throw UnusableClip("the song could not be decoded")
                    ensureActive()
                    val sentAt = SystemClock.elapsedRealtime()
                    val id = patiently(UPLOAD_TRIES) { client.separate(clip.wav) }
                    jobs[request] = id
                    if (serverFreeAt == 0L) serverFreeAt = SystemClock.elapsedRealtime()
                    File(directory(request).apply { mkdirs() }, CLIP_FILE).writeText("${clip.startMs} ${clip.sampleRate}")
                    File(directory(request), JOB_FILE).writeText(id)
                    DjDiagnostics.log {
                        "stems: ${request.name} asked for, decoded in ${sentAt - cutAt}ms, ${clip.wav.size / 1024} KB sent in " +
                            "${SystemClock.elapsedRealtime() - sentAt}ms"
                    }
                }
                for (request in missing) {
                    current = request
                    val id = jobs.getValue(request)
                    while (true) {
                        val state = patiently(POLL_TRIES) { client.state(id) }
                        if (state == DjStemJobState.DONE) break
                        if (state == DjStemJobState.FAILED) throw UnusableClip("the server reported an error")
                        if (state == DjStemJobState.UNKNOWN) {
                            File(directory(request), JOB_FILE).delete()
                            throw IOException("the server lost the job")
                        }
                        if (!keepWaiting()) {
                            DjDiagnostics.log { "stems: no longer wanted after ${SystemClock.elapsedRealtime() - startedAt}ms" }
                            return@withContext null
                        }
                        delay(if (SystemClock.elapsedRealtime() - startedAt < QUICK_POLLS_MS) POLL_MS else SLOW_POLL_MS)
                    }
                    val doneAt = SystemClock.elapsedRealtime()
                    // Unknown for a job from an earlier try.
                    val pace = if (serverFreeAt == 0L) "?" else "${(doneAt - serverFreeAt) * 10 / request.windowMs / 10.0}"
                    serverFreeAt = doneAt
                    for (kind in request.kinds) {
                        val file = File(directory(request), kind.fileName)
                        if (file.isFile) continue
                        val partial = File(directory(request), "${kind.fileName}.part")
                        partial.writeBytes(patiently(UPLOAD_TRIES) { client.download(id, kind) })
                        if (!partial.renameTo(file)) throw IOException("the stem could not be saved")
                    }
                    DjDiagnostics.log {
                        "stems: ${request.name} ready ${doneAt - startedAt}ms after the first request, " +
                            "$pace times its length, downloaded in ${SystemClock.elapsedRealtime() - doneAt}ms"
                    }
                }
                trim(keep = requests)
                requests.map { cached(it) ?: throw UnusableClip("a stem is missing") }
            } catch (error: CancellationException) {
                DjDiagnostics.log { "stems: cancelled after ${SystemClock.elapsedRealtime() - startedAt}ms" }
                throw error
            } catch (error: IOException) {
                DjDiagnostics.log { "stems: ${current?.name} not done, ${client.describe(error)}" }
                isPostponed = true
                throw error
            } catch (error: Exception) {
                DjDiagnostics.log { "stems: ${current?.name} failed, ${client.describe(error)}" }
                current?.let { failed += it.name }
                null
            } finally {
                // The server need not go on with work nobody will hear, nor keep the audio. What is only postponed is asked for
                // again.
                val over = if (isPostponed) jobs.filterKeys { cached(it) != null } else jobs
                if (over.isNotEmpty()) {
                    withContext(NonCancellable) {
                        over.keys.forEach { File(directory(it), JOB_FILE).delete() }
                        withTimeoutOrNull(CLEANUP_TIMEOUT_MS) { over.values.forEach { runCatching { client.delete(it) } } }
                    }
                }
            }
        }

    private class UnusableClip(
        message: String,
    ) : Exception(message)

    // A job takes minutes, in which a phone changes network or loses it for a moment.
    private suspend fun <T> patiently(
        tries: Int,
        request: suspend () -> T,
    ): T {
        repeat(tries - 1) {
            try {
                return request()
            } catch (error: IOException) {
                DjDiagnostics.log { "stems: trying again, ${client.describe(error)}" }
                delay(SLOW_POLL_MS)
            }
        }
        return request()
    }

    private class Clip(
        val startMs: Double,
        val sampleRate: Int,
        val wav: ByteArray,
    )

    private fun cut(request: DjClipRequest): Clip? {
        val probe = request.open() ?: return null
        try {
            probe.seekTo(request.startMs)
            val bytesPerSecond = probe.sampleRate * probe.channels * 2
            val wav = ByteArray(WAV_HEADER_BYTES + (request.windowMs * probe.sampleRate / 1_000L).toInt() * probe.channels * 2)
            var size = WAV_HEADER_BYTES
            var startMs: Long? = null
            while (size < wav.size) {
                val pcm = probe.readPcmFrame() ?: break
                if (startMs == null) startMs = probe.lastDecodedPtsMs ?: request.startMs
                val count = minOf(pcm.size, wav.size - size)
                pcm.copyInto(wav, size, 0, count)
                size += count
            }
            if (startMs == null || size - WAV_HEADER_BYTES < bytesPerSecond * MIN_CLIP_SECONDS) return null
            ByteBuffer
                .wrap(wav)
                .order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".encodeToByteArray())
                .putInt(size - 8)
                .put("WAVEfmt ".encodeToByteArray())
                .putInt(16)
                .putShort(1)
                .putShort(probe.channels.toShort())
                .putInt(probe.sampleRate)
                .putInt(bytesPerSecond)
                .putShort((probe.channels * 2).toShort())
                .putShort(16)
                .put("data".encodeToByteArray())
                .putInt(size - WAV_HEADER_BYTES)
            return Clip(startMs.toDouble(), probe.sampleRate, if (size == wav.size) wav else wav.copyOf(size))
        } finally {
            probe.close()
        }
    }

    private fun directory(request: DjClipRequest) = File(root, request.name)

    private fun startedJob(request: DjClipRequest): String? {
        val directory = directory(request)
        if (!File(directory, CLIP_FILE).isFile) return null
        return runCatching { File(directory, JOB_FILE).readText() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    // Jobs of mixes that were dropped while the server could not be told.
    private suspend fun deleteForgottenJobs(plannedSongs: Set<String>) {
        val before = System.currentTimeMillis() - JOB_KEPT_MS
        for (directory in root.listFiles { file -> file.isDirectory }.orEmpty()) {
            val job = File(directory, JOB_FILE)
            if (!job.isFile || job.lastModified() > before || directory.name.substringBefore('@') in plannedSongs) continue
            val id = runCatching { job.readText() }.getOrNull()
            if (!id.isNullOrBlank()) runCatching { client.delete(id) }.onFailure { if (it is CancellationException) throw it }
            job.delete()
        }
    }

    private fun cached(request: DjClipRequest): DjSeparatedClip? = cached(directory(request), request.kinds)

    private fun cached(
        directory: File,
        kinds: Set<DjStemKind>,
    ): DjSeparatedClip? {
        if (kinds.any { !File(directory, it.fileName).isFile }) return null
        val (startMs, sampleRate) =
            runCatching { File(directory, CLIP_FILE).readText().split(" ") }.getOrNull()?.takeIf { it.size == 2 } ?: return null
        directory.setLastModified(System.currentTimeMillis())
        return DjSeparatedClip(directory, startMs.toDoubleOrNull() ?: return null, sampleRate.toIntOrNull() ?: return null)
    }

    private fun keepOnlyFrom(model: String) {
        val marker = File(root, MODEL_FILE)
        if (runCatching { marker.readText() }.getOrNull() == model) return
        root.deleteRecursively()
        root.mkdirs()
        runCatching { marker.writeText(model) }
    }

    private fun trim(keep: List<DjClipRequest>) {
        val names = keep.map { it.name }.toSet()
        val clips = root.listFiles { file -> file.isDirectory }.orEmpty().sortedByDescending { it.lastModified() }
        var total = 0L
        for (clip in clips) {
            total += clip.listFiles().orEmpty().sumOf { it.length() }
            if (total > MAX_KEPT_BYTES && clip.name !in names) clip.deleteRecursively()
        }
    }

    private companion object {
        const val CLIP_FILE = "clip.txt"
        const val JOB_FILE = "job.txt"
        const val MODEL_FILE = "model.txt"
        const val WAV_HEADER_BYTES = 44
        const val MIN_CLIP_SECONDS = 8
        const val POLL_MS = 1_000L
        const val SLOW_POLL_MS = 5_000L
        const val QUICK_POLLS_MS = 30_000L
        const val UPLOAD_TRIES = 3
        const val POLL_TRIES = 12
        const val CLEANUP_TIMEOUT_MS = 5_000L
        const val JOB_KEPT_MS = 2 * 60 * 60 * 1_000L
        const val MAX_KEPT_BYTES = 200L * 1024 * 1024
    }
}

private val DjStemKind.fileName: String get() = "${name.lowercase()}.flac"
