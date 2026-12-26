package com.metrolist.android.playback

import android.content.Context
import com.metrolist.shared.playback.DjDiagnostics
import com.metrolist.shared.playback.DjTrackAnalysis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** What is written down of the planned acapellas, so that closing the app does not lose minutes of work on the server. */
@Serializable
internal class SavedAcapellas(
    val savedAtMs: Long,
    /** The song that was playing, and how many had started since the last mix with it. */
    val songId: String?,
    val songsSinceMix: Int,
    val plans: List<Plan>,
) {
    @Serializable
    class Plan(
        val voiceId: String,
        val baseId: String,
        val phrase: Line,
        val dropMs: Long?,
        val baseLines: List<Line>,
        val reason: String,
        val tries: Int,
        val mix: Mix?,
        val voiceAlone: Boolean = false,
    )

    /** When a line is sung. Its words are not needed any more. */
    @Serializable
    class Line(
        val startMs: Long,
        val endMs: Long,
    )

    /** A finished mix. The clips are kept by [DjStemSeparator] under these names. */
    @Serializable
    class Mix(
        val outgoingId: String,
        val incomingId: String,
        val outgoing: DjTrackAnalysis,
        val incoming: DjTrackAnalysis,
        val voiceClip: String,
        val incomingClip: String?,
        val incomingFromMs: Double,
        val incomingUntilMs: Double,
        val dropMs: Double,
    )
}

/** Keeps the planned acapellas in one small file of the app cache, for a few days at most. */
internal class DjAcapellaStore(
    context: Context,
) {
    private val file = File(context.cacheDir, "dj-acapellas.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val writing = Dispatchers.IO.limitedParallelism(1)

    /** Null when nothing is kept, or nothing recent. */
    suspend fun load(): SavedAcapellas? =
        withContext(writing) {
            if (!file.isFile) return@withContext null
            val saved = runCatching { json.decodeFromString<SavedAcapellas>(file.readText()) }.getOrNull()
            val age = saved?.let { System.currentTimeMillis() - it.savedAtMs }
            if (age == null || age !in 0L..MAX_AGE_MS) {
                DjDiagnostics.log { "acapella plan: the saved one is ${if (age == null) "unreadable" else "too old"}" }
                file.delete()
                return@withContext null
            }
            saved
        }

    /** Null forgets what was kept. */
    suspend fun save(plans: SavedAcapellas?) {
        withContext(writing) {
            if (plans == null) {
                file.delete()
                return@withContext
            }
            val partial = File(file.path + ".part")
            val isWritten = runCatching { partial.writeText(json.encodeToString(plans)) }.isSuccess && partial.renameTo(file)
            if (!isWritten) partial.delete()
        }
    }

    private companion object {
        // A mix is only used while both of its songs are still to come, so an old one does no harm.
        const val MAX_AGE_MS = 3 * 24 * 60 * 60 * 1_000L
    }
}
