package com.metrolist.android.playback

import com.metrolist.shared.api.lyrics.LyricsUtils
import com.metrolist.shared.api.stems.DjStemKind
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.playback.DjAcapellaFit
import com.metrolist.shared.playback.DjAcapellaIdea
import com.metrolist.shared.playback.DjAiCredentials
import com.metrolist.shared.playback.DjAiSetOracle
import com.metrolist.shared.playback.DjDiagnostics
import com.metrolist.shared.playback.DjLyricLine
import com.metrolist.shared.playback.DjSungTrack
import com.metrolist.shared.playback.DjTrackAnalysis
import com.metrolist.shared.playback.canSingOver
import com.metrolist.shared.playback.djMixOptions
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
        val incomingClip: DjSeparatedClip,
    )

    class Plan(
        val voice: SongItem,
        val base: SongItem,
        val phraseEndMs: Long?,
        val dropMs: Long?,
        val reason: String,
        val voiceStretch: Stretch,
        val baseStretch: Stretch,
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

    /** What to analyse of a song and the smaller part of it to separate. */
    class Stretch(
        val startMs: Long,
        val clipStartMs: Long,
        val clipEndMs: Long,
    )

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

    private fun planNeighbours() {
        val songs = queue().drop(1).take(TEST_SONGS)
        for ((voice, base) in songs.zipWithNext()) {
            val lengthMs = voice.duration?.times(1_000L) ?: continue
            if (isPlanned(voice.id) && planFor(voice.id)?.base?.id == base.id) continue
            val start = (lengthMs - ANALYSIS_MS).coerceAtLeast(0L)
            plans += Plan(voice, base, null, null, "testing", Stretch(start, start, start + ANALYSIS_MS), Stretch(0L, 0L, ANALYSIS_MS))
        }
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
        val sung = fits.filter { tracks[it.voice].lines.isNotEmpty() }
        DjDiagnostics.log {
            "acapella plan: ${songs.size} songs, ${analyses.count { it?.tempo != null }} measured, ${fits.size} pairs fit, " +
                "${involved.count {
                    tracks[it].lines.isNotEmpty()
                }} of ${involved.size} with timed lyrics, ${sung.size} pairs to choose from"
        }
        if (sung.isEmpty()) return
        val ideas = withContext(Dispatchers.IO) { oracle().chooseAcapellas(tracks, sung, credentials) }
        if (ideas == null) {
            DjDiagnostics.log { "acapella plan: no AI answer, trying again when the next song starts" }
            return
        }
        consideredIds = ids
        for (idea in ideas) {
            val plan = plan(idea, songs[idea.fit.voice], songs[idea.fit.base])
            plans += plan
            DjDiagnostics.log {
                "acapella plan: ${plan.voice.id} ${idea.phraseStartMs}-${idea.phraseEndMs}ms over ${plan.base.id} " +
                    "dropping at ${idea.dropMs ?: "any line"}, ${idea.reason.take(120)}"
            }
        }
        if (ideas.isEmpty()) DjDiagnostics.log { "acapella plan: the AI liked none" }
    }

    private fun plan(
        idea: DjAcapellaIdea,
        voice: SongItem,
        base: SongItem,
    ): Plan {
        val middle = (idea.phraseStartMs + idea.phraseEndMs) / 2
        val drop = idea.dropMs
        return Plan(
            voice = voice,
            base = base,
            phraseEndMs = idea.phraseEndMs,
            dropMs = drop,
            reason = idea.reason,
            voiceStretch =
                Stretch(
                    startMs = (middle - ANALYSIS_MS / 2).coerceAtLeast(0L),
                    clipStartMs = (idea.phraseStartMs - VOICE_MARGIN_MS).coerceAtLeast(0L),
                    clipEndMs = idea.phraseEndMs + VOICE_MARGIN_MS / 2,
                ),
            baseStretch =
                Stretch(
                    startMs = ((drop ?: 0L) - BASE_BEFORE_DROP_MS - BASE_MARGIN_MS).coerceAtLeast(0L),
                    clipStartMs = ((drop ?: 0L) - BASE_BEFORE_DROP_MS).coerceAtLeast(0L),
                    clipEndMs = maxOf((drop ?: 0L) + BASE_MARGIN_MS, BASE_BEFORE_DROP_MS + BASE_MARGIN_MS),
                ),
        )
    }

    private suspend fun prepare(
        plan: Plan,
        test: Boolean,
    ): Prepared? {
        fun giveUp(why: String): Prepared? {
            DjDiagnostics.log { "acapella ${plan.voice.id} over ${plan.base.id} given up: $why" }
            return null
        }

        // Once the voice song is playing, whoever waits for the result knows better when it is too late.
        fun wanted(): Boolean {
            if (!Settings.shared.djModeEnabled || !Settings.shared.djStemsEnabled) return false
            val ids = queue().map { it.id }
            return plan.voice.id in ids && plan.base.id in ids && ids.first() != plan.base.id
        }
        if (!wanted()) return giveUp("the queue or the settings changed")
        val (voiceResource, baseResource) = withContext(Dispatchers.IO) { fetch(plan.voice) to fetch(plan.base) }
        if (voiceResource == null || baseResource == null) return giveUp("no stream")
        val outgoing = analyze(voiceResource, plan.voiceStretch.startMs, ANALYSIS_MS)
        val incoming = analyze(baseResource, plan.baseStretch.startMs, ANALYSIS_MS)
        val options = djMixOptions(outgoing, incoming, 0.0, unchecked = test)
        val shift = options.acapellaShift
        if (outgoing == null || incoming == null || shift == null) return giveUp(options.reason)
        val clips =
            separator.separate(
                listOf(
                    clip(voiceResource, plan.voiceStretch, DjStemKind.VOCALS),
                    clip(baseResource, plan.baseStretch, DjStemKind.VOCALS, DjStemKind.INSTRUMENTAL),
                ),
                keepWaiting = { withContext(Dispatchers.Main.immediate) { wanted() } },
            ) ?: return giveUp("not separated")
        DjDiagnostics.log { "acapella ${plan.voice.id} over ${plan.base.id} prepared, ${options.reason}" }
        return Prepared(voiceResource.videoId, baseResource.videoId, outgoing, incoming, shift, clips[0], clips[1])
    }

    private fun clip(
        resource: PlaybackResource,
        stretch: Stretch,
        vararg kinds: DjStemKind,
    ) = DjClipRequest(resource.videoId, stretch.clipStartMs, stretch.clipEndMs - stretch.clipStartMs, kinds.toSet()) { open(resource) }

    private suspend fun timedLines(song: SongItem): List<DjLyricLine> {
        val repository = lyrics() ?: return emptyList()
        val artist = song.artists.joinToString(", ") { it.name }.ifBlank { return emptyList() }
        return withContext(Dispatchers.IO) {
            val raw = runCatching { repository.getLyrics(song.id, song.title, artist, song.duration)?.lyrics }.getOrNull()
            val entries = LyricsUtils.parseLyrics(raw.orEmpty()).filter { it.text.isNotBlank() && !it.isBackground }
            if (entries.size < MIN_TIMED_LINES || !LyricsUtils.hasPlaybackTiming(entries)) return@withContext emptyList()
            entries.mapIndexed { i, entry ->
                val next = entries.getOrNull(i + 1)?.time ?: Long.MAX_VALUE
                val end = minOf(entry.endTime?.takeIf { it > entry.time } ?: next, next, entry.time + MAX_LINE_MS)
                DjLyricLine(entry.time, end, entry.text)
            }
        }
    }

    private companion object {
        const val START_DELAY_MS = 20_000L
        const val BETWEEN_SONGS_MS = 2_000L
        const val ANALYSIS_MS = 45_000L
        const val MAX_SONGS = 10
        const val MIN_NEW_SONGS = 4
        const val TEST_SONGS = 4
        const val MIN_TIMED_LINES = 6
        const val MAX_LINE_MS = 8_000L
        val SONG_SECONDS = 90L..600L

        // Room around the phrase for the mix to find its bars, and before the drop for the longest stretch of music.
        const val VOICE_MARGIN_MS = 8_000L
        const val BASE_BEFORE_DROP_MS = 28_000L
        const val BASE_MARGIN_MS = 6_000L
    }
}
