package com.metrolist.android.playback

import com.metrolist.shared.api.lyrics.LyricsUtils
import com.metrolist.shared.api.stems.DjStemKind
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.playback.DjAcapellaFit
import com.metrolist.shared.playback.DjAiCredentials
import com.metrolist.shared.playback.DjAiSetOracle
import com.metrolist.shared.playback.DjDiagnostics
import com.metrolist.shared.playback.DjLyricLine
import com.metrolist.shared.playback.DjSungTrack
import com.metrolist.shared.playback.DjTrackAnalysis
import com.metrolist.shared.playback.DjVoiceActivity
import com.metrolist.shared.playback.canSingOver
import com.metrolist.shared.playback.djMixOptions
import com.metrolist.shared.playback.placeAcapella
import com.metrolist.shared.repository.LyricsRepository
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Plans acapella mixes several songs ahead, because separating a voice can take a home computer minutes. It measures the
 * upcoming songs, lets the AI read the lyrics of those that could sing over each other and pick the phrases, and has only
 * those stretches separated. Everything here is optional: whatever fails or comes late leaves the usual transition.
 */
internal class DjAcapellaPlanner(
    private val scope: CoroutineScope,
    private val separator: DjStemSeparator,
    private val oracle: () -> DjAiSetOracle,
    private val lyrics: () -> LyricsRepository?,
    private val credentials: () -> DjAiCredentials?,
    /** The current song and those after it, in order. */
    private val queue: () -> List<SongItem>,
    /** How far the current song is. */
    private val positionMs: () -> Long,
    private val fetch: suspend (SongItem) -> PlaybackResource?,
    private val analyze: suspend (PlaybackResource, Long, Long) -> DjTrackAnalysis?,
    private val open: (PlaybackResource) -> MediaCodecPcmProbe?,
) {
    /** What an acapella needs, measured and separated. [shift] is in semitones. */
    class Prepared(
        val outgoingId: String,
        val incomingId: String,
        val outgoing: DjTrackAnalysis,
        val incoming: DjTrackAnalysis,
        val shift: Int,
        val voice: DjSeparatedClip,
        /** Null when the lyrics say that nobody sings before the drop, so the song can play as it is. */
        val incomingClip: DjSeparatedClip?,
        /** Where the incoming song sings by its lyrics, only around the place chosen for the mix. */
        val incomingLines: DjVoiceActivity,
        val dropMs: Double,
    )

    class Plan(
        val voice: SongItem,
        val base: SongItem,
        val phrase: DjLyricLine,
        val dropMs: Long?,
        val baseLines: List<DjLyricLine>,
        val reason: String,
    ) {
        var isSettled = false
            private set
        var prepared: Prepared? = null
            private set
        val failed: Boolean get() = isSettled && prepared == null

        /** Null when it could not be prepared. */
        fun settle(result: Prepared?) {
            prepared = result
            isSettled = true
        }
    }

    private val plans = ArrayList<Plan>()
    private var job: Job? = null
    private var consideredIds = emptySet<String>()
    private var plannedQueueId: Long? = null

    fun planFor(voiceId: String?): Plan? = plans.firstOrNull { it.voice.id == voiceId && !it.failed }

    /** Whether the song waits for its turn in a plan and should not be moved for other reasons. */
    fun isPlanned(songId: String): Boolean = plans.any { !it.failed && (it.voice.id == songId || it.base.id == songId) }

    /**
     * Call when a song starts. The plans last as long as [queueId], the playlist or queue being played: another one drops
     * them, which also cancels their jobs on the server. [test] prepares every pair of neighbours without asking the AI.
     */
    fun songStarted(
        queueId: Long,
        test: Boolean,
    ) {
        if (queueId != plannedQueueId) {
            if (plans.isNotEmpty() || job?.isActive == true) DjDiagnostics.log { "acapella plan: another queue, starting over" }
            clear()
            plannedQueueId = queueId
        }
        val songs = queue()
        val ids = songs.map { it.id }.toSet()
        plans.removeAll { it.failed || it.voice.id !in ids || it.base.id !in ids || it.base.id == songs.firstOrNull()?.id }
        if (job?.isActive == true) return
        job =
            scope.launch {
                // The next transition is measured first, with the same decoder. It also leaves time to change one's mind.
                delay(START_DELAY_MS)
                if (!separator.isAvailable()) return@launch
                if (test) planNeighbours() else planByLyrics()
                for (plan in plans.toList()) if (!plan.isSettled) plan.settle(prepare(plan, test))
            }
    }

    fun clear() {
        job?.cancel()
        job = null
        plans.forEach { if (!it.isSettled) it.settle(null) }
        plans.clear()
        consideredIds = emptySet()
    }

    private suspend fun planNeighbours() {
        val songs = queue().drop(1).take(TEST_SONGS)
        for ((voice, base) in songs.zipWithNext()) {
            val lengthMs = voice.duration?.times(1_000L) ?: continue
            if (isPlanned(voice.id) && planFor(voice.id)?.base?.id == base.id) continue
            val lines = timedLines(voice)
            val endMs = lines.lastOrNull { it.endMs < lengthMs - TEST_END_MS }?.endMs ?: (lengthMs - 2 * TEST_END_MS)
            val phrase = DjLyricLine((endMs - TEST_PHRASE_MS).coerceAtLeast(0L), endMs, "")
            val baseLines = timedLines(base)
            plans += Plan(voice, base, phrase, baseLines.firstOrNull()?.startMs, baseLines, "testing")
        }
    }

    /**
     * How long until [atMs] of a song in the queue is heard, or null if it is not there. Mixes leave songs before their end, so
     * some of the time is not counted on.
     */
    private fun timeLeftMs(
        songId: String,
        atMs: Long,
    ): Long? {
        val songs = queue()
        val index = songs.indexOfFirst { it.id == songId }
        if (index < 0) return null
        val before = songs.take(index).sumOf { (it.duration ?: 0L) * 1_000L }
        return ((before + atMs - positionMs()) * COUNTED_ON).toLong() - LEAD_MS
    }

    private suspend fun planByLyrics() {
        // The next group is planned while the last mix of this one is still ahead, so there is time to separate it.
        if (plans.count { !it.failed } > 1) return
        val songs =
            queue()
                .drop(1)
                .filter { !it.isPodcast && !it.isLive && (it.duration ?: 0L) in SONG_SECONDS && !isPlanned(it.id) }
                .distinctBy { it.id }
                .take(MAX_SONGS)
        val ids = songs.map { it.id }.toSet()
        if (ids.size < 2 || (ids - consideredIds).size < minOf(MIN_NEW_SONGS, ids.size)) return
        val credentials = credentials() ?: return
        val analyses =
            songs.map { song ->
                val resource = withContext(Dispatchers.IO) { fetch(song) }
                resource?.let { analyze(it, 0L, ANALYSIS_MS) }.also { delay(BETWEEN_SONGS_MS) }
            }
        val fits =
            songs.indices.flatMap { voice ->
                songs.indices.mapNotNull { base ->
                    val over = analyses[voice] ?: return@mapNotNull null
                    val under = analyses[base] ?: return@mapNotNull null
                    DjAcapellaFit(voice, base).takeIf { voice != base && canSingOver(over, under) }
                }
            }
        val involved = fits.flatMap { listOf(it.voice, it.base) }.toSet()
        val tracks =
            songs.mapIndexed { i, song ->
                DjSungTrack(
                    title = song.title,
                    artist = song.artists.firstOrNull()?.name,
                    bpm = analyses[i]?.tempo?.bpm ?: 0f,
                    lines = if (i in involved) timedLines(song) else emptyList(),
                )
            }
        // Without timed lines nobody can tell where a phrase is.
        val shortestMs = separator.expectedMs(SHORTEST_CLIP_MS)
        val sung =
            fits.filter {
                val voice = songs[it.voice]
                tracks[it.voice].lines.isNotEmpty() && (timeLeftMs(voice.id, (voice.duration ?: 0L) * 1_000L) ?: 0L) > shortestMs
            }
        DjDiagnostics.log {
            "acapella plan: ${songs.size} songs, ${analyses.count { it?.tempo != null }} measured, ${fits.size} pairs fit, " +
                "${involved.count {
                    tracks[it].lines.isNotEmpty()
                }} of ${involved.size} with timed lyrics, ${sung.size} pairs in time to separate, which takes ${shortestMs / 1_000}s or more"
        }
        if (sung.isEmpty()) return
        val ideas = withContext(Dispatchers.IO) { oracle().chooseAcapellas(tracks, sung, credentials) }
        if (ideas == null) {
            DjDiagnostics.log { "acapella plan: no AI answer, trying again when the next song starts" }
            return
        }
        consideredIds = ids
        // The server does one thing at a time, so what is heard first goes first.
        for (idea in ideas.sortedBy { it.fit.voice }) {
            val plan =
                Plan(
                    voice = songs[idea.fit.voice],
                    base = songs[idea.fit.base],
                    phrase = DjLyricLine(idea.phraseStartMs, idea.phraseEndMs, ""),
                    dropMs = idea.dropMs,
                    baseLines = tracks[idea.fit.base].lines,
                    reason = idea.reason,
                )
            plans += plan
            DjDiagnostics.log {
                "acapella plan: ${plan.voice.id} ${idea.phraseStartMs}-${idea.phraseEndMs}ms over ${plan.base.id} " +
                    "dropping at ${idea.dropMs ?: "any line"}, ${idea.reason.take(120)}"
            }
        }
        if (ideas.isEmpty()) DjDiagnostics.log { "acapella plan: the AI liked none" }
    }

    private suspend fun prepare(
        plan: Plan,
        test: Boolean,
    ): Prepared? {
        fun giveUp(why: String): Prepared? {
            DjDiagnostics.log { "acapella ${plan.voice.id} over ${plan.base.id} given up: $why" }
            return null
        }

        fun wanted(): Boolean {
            if (!Settings.shared.djModeEnabled || !Settings.shared.djStemsEnabled) return false
            val songs = queue()
            return songs.any { it.id == plan.base.id } && songs.first().id != plan.base.id &&
                (timeLeftMs(plan.voice.id, plan.phrase.startMs) ?: 0L) > 0L
        }
        if (!wanted()) return giveUp("the queue or the settings changed")
        val (voiceResource, baseResource) = withContext(Dispatchers.IO) { fetch(plan.voice) to fetch(plan.base) }
        if (voiceResource == null || baseResource == null) return giveUp("no stream")
        val middleMs = (plan.phrase.startMs + plan.phrase.endMs) / 2
        val outgoing = analyze(voiceResource, (middleMs - ANALYSIS_MS / 2).coerceAtLeast(0L), ANALYSIS_MS)
        val incoming = analyze(baseResource, ((plan.dropMs ?: 0L) - BASE_BEFORE_DROP_MS).coerceAtLeast(0L), ANALYSIS_MS)
        val options = djMixOptions(outgoing, incoming, 0.0, unchecked = test)
        val shift = options.acapellaShift
        if (outgoing == null || incoming == null || shift == null) return giveUp(options.reason)
        // Every second counts on a slow server, so the lyrics say where the mix goes and only that much is separated.
        val place =
            placeAcapella(
                outgoing = outgoing,
                incoming = incoming,
                outgoingVoice = DjVoiceActivity.of(outgoing.startMs, outgoing.endMs, listOf(plan.phrase)),
                incomingVoice = DjVoiceActivity.of(incoming.startMs, incoming.endMs, plan.baseLines),
                earliestStartMs = 0.0,
                unchecked = true,
                phraseEndMs = plan.phrase.endMs.toDouble(),
                dropMs = plan.dropMs?.toDouble(),
            ) ?: return giveUp("no bars to put it on")
        val mix = place.mix
        val barMs = BEATS_PER_BAR * mix.beatMs
        val baseFromMs = mix.incomingPositionMs(mix.startMs) - CLIP_MARGIN_MS
        val baseUntilMs = mix.inDropMs + CLIP_MARGIN_MS
        val requests =
            listOfNotNull(
                clip(voiceResource, mix.outStartMs - barMs, mix.outDropMs + barMs, DjStemKind.VOCALS),
                clip(baseResource, baseFromMs, baseUntilMs, DjStemKind.VOCALS, DjStemKind.INSTRUMENTAL)
                    .takeIf { plan.baseLines.isEmpty() || place.incomingSings },
            )
        val neededMs = separator.expectedMs(requests)
        val leftMs = timeLeftMs(plan.voice.id, plan.phrase.startMs) ?: 0L
        DjDiagnostics.log {
            "acapella ${plan.voice.id} over ${plan.base.id}: ${requests.sumOf { it.windowMs } / 1_000}s of audio to separate, " +
                "${if (requests.size == 1) "the next song has no voice there" else "both songs"}, " +
                "${neededMs / 1_000}s needed and ${leftMs / 1_000}s left"
        }
        if (neededMs > leftMs) return giveUp("the server would not be done in time")
        val clips =
            separator.separate(requests, keepWaiting = { withContext(Dispatchers.Main.immediate) { wanted() } })
                ?: return giveUp("not separated")
        DjDiagnostics.log { "acapella ${plan.voice.id} over ${plan.base.id} prepared, ${options.reason}" }
        return Prepared(
            outgoingId = voiceResource.videoId,
            incomingId = baseResource.videoId,
            outgoing = outgoing,
            incoming = incoming,
            shift = shift,
            voice = clips.first(),
            incomingClip = clips.getOrNull(1),
            incomingLines = DjVoiceActivity.of(baseFromMs, baseUntilMs, plan.baseLines),
            dropMs = mix.inDropMs,
        )
    }

    private fun clip(
        resource: PlaybackResource,
        fromMs: Double,
        untilMs: Double,
        vararg kinds: DjStemKind,
    ): DjClipRequest {
        val startMs = minOf(fromMs, untilMs - SHORTEST_CLIP_MS).toLong().coerceAtLeast(0L)
        return DjClipRequest(resource.videoId, startMs, untilMs.toLong() - startMs, kinds.toSet()) { open(resource) }
    }

    private suspend fun timedLines(song: SongItem): List<DjLyricLine> {
        val repository = lyrics() ?: return emptyList()
        val artist = song.artists.joinToString(", ") { it.name }.ifBlank { return emptyList() }
        return withContext(Dispatchers.IO) {
            val raw = runCatching { repository.getLyrics(song.id, song.title, artist, song.duration)?.lyrics }.getOrNull()
            val entries = LyricsUtils.parseLyrics(raw.orEmpty()).filter { it.text.isNotBlank() && !it.isBackground }
            if (entries.size < MIN_TIMED_LINES || !LyricsUtils.hasPlaybackTiming(entries)) return@withContext emptyList()
            entries.mapIndexed { i, entry ->
                val next = entries.getOrNull(i + 1)?.time ?: Long.MAX_VALUE
                val end = minOf(entry.endTime?.takeIf { it > entry.time } ?: next, next, entry.time + longestLineMs(entry.text))
                DjLyricLine(entry.time, end, entry.text)
            }
        }
    }

    // A line often seems to last until the next one, however long the singer pauses.
    private fun longestLineMs(text: String): Long = (1_000L + 150L * text.length).coerceIn(4_000L, 8_000L)

    private companion object {
        const val START_DELAY_MS = 20_000L
        const val BETWEEN_SONGS_MS = 2_000L
        const val ANALYSIS_MS = 45_000L
        const val MAX_SONGS = 10
        const val MIN_NEW_SONGS = 4
        const val MIN_TIMED_LINES = 6
        const val BEATS_PER_BAR = 4
        val SONG_SECONDS = 90L..600L

        const val TEST_SONGS = 6
        const val TEST_END_MS = 12_000L
        const val TEST_PHRASE_MS = 14_000L

        // Before the drop, room for the longest stretch of music. Around it, room for the decoder to start a little off.
        const val BASE_BEFORE_DROP_MS = 34_000L
        const val CLIP_MARGIN_MS = 1_000.0
        const val SHORTEST_CLIP_MS = 9_000L

        // Setting a mix up takes some seconds, and songs rarely play to their last one.
        const val LEAD_MS = 15_000L
        const val COUNTED_ON = 0.9
    }
}
