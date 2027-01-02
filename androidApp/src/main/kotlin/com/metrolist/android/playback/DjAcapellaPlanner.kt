package com.metrolist.android.playback

import com.metrolist.shared.api.lyrics.LyricsUtils
import com.metrolist.shared.api.stems.DjStemKind
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.playback.DJ_SURE_DOWNBEAT
import com.metrolist.shared.playback.DjAcapellaFit
import com.metrolist.shared.playback.DjAcapellaIdea
import com.metrolist.shared.playback.DjAcapellaQuestion
import com.metrolist.shared.playback.DjAcapellaTest
import com.metrolist.shared.playback.DjDiagnostics
import com.metrolist.shared.playback.DjLyricLine
import com.metrolist.shared.playback.DjStem
import com.metrolist.shared.playback.DjSungTrack
import com.metrolist.shared.playback.DjTimedMix
import com.metrolist.shared.playback.DjTrackAnalysis
import com.metrolist.shared.playback.DjVoiceActivity
import com.metrolist.shared.playback.balanced
import com.metrolist.shared.playback.beatmatchSpeed
import com.metrolist.shared.playback.canSingOver
import com.metrolist.shared.playback.djMixOptions
import com.metrolist.shared.playback.fittedVoice
import com.metrolist.shared.playback.isAcapellaDue
import com.metrolist.shared.playback.placeAcapella
import com.metrolist.shared.playback.singsInKey
import com.metrolist.shared.playback.songsShareAlbum
import com.metrolist.shared.playback.withIntro
import com.metrolist.shared.repository.LyricsRepository
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** What an acapella plays instead of the two tracks. [music] is null when the next song can play as it is. */
internal class DjMixStems(
    val voice: DjStem,
    val music: DjStem?,
)

/**
 * Prepares acapella mixes in the background, because separating a voice can take a home computer minutes. It measures the
 * upcoming songs, lets the AI read the lyrics of those that could sing over each other and pick the phrases, and has only
 * those stretches separated. The songs of a mix are held back while others play, and [dueMix] says when a finished one gets
 * its turn. Everything here is optional: without a finished mix the playlist just goes on. The plans outlive the app process
 * in the [store].
 */
