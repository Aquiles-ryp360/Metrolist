/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import com.metrolist.shared.api.lyrics.LyricsTranslationFailure
import com.metrolist.shared.api.lyrics.lyricsTranslationFailure
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isPodcast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/** The state of the set that goes into a request, besides the songs. */
class DjSetStage(
    val playedTitles: List<String>,
    val recentModes: List<DjMixMode>,
    val maxBlendSeconds: Int,
    val announcer: DjAnnouncerBrief?,
    val bold: Boolean,
)

/**
 * Asks the AI about the set as seldom as possible, because free tiers allow few requests a day. One request plans every song
 * in sight that has no answer yet, and the acapellas too when those are being looked for. Answers belong to a song and not to
 * a place in the queue, so they survive a reordering or another playlist. Nothing that failed is asked again before another
 * song plays. Call from the thread of [scope], in which requests run to the end even if whoever asked stops waiting.
 */
class DjSetDirector(
    private val scope: CoroutineScope,
    private val oracle: () -> DjAiSetOracle,
    private val credentials: () -> DjAiCredentials?,
    /** The current song and those after it, in order. */
    private val queue: () -> List<SongItem>,
    private val hands: (SongItem) -> DjTrackHands,
    private val lyricsExcerpt: suspend (SongItem) -> String?,
    private val stage: suspend () -> DjSetStage,
) {
    private class Kept(
        val cue: DjSongCue,
        /** How often the song had played when this was last settled. */
        val forPlay: Int,
        val hasAnnouncer: Boolean,
    )

    private val kept = HashMap<String, Kept>()
    private val plays = HashMap<String, Int>()
    private val turn = Mutex()
    private var failedDuringId: String? = null
    private var groupSize = GROUP_SIZE

    /** Counts that the song plays, so that its answer is only questioned when it comes up again. */
    fun songStarted(songId: String) {
        plays[songId] = (plays[songId] ?: 0) + 1
    }

    /**
     * The cue of an upcoming [song], null when the AI has none to give. [playedAs] is the recording that plays in its place,
     * which may replace it in the queue.
     */
    suspend fun cueFor(
        song: SongItem,
        playedAs: String = song.id,
    ): DjSongCue? =
        inTurn {
            val stage = stage()
            if (find(song.id, stage) == null) ask(stage, null)
            kept[song.id]?.also { kept[playedAs] = it }?.cue
        }

    /** The cue of the song that plays now. */
    suspend fun cueOfCurrent(): DjSongCue? =
        inTurn {
            val id = queue().firstOrNull()?.id ?: return@inTurn null
            if (kept[id] == null) ask(stage(), null)
            kept[id]?.cue
        }

    /** Null when the AI did not answer. [songs] are those of the tracks in [question], in the same order. */
    suspend fun chooseAcapellas(
        songs: List<SongItem>,
        question: DjAcapellaQuestion,
    ): List<DjAcapellaIdea>? = inTurn { ask(stage(), question, songs)?.acapellas }

    private suspend fun <T> inTurn(block: suspend () -> T): T = scope.async { turn.withLock { block() } }.await()

    // When a song comes up again after it has played, a coin decides between its earlier answer and a fresh one.
    private fun find(
        songId: String,
        stage: DjSetStage,
    ): DjSongCue? {
        val answer = kept[songId] ?: return null
        if (stage.announcer != null && !answer.hasAnnouncer) return null
        val played = plays[songId] ?: 0
        if (answer.forPlay == played) return answer.cue
        val keep = Random.nextBoolean()
        DjDiagnostics.log { "set coin for replayed $songId: ${if (keep) "heads, keep the earlier answer" else "tails, ask anew"}" }
        if (!keep) {
            kept.remove(songId)
            return null
        }
        kept[songId] = Kept(answer.cue, played, answer.hasAnnouncer)
        return answer.cue
    }

    private suspend fun ask(
        stage: DjSetStage,
        acapella: DjAcapellaQuestion?,
        acapellaSongs: List<SongItem> = emptyList(),
    ): DjSetAnswer? {
        val credentials = credentials() ?: return null
        val inSight = queue().filter { !it.isPodcast && !it.isLive }.distinctBy { it.id }.take(groupSize + 1)
        val current = queue().firstOrNull()?.id ?: return null
        if (failedDuringId == current) {
            DjDiagnostics.log { "set plan not asked: no answer during this song already" }
            return null
        }
        val songs = (acapellaSongs + inSight).distinctBy { it.id }
        val wanted = songs.indices.filter { i -> if (songs[i].id == current) kept[current] == null else find(songs[i].id, stage) == null }
        if (wanted.isEmpty() && acapella == null) return null
        val excerpts = HashMap<String, String>()
        if (stage.announcer != null) {
            withTimeoutOrNull(EXCERPTS_TIMEOUT_MS) {
                for (i in wanted) {
                    // The lyrics that an acapella is chosen by are theme enough.
                    if (acapella
                            ?.tracks
                            ?.getOrNull(i)
                            ?.lines
                            .isNullOrEmpty()
                    ) {
                        lyricsExcerpt(songs[i])?.let { excerpts[songs[i].id] = it }
                    }
                }
            }
        }
        val places = queue().map { it.id }
        val brief =
            DjSetBrief(
                songs = songs.map { DjCueSong(it.id, hands(it), excerpts[it.id]) },
                order = songs.indices.sortedBy { places.indexOf(songs[it].id).let { place -> if (place < 0) Int.MAX_VALUE else place } },
                wanted = wanted.toSet(),
                playedTitles = stage.playedTitles,
                recentModes = stage.recentModes,
                maxBlendSeconds = stage.maxBlendSeconds,
                announcer = stage.announcer?.withLinesOf(songs),
                acapella = acapella,
                bold = stage.bold,
            )
        val result = withContext(Dispatchers.IO) { oracle().planSet(brief, credentials) }
        val answer = result.getOrNull()
        if (answer == null) {
            failedDuringId = current
            // An answer that did not fit has used up a request for nothing, so the next one asks for less.
            if (result.exceptionOrNull()?.lyricsTranslationFailure() == LyricsTranslationFailure.INCOMPLETE_RESPONSE) {
                groupSize = (groupSize / 2).coerceAtLeast(MIN_GROUP_SIZE)
            }
            return null
        }
        // Songs that it left out wait for the next one too.
        if (answer.cues.size < wanted.size) failedDuringId = current
        for ((id, cue) in answer.cues) kept[id] = Kept(cue, plays[id] ?: 0, stage.announcer != null)
        DjDiagnostics.log {
            "set plan: ${answer.cues.size} of ${wanted.size} songs answered, " +
                "${answer.cues.values.count { it.speaks }} to speak on, modes ${answer.cues.values.map { it.mode }}, " +
                "acapellas ${answer.acapellas?.size ?: "not asked"}"
        }
        return answer
    }

    private fun DjAnnouncerBrief.withLinesOf(songs: List<SongItem>): DjAnnouncerBrief {
        val waiting = songs.mapNotNull { kept[it.id]?.cue?.line?.text }
        return DjAnnouncerBrief(language, moment, voices, (recentLines + waiting).distinct().takeLast(MAX_KNOWN_LINES), lastVoiceId)
    }

    private companion object {
        const val GROUP_SIZE = 16
        const val MIN_GROUP_SIZE = 3
        const val MAX_KNOWN_LINES = 10
        const val EXCERPTS_TIMEOUT_MS = 20_000L
    }
}