internal class DjAcapellaPlanner(
    private val scope: CoroutineScope,
    private val separator: DjStemSeparator,
    private val store: DjAcapellaStore,
    private val lyrics: () -> LyricsRepository?,
    private val hasAi: () -> Boolean,
    /** Lets the AI pick phrases of these songs, whose tracks are in the question in the same order. Null without an answer. */
    private val choose: suspend (List<SongItem>, DjAcapellaQuestion) -> List<DjAcapellaIdea>?,
    /** The current song and those after it, in order. */
    private val queue: () -> List<SongItem>,
    private val isPlaying: () -> Boolean,
    private val fetch: suspend (SongItem) -> PlaybackResource?,
    private val analyze: suspend (PlaybackResource, Long, Long) -> DjTrackAnalysis?,
    private val open: (PlaybackResource) -> MediaCodecPcmProbe?,
) {
    /** What an acapella needs, measured and separated. */
    class Prepared(
        val outgoingId: String,
        val incomingId: String,
        val outgoing: DjTrackAnalysis,
        val incoming: DjTrackAnalysis,
        val voice: DjSeparatedClip,
        /** Null when the lyrics say that nobody sings before the drop, so the song can play as it is. */
        val incomingClip: DjSeparatedClip?,
        /** The part of the incoming song around the place chosen for the mix, and where its lyrics say that it sings there. */
        val incomingFromMs: Double,
        val incomingUntilMs: Double,
        baseLines: List<DjLyricLine>,
        val phraseEndMs: Double,
        val dropMs: Double,
        /** Plays nothing under the voice, for a test. */
        val voiceAlone: Boolean,
    ) {
        private val incomingLines = DjVoiceActivity.of(incomingFromMs, incomingUntilMs, baseLines)

        /**
         * The mix and what it plays, starting no earlier than [earliestStartMs]. Looks for the phrase in the separated voice,
         * because where that really sings decides where the mix goes. [giveUp] hears why there is none.
         */
        suspend fun place(
            earliestStartMs: Double,
            giveUp: (String) -> Unit,
        ): Pair<DjTimedMix, DjMixStems>? {
            fun none(why: String): Pair<DjTimedMix, DjMixStems>? {
                giveUp(why)
                return null
            }

            val sound = voice.load(DjStemKind.VOCALS) ?: return none(UNREADABLE)
            val incomingSound = incomingClip?.let { it.load(DjStemKind.VOCALS) ?: return none(UNREADABLE) }
            return withContext(Dispatchers.Default) {
                val sung = DjVoiceActivity.of(sound, outgoing.harmony.peakLevel)
                if (!sung.hasVoice) return@withContext none("nobody sings in this part of the song")
                val place =
                    placeAcapella(
                        outgoing = outgoing,
                        incoming = incoming,
                        outgoingVoice = sung,
                        incomingVoice = incomingSound?.let { DjVoiceActivity.of(it, incoming.harmony.peakLevel) } ?: incomingLines,
                        earliestStartMs = earliestStartMs,
                        phraseEndMs = phraseEndMs,
                        dropMs = dropMs,
                        voiceAlone = voiceAlone,
                    ) ?: return@withContext none("no sung phrase left to use, ${sung.describe(phraseEndMs)}")
                // Played just as it came from the server, to judge the separation.
                if (voiceAlone) return@withContext place.mix to DjMixStems(sound, null)
                val music =
                    if (place.incomingSings && incomingClip != null) {
                        incomingClip.load(DjStemKind.INSTRUMENTAL) ?: return@withContext none(UNREADABLE)
                    } else {
                        null
                    }
                val moved = place.mix.fittedVoice(sound)
                place.mix.withIntro(earliestStartMs).balanced(moved, music, outgoing, incoming) to DjMixStems(moved, music)
            }
        }
    }

    /** The songs of a mix around the places chosen for it. Nothing is separated yet. */
    class Measured(
        val voiceResource: PlaybackResource,
        val baseResource: PlaybackResource,
        val outgoing: DjTrackAnalysis,
        val incoming: DjTrackAnalysis,
        val findings: String,
    )

    class Plan(
        val voice: SongItem,
        val base: SongItem,
        val phrase: DjLyricLine,
        val dropMs: Long?,
        val baseLines: List<DjLyricLine>,
        val reason: String,
        val voiceAlone: Boolean = false,
    ) {
        var isSettled = false
            private set
        var prepared: Prepared? = null
            private set
        val failed: Boolean get() = isSettled && prepared == null
        var wasPlayed = false
        var tries = 0

        /** What could be told without separating anything. Null until then. */
        var measured: Measured? = null

        /** Why the finished mix could not play, for the log. */
        var obstacle: String? = null

        val name: String get() = "${voice.id} over ${base.id}"

        /** Null when it could not be prepared. */
        fun settle(result: Prepared?) {
            prepared = result
            isSettled = true
        }
    }

    private val plans = ArrayList<Plan>()
    private var job: Job? = null
    private var preparing: Plan? = null
    private var consideredIds = emptySet<String>()

    // Voices that could not be prepared. They play like any other song, so that the same pair is not made again.
    private val failedVoiceIds = HashSet<String>()

    // Songs in which nobody can tell where a bar starts, or that change their tempo.
    private val unsteadyIds = HashSet<String>()
    private var askedDuringId: String? = null
    private var plannedQueueId: Long? = null
    private var currentId: String? = null
    private var songsSinceMix = 0
    private var test: DjAcapellaTest? = null
    private var isRestored = false
    private var saving: Job? = null

    fun planFor(voiceId: String?): Plan? = plans.firstOrNull { it.voice.id == voiceId && !it.failed }

    /** Whether the song waits for its turn in a plan and should not be moved for other reasons. */
    fun isPlanned(songId: String): Boolean = plans.any { !it.failed && (it.voice.id == songId || it.base.id == songId) }

    /** The mix to play next, now that a song starts, or null while others should play first. */
    fun dueMix(): Plan? {
        val ready = plans.filter { it.prepared != null }
        val others = queue().drop(1).count { !isPlanned(it.id) }
        val due = isAcapellaDue(songsSinceMix, ready.size, others, test != null)
        DjDiagnostics.log {
            "acapella turn: ${if (due) "now" else "not yet"}, $songsSinceMix songs since the last one, ${ready.size} mixes ready, " +
                "${plans.count { !it.isSettled }} being prepared"
        }
        return ready.firstOrNull()?.takeIf { due }
    }

    fun mixPlayed(voiceId: String?) {
        planFor(voiceId)?.wasPlayed = true
        save()
    }

    /** Brings back what was planned before the app was closed. Call before the first [songStarted]. */
    suspend fun restore() {
        if (isRestored) return
        val saved = store.load()
        val songs = queue().associateBy { it.id }
        val restored =
            saved?.plans.orEmpty().mapNotNull { plan ->
                val voice = songs[plan.voiceId] ?: return@mapNotNull null
                val base = songs[plan.baseId] ?: return@mapNotNull null
                restore(plan, voice, base)
            }
        // Loading takes a moment, in which another song may have started and called this again.
        if (isRestored) return
        isRestored = true
        if (saved == null) return
        currentId = saved.songId
        songsSinceMix = saved.songsSinceMix
        plans += restored
        DjDiagnostics.log {
            "acapella plan: ${restored.size} of ${saved.plans.size} mixes brought back from before the restart, " +
                "${restored.count { it.prepared != null }} ready"
        }
    }

    private suspend fun restore(
        saved: SavedAcapellas.Plan,
        voice: SongItem,
        base: SongItem,
    ): Plan {
        val lines = saved.baseLines.map { DjLyricLine(it.startMs, it.endMs, "") }
        val phrase = DjLyricLine(saved.phrase.startMs, saved.phrase.endMs, "")
        val plan = Plan(voice, base, phrase, saved.dropMs, lines, saved.reason, saved.voiceAlone)
        plan.tries = saved.tries
        val mix = saved.mix ?: return plan
        // Without its clips the mix is prepared again, which only asks for what is missing.
        val voiceClip = separator.kept(mix.voiceClip, VOICE_KINDS) ?: return plan
        val incomingClip = mix.incomingClip?.let { separator.kept(it, INCOMING_KINDS) ?: return plan }
        plan.settle(
            Prepared(
                outgoingId = mix.outgoingId,
                incomingId = mix.incomingId,
                outgoing = mix.outgoing,
                incoming = mix.incoming,
                voice = voiceClip,
                incomingClip = incomingClip,
                incomingFromMs = mix.incomingFromMs,
                incomingUntilMs = mix.incomingUntilMs,
                baseLines = lines,
                phraseEndMs = phrase.endMs.toDouble(),
                dropMs = mix.dropMs,
                voiceAlone = plan.voiceAlone,
            ),
        )
        return plan
    }

    // A mix that has played is not brought back.
    private fun save() {
        val kept = plans.filter { !it.failed && !it.wasPlayed }.map(::saved)
        val state = SavedAcapellas(System.currentTimeMillis(), currentId, songsSinceMix, kept).takeIf { kept.isNotEmpty() }
        saving?.cancel()
        saving = scope.launch { store.save(state) }
    }

    private fun saved(plan: Plan) =
        SavedAcapellas.Plan(
            voiceId = plan.voice.id,
            baseId = plan.base.id,
            phrase = SavedAcapellas.Line(plan.phrase.startMs, plan.phrase.endMs),
            dropMs = plan.dropMs,
            baseLines = plan.baseLines.map { SavedAcapellas.Line(it.startMs, it.endMs) },
            reason = plan.reason,
            voiceAlone = plan.voiceAlone,
            tries = plan.tries,
            mix =
                plan.prepared?.let {
                    SavedAcapellas.Mix(
                        outgoingId = it.outgoingId,
                        incomingId = it.incomingId,
                        outgoing = it.outgoing,
                        incoming = it.incoming,
                        voiceClip = it.voice.name,
                        incomingClip = it.incomingClip?.name,
                        incomingFromMs = it.incomingFromMs,
                        incomingUntilMs = it.incomingUntilMs,
                        dropMs = it.dropMs,
                    )
                },
        )

    /**
     * Call when a song starts. A plan lasts as long as both of its songs are still to come, also when the same playlist is
     * started again from another song, which makes a new [queueId]. Another playlist drops it, which also cancels its jobs on
     * the server. With a [test] the pairs are found without asking the AI.
     */
    fun songStarted(
        queueId: Long,
        test: DjAcapellaTest?,
    ) {
        this.test = test
        if (queueId != plannedQueueId) {
            if (plans.isNotEmpty()) DjDiagnostics.log { "acapella plan: another queue, only mixes with songs still in it are kept" }
            consideredIds = emptySet()
            failedVoiceIds.clear()
            unsteadyIds.clear()
            askedDuringId = null
            // The first queue of a new process is the one that the restored plans were made for.
            if (plannedQueueId != null) {
                currentId = null
                songsSinceMix = 0
            }
            plannedQueueId = queueId
        }
        val songs = queue()
        val current = songs.firstOrNull()?.id
        if (current != null && current != currentId) {
            currentId = current
            songsSinceMix = if (plans.any { it.base.id == current && it.wasPlayed }) 0 else songsSinceMix + 1
        }
        val ids = songs.map { it.id }.toSet()
        val voiceAlone = test == DjAcapellaTest.VOICE_ALONE
        val over =
            plans.filter {
                // The mix at the end of the current song is already set up.
                val isNext = it.voice.id == current && it.prepared != null
                it.voice.id !in ids || it.base.id !in ids || it.base.id == current || (it.voiceAlone != voiceAlone && !isNext)
            }
        for (plan in over) {
            plans -= plan
            if (!plan.wasPlayed) {
                DjDiagnostics.log {
                    val state = if (plan.prepared != null) "prepared" else "unfinished"
                    val why =
                        when {
                            plan.base.id == current -> plan.obstacle ?: "its music plays already"
                            plan.voiceAlone != voiceAlone -> "the forced mix style changed"
                            else -> "a song left the queue"
                        }
                    "acapella plan: ${plan.name} dropped while $state, $why"
                }
            }
            if (plan === preparing) job?.cancel()
        }
        save()
        if (job?.isActive != true) job = scope.launch { prepareMixes() }
    }

    /** Like [songStarted], when another [test] is chosen while a song plays. */
    fun testChanged(test: DjAcapellaTest?) {
        val queueId = plannedQueueId ?: return
        // Pairs that are being looked for now would be for the test before.
        if (preparing == null) job?.cancel()
        songStarted(queueId, test)
    }

    private suspend fun prepareMixes() {
        // The next transition is measured first, with the same decoder. It also leaves time to change one's mind.
        delay(START_DELAY_MS)
        while (isOn()) {
            val hasWork = plans.any { !it.isSettled } || plans.size < MIN_PLANS
            if (hasWork && isPlaying() && separator.isAvailable(plannedSongs = plans.flatMap { listOf(it.voice.id, it.base.id) }.toSet())) {
                findPlans()
                for (plan in plans.toList()) {
                    if (plan.isSettled) continue
                    preparing = plan
                    try {
                        plan.settle(plan.measured?.let { prepare(plan, it) })
                    } catch (error: IOException) {
                        val again = ++plan.tries < MAX_TRIES
                        DjDiagnostics.log {
                            "acapella ${plan.voice.id} over ${plan.base.id}: ${if (again) "kept for later" else "given up"}"
                        }
                        if (!again) plan.settle(null)
                        break
                    } finally {
                        preparing = null
                        save()
                    }
                }
                dropFailed()
            }
            delay(ROUND_MS)
        }
    }

    // Separating takes minutes and measuring takes seconds, so every pair is measured before anything is separated, and those
    // that cannot be mixed make room for others.
    private suspend fun findPlans() {
        do {
            if (plans.size < MIN_PLANS) test?.let { pairUp(it) } ?: planByLyrics()
            for (plan in plans.toList()) {
                if (plan.isSettled || plan.measured != null) continue
                preparing = plan
                try {
                    plan.measured = measure(plan)
                    if (plan.measured == null) plan.settle(null)
                } finally {
                    preparing = null
                }
            }
        } while (dropFailed())
    }

    /** Whether there were any. */
    private fun dropFailed(): Boolean {
        val failed = plans.filter { it.failed }
        failed.forEach {
            failedVoiceIds += it.voice.id
            plans -= it
        }
        if (failed.isNotEmpty()) save()
        return failed.isNotEmpty()
    }

    private fun isOn() = Settings.shared.djModeEnabled && Settings.shared.djStemsEnabled

    // The next song is left out: it is already being loaded and nothing could be ready for it.
    private fun candidates(): List<SongItem> =
        queue()
            .drop(2)
            .filter { !it.isPodcast && !it.isLive && (it.duration ?: 0L) in SONG_SECONDS && !isPlanned(it.id) }
            .filter { it.id !in failedVoiceIds && (it.id !in unsteadyIds || test == DjAcapellaTest.VOICE_ALONE) }
            .distinctBy { it.id }
            .take(MAX_SONGS)

    // The voice comes from a song whose lyrics tell where it is sung, as far as there are any, because separating a stretch
    // without a voice costs minutes for nothing.
    private suspend fun pairUp(test: DjAcapellaTest) {
        val songs = candidates()
        val lines = songs.map { timedLines(it) }
        val voiceAlone = test == DjAcapellaTest.VOICE_ALONE
        val fits =
            if (voiceAlone) {
                songs.indices.flatMap { voice ->
                    songs.indices
                        .filter { it != voice && canFollow(songs[voice], songs[it]) }
                        .map { DjAcapellaFit(voice, it) }
                }
            } else {
                val analyses = measured(songs)
                // What fits best comes first, but nothing that can be mixed is left out.
                fits(songs, analyses).sortedByDescending { fit ->
                    val bars = listOf(fit.voice, fit.base).minOf { analyses[it]?.grid?.downbeatConfidence ?: 0f }
                    if (isInKey(fit, analyses)) bars + 0.5f else bars
                }
            }
        val used = HashSet<Int>()
        val pairs =
            fits
                .sortedBy { lines[it.voice].isEmpty() }
                .filter { fit -> (fit.voice !in used && fit.base !in used).also { if (it) used += listOf(fit.voice, fit.base) } }
                .take(TEST_PLANS)
        DjDiagnostics.log { "acapella plan: testing, ${songs.size} songs, ${fits.size} pairs fit, ${pairs.size} to prepare" }
        for (pair in pairs) {
            val voice = songs[pair.voice]
            val lengthMs = (voice.duration ?: continue) * 1_000L
            val endMs = lastPhraseEndMs(lines[pair.voice], lengthMs) ?: (lengthMs - 2 * TEST_END_MS)
            val phraseMs = if (voiceAlone) VOICE_ALONE_MS else TEST_PHRASE_MS
            val phrase = DjLyricLine((endMs - phraseMs).coerceAtLeast(0L), endMs, "")
            val baseLines = lines[pair.base]
            // The voice alone is worth more time than a first line that falls on the drop.
            val dropMs = baseLines.firstOrNull()?.startMs.takeUnless { voiceAlone }
            add(Plan(voice, songs[pair.base], phrase, dropMs, baseLines, "testing", voiceAlone))
        }
    }

    // Rather a line with a pause after it, so that the singer has finished when the next song drops.
    private fun lastPhraseEndMs(
        lines: List<DjLyricLine>,
        lengthMs: Long,
    ): Long? {
        val late = lines.indices.filter { lines[it].endMs in lengthMs * 6 / 10..lengthMs - TEST_END_MS }
        val best = late.lastOrNull { i -> (lines.getOrNull(i + 1)?.startMs ?: Long.MAX_VALUE) - lines[i].endMs >= PAUSE_MS }
        return (best ?: late.lastOrNull())?.let { lines[it].endMs }
    }

    private fun isInKey(
        fit: DjAcapellaFit,
        analyses: List<DjTrackAnalysis?>,
    ): Boolean {
        val voice = analyses[fit.voice] ?: return false
        return singsInKey(voice, analyses[fit.base] ?: return false)
    }

    private suspend fun measured(songs: List<SongItem>): List<DjTrackAnalysis?> =
        songs.map { song ->
            val resource = withContext(Dispatchers.IO) { fetch(song) }
            val startedAt = System.nanoTime()
            // One measured before is known at once.
            resource?.let { analyze(it, 0L, ANALYSIS_MS) }.also {
                if (System.nanoTime() - startedAt >
                    NOTICEABLE_NS
                ) {
                    delay(BETWEEN_SONGS_MS)
                }
            }
        }

    private fun fits(
        songs: List<SongItem>,
        analyses: List<DjTrackAnalysis?>,
    ): List<DjAcapellaFit> =
        songs.indices.flatMap { voice ->
            songs.indices.mapNotNull { base ->
                val over = analyses[voice] ?: return@mapNotNull null
                val under = analyses[base] ?: return@mapNotNull null
                DjAcapellaFit(voice, base).takeIf {
                    voice != base && canFollow(songs[voice], songs[base]) && canSingOver(over, under)
                }
            }
        }

    // Songs of a gapless album run into each other untouched.
    private fun canFollow(
        voice: SongItem,
        base: SongItem,
    ) = !Settings.shared.crossfadeGapless || !songsShareAlbum(voice, base)

    // Planning takes a while, in which a song may have become the next one.
    private fun add(plan: Plan) {
        val songs = queue().map { it.id }
        if (songs.indexOf(plan.voice.id) < 2 || songs.indexOf(plan.base.id) < 2) return
        plans += plan
        save()
    }

    private suspend fun planByLyrics() {
        // The AI is asked once per song at most.
        if (askedDuringId == currentId) return
        val songs = candidates()
        val ids = songs.map { it.id }.toSet()
        if (ids.size < 2 || (ids - consideredIds).size < minOf(MIN_NEW_SONGS, ids.size)) return
        if (!hasAi()) return
        val analyses = measured(songs)
        val fits = fits(songs, analyses).sortedByDescending { isInKey(it, analyses) }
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
        askedDuringId = currentId
        if (sung.isEmpty()) return
        val ideas = choose(songs, DjAcapellaQuestion(tracks, sung))
        if (ideas == null) {
            DjDiagnostics.log { "acapella plan: no AI answer, trying again when the next song starts" }
            return
        }
        consideredIds = ids
        for (idea in ideas) {
            val plan =
                Plan(
                    voice = songs[idea.fit.voice],
                    base = songs[idea.fit.base],
                    phrase = DjLyricLine(idea.phraseStartMs, idea.phraseEndMs, ""),
                    dropMs = idea.dropMs,
                    baseLines = tracks[idea.fit.base].lines,
                    reason = idea.reason,
                )
            add(plan)
            DjDiagnostics.log {
                "acapella plan: ${plan.voice.id} ${idea.phraseStartMs}-${idea.phraseEndMs}ms over ${plan.base.id} " +
                    "dropping at ${idea.dropMs ?: "any line"}, ${idea.reason.take(120)}"
            }
        }
        if (ideas.isEmpty()) DjDiagnostics.log { "acapella plan: the AI liked none" }
    }

    private fun isWanted(plan: Plan): Boolean {
        val ids = queue().map { it.id }
        return isOn() && plan in plans && plan.voice.id in ids && plan.base.id in ids.drop(1)
    }

    private fun giveUp(
        plan: Plan,
        why: String,
    ): Nothing? {
        DjDiagnostics.log { "acapella ${plan.name} given up: $why" }
        return null
    }

    /** Null when the songs cannot be mixed. */
    private suspend fun measure(plan: Plan): Measured? {
        if (!isWanted(plan)) return giveUp(plan, "the queue or the settings changed")
        val (voiceResource, baseResource) = withContext(Dispatchers.IO) { fetch(plan.voice) to fetch(plan.base) }
        if (voiceResource == null || baseResource == null) return giveUp(plan, "no stream")
        val middleMs = (plan.phrase.startMs + plan.phrase.endMs) / 2
        val outgoing = analyze(voiceResource, (middleMs - ANALYSIS_MS / 2).coerceAtLeast(0L), ANALYSIS_MS)
        val incoming = analyze(baseResource, ((plan.dropMs ?: 0L) - BASE_BEFORE_DROP_MS).coerceAtLeast(0L), ANALYSIS_MS)
        if (plan.voiceAlone) {
            if (outgoing == null || incoming == null) return giveUp(plan, "not analysed")
            return Measured(voiceResource, baseResource, outgoing, incoming, "nothing will play under it")
        }
        // The voice leaves its own drums, so a wrong tempo would be heard at once. Two places of the song have to agree on it.
        val opening = analyze(voiceResource, 0L, ANALYSIS_MS)?.grid
        val phraseBpm = outgoing?.grid?.bpm
        if (opening != null && phraseBpm != null && beatmatchSpeed(phraseBpm, opening.bpm, SAME_TEMPO) == null) {
            unsteadyIds += plan.voice.id
            return giveUp(plan, "its tempo is not steady, ${opening.bpm} BPM at the start and $phraseBpm in the phrase")
        }
        val voiceBarsKnown = hasKnownBars(voiceResource, outgoing)
        val baseBarsKnown = hasKnownBars(baseResource, incoming)
        if (!voiceBarsKnown) unsteadyIds += plan.voice.id
        if (!baseBarsKnown) unsteadyIds += plan.base.id
        val options =
            withContext(Dispatchers.Default) { djMixOptions(outgoing, incoming, 0.0, barsKnown = voiceBarsKnown && baseBarsKnown) }
        if (outgoing == null || incoming == null || !options.acapella) return giveUp(plan, options.reason)
        return Measured(voiceResource, baseResource, outgoing, incoming, options.reason)
    }

    /**
     * Null when the separated voice cannot be used. The voice is separated first and decides where the mix goes. Only then is
     * the other song separated, just the part that plays under it, if anybody sings there.
     */
    private suspend fun prepare(
        plan: Plan,
        measured: Measured,
    ): Prepared? {
        val outgoing = measured.outgoing
        val incoming = measured.incoming

        suspend fun place(
            voice: DjVoiceActivity,
            isGuess: Boolean,
        ) = withContext(Dispatchers.Default) {
            placeAcapella(
                outgoing = outgoing,
                incoming = incoming,
                outgoingVoice = voice,
                incomingVoice = DjVoiceActivity.of(incoming.startMs, incoming.endMs, plan.baseLines),
                earliestStartMs = 0.0,
                unchecked = isGuess,
                phraseEndMs = plan.phrase.endMs.toDouble(),
                dropMs = plan.dropMs?.toDouble(),
                voiceAlone = plan.voiceAlone,
            )
        }

        suspend fun separate(request: DjClipRequest): DjSeparatedClip? =
            separator
                .separate(listOf(request), keepWaiting = { withContext(Dispatchers.Main.immediate) { isWanted(plan) } })
                ?.single()

        if (!isWanted(plan)) return giveUp(plan, "the queue or the settings changed")
        // Every second counts on a slow server, so the lyrics say where the phrase is and only that much is separated.
        val guess =
            place(DjVoiceActivity.of(outgoing.startMs, outgoing.endMs, listOf(plan.phrase)), isGuess = true)?.mix
                ?: return giveUp(plan, "no bars to put it on")
        val barMs = BEATS_PER_BAR * guess.beatMs
        val voiceRequest = clip(measured.voiceResource, guess.outStartMs - barMs, guess.outDropMs + barMs, VOICE_KINDS)
        DjDiagnostics.log {
            "acapella ${plan.name}: ${voiceRequest.windowMs / 1_000}s of the voice to separate" +
                if (plan.voiceAlone) ", nothing else" else " first"
        }
        val voice = separate(voiceRequest) ?: return giveUp(plan, "the voice was not separated")
        val sound = voice.load(DjStemKind.VOCALS) ?: return giveUp(plan, UNREADABLE)
        val sung = withContext(Dispatchers.Default) { DjVoiceActivity.of(sound, outgoing.harmony.peakLevel) }
        if (!sung.hasVoice) return giveUp(plan, "nobody sings in this part of the song")
        val place =
            place(sung, isGuess = false)
                ?: return giveUp(plan, "no sung phrase left to use, ${sung.describe(plan.phrase.endMs.toDouble())}")
        val mix = place.mix
        val baseFromMs = mix.incomingPositionMs(mix.layerStartMs) - CLIP_MARGIN_MS
        val baseUntilMs = mix.inDropMs + CLIP_MARGIN_MS
        val needsMusic = !plan.voiceAlone && (plan.baseLines.isEmpty() || place.incomingSings)
        val incomingClip =
            if (needsMusic) {
                val request = clip(measured.baseResource, baseFromMs, baseUntilMs, INCOMING_KINDS)
                DjDiagnostics.log { "acapella ${plan.name}: the voice fits, ${request.windowMs / 1_000}s of the next song to separate" }
                separate(request) ?: return giveUp(plan, "the next song was not separated")
            } else {
                null
            }
        val prepared =
            Prepared(
                outgoingId = measured.voiceResource.videoId,
                incomingId = measured.baseResource.videoId,
                outgoing = outgoing,
                incoming = incoming,
                voice = voice,
                incomingClip = incomingClip,
                incomingFromMs = baseFromMs,
                incomingUntilMs = baseUntilMs,
                baseLines = plan.baseLines,
                phraseEndMs = plan.phrase.endMs.toDouble(),
                dropMs = mix.inDropMs,
                voiceAlone = plan.voiceAlone,
            )
        // The lyrics can be wrong about who sings where. Better to find out now than when its turn has come.
        prepared.place(earliestStartMs = 0.0) { giveUp(plan, it) } ?: return null
        DjDiagnostics.log {
            "acapella ${plan.name} prepared, " + (if (mix.rhythmOnly) "only the rhythm under it, " else "") +
                (if (place.cutsPhrase) "no pause before the drop so the voice is cut there, " else "") + measured.findings
        }
        return prepared
    }

    // Where the bars start is clear in one place of the song, or two far apart agree on it.
    private suspend fun hasKnownBars(
        resource: PlaybackResource,
        measured: DjTrackAnalysis?,
    ): Boolean {
        val grid = measured?.grid ?: return false
        if (grid.downbeatConfidence >= DJ_SURE_DOWNBEAT) return true
        val elsewhere = if (measured.startMs >= ELSEWHERE_MS) 0L else ELSEWHERE_MS
        val other = analyze(resource, elsewhere, ANALYSIS_MS)?.grid ?: return false
        return other.sharesBarsWith(grid)
    }

    private fun clip(
        resource: PlaybackResource,
        fromMs: Double,
        untilMs: Double,
        kinds: Set<DjStemKind>,
    ): DjClipRequest {
        val startMs = minOf(fromMs, untilMs - SHORTEST_CLIP_MS).toLong().coerceAtLeast(0L)
        return DjClipRequest(resource.videoId, startMs, untilMs.toLong() - startMs, kinds) { open(resource) }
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
        const val NOTICEABLE_NS = 50_000_000L
        const val ANALYSIS_MS = 45_000L
        const val SAME_TEMPO = 0.015f
        const val ELSEWHERE_MS = 60_000L
        const val MAX_SONGS = 10

        // One mix to play and one in reserve. With fewer, more are planned.
        const val MIN_PLANS = 2
        const val MAX_TRIES = 3
        const val ROUND_MS = 60_000L
        const val MIN_NEW_SONGS = 4
        const val MIN_TIMED_LINES = 6
        const val BEATS_PER_BAR = 4
        val SONG_SECONDS = 90L..600L

        const val TEST_PLANS = 2
        const val TEST_END_MS = 12_000L
        const val TEST_PHRASE_MS = 14_000L
        const val PAUSE_MS = 700L

        // Long enough to judge the voice. Without the other song to separate it takes no longer to prepare.
        const val VOICE_ALONE_MS = 24_000L

        // Before the drop, room for the longest stretch of music. Around it, room for the decoder to start a little off.
        const val BASE_BEFORE_DROP_MS = 34_000L
        const val CLIP_MARGIN_MS = 1_000.0
        const val SHORTEST_CLIP_MS = 9_000L

        val VOICE_KINDS = setOf(DjStemKind.VOCALS)
        val INCOMING_KINDS = setOf(DjStemKind.VOCALS, DjStemKind.INSTRUMENTAL)

        const val UNREADABLE = "the server's audio could not be read, it must be 16-bit FLAC"
    }
}
