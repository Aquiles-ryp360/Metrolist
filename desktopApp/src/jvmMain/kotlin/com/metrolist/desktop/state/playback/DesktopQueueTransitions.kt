package com.metrolist.desktop.state.playback

import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import com.metrolist.shared.api.voice.DjVoice
import com.metrolist.shared.api.voice.DjVoiceAnnouncer
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.playback.DjAiBpmOracle
import com.metrolist.shared.playback.DjAiCredentials
import com.metrolist.shared.playback.DjAiSetOracle
import com.metrolist.shared.playback.DjEffect
import com.metrolist.shared.playback.DjMixPlan
import com.metrolist.shared.playback.DjNarration
import com.metrolist.shared.playback.DjTrackHands
import com.metrolist.shared.playback.KeyEstimate
import com.metrolist.shared.playback.MusicPlayer
import com.metrolist.shared.playback.MusicQueue
import com.metrolist.shared.playback.PlaybackCrossfadeSkip
import com.metrolist.shared.playback.TempoEstimate
import com.metrolist.shared.playback.beatAlignDelayMs
import com.metrolist.shared.playback.beatmatchSpeed
import com.metrolist.shared.playback.corroboratedConfidence
import com.metrolist.shared.playback.djBassSwapGainsDb
import com.metrolist.shared.playback.djOutgoingHighPassHz
import com.metrolist.shared.playback.mixCompatibility
import com.metrolist.shared.playback.playbackCrossfadeGains
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import java.time.LocalDateTime
import java.time.format.TextStyle
import java.util.Locale

internal class DesktopQueueTransitions(
    private val scope: CoroutineScope,
    private val player: MusicPlayer,
    private val queue: MusicQueue,
    private val video: DesktopVideoLifecycle,
    private val fetch: suspend (SongItem) -> PlaybackResource?,
    private val onSongChanged: (SongItem, PlaybackResource, String?) -> Unit,
    private val onUnconsumedEof: () -> Unit,
    private val episodeResumePosition: suspend (SongItem, Long) -> Long,
    private val allowed: () -> Boolean = { true },
) {
    private var crossfadeJob: Job? = null
    var isCrossfading = false
        private set
    private val crossfadeSkip = MutableStateFlow<PlaybackCrossfadeSkip?>(null)

    @Volatile
    private var crossfadeProgress = 0f
    private val pendingEofState = MutableStateFlow(false)
    private var pendingEof: Boolean
        get() = pendingEofState.value
        set(value) {
            pendingEofState.value = value
        }
    private var attemptedPreload: Pair<Long, Long>? = null
    private var targetKey: Long? = null
    private var targetSongId: String? = null
    private var originalSong: SongItem? = null
    private var originalInstanceId = 0L
    private var preloadJob: Job? = null
    private var preloadToken: MusicPlayer.PlaybackPreloadToken? = null
    private var preloadSong: SongItem? = null
    private var preloadResource: PlaybackResource? = null
    private var preloadInstanceId = 0L
    private var retiredPlaybackInstanceId: Long? = null

    // DJ beatmatch (Phase 2b): tempos measured during preload, and the glide-back after a match.
    private var outgoingTempo: TempoEstimate? = null
    private var incomingTempo: TempoEstimate? = null
    private var incomingStartPhase: TempoEstimate? = null
    private var outgoingEndPhase: TempoEstimate? = null
    private var outgoingPhaseWindowStartMs: Long = 0L
    private var beatmatchJob: Job? = null
    private var appliedBeatmatchSpeed: Float? = null

    // DJ beatmatch (Phase 2, online second opinion): reuses the app's AI engine to corroborate BPM.
    private val djAiBpmOracle by lazy { DjAiBpmOracle(GlobalContext.get().get<LyricsTranslationClient>()) }

    // DJ brain (Phase Cola): the AI that reads the hands and plans the blend. Its plan is computed off
    // the critical path during preload and read when the fade fires; null means the DSP defaults apply.
    private val djAiSetOracle by lazy { DjAiSetOracle(GlobalContext.get().get<LyricsTranslationClient>()) }
    private var djTransitionPlan: DjMixPlan? = null

    // DJ voice (Phase Voz): the announcer speaks a short line over the incoming intro. The line and its voice
    // are written off the critical path alongside the plan; crossfade() plays it when the fade fires. The
    // voice list is fetched once and cached. Null narration means the DJ stays silent this time.
    private val djVoiceAnnouncer by lazy { GlobalContext.get().getOrNull<DjVoiceAnnouncer>() }
    private var djVoices: List<DjVoice> = emptyList()
    private var djNarration: DjNarration? = null

    // Phase Voz: transitions in a row that went by without the announcer speaking.
    private var djSilentTransitions = 0
    private var djLastVoiceId: String? = null
    private val djRecentLines = ArrayDeque<String>()

    // TEST MODE mid-song cut: when set, the blend fires at this position in the outgoing track regardless of the
    // brain's plan, so a cut lands mid-song. Null means only the brain's plan (or the natural end) applies.
    private var djForcedCutAtMs: Long? = null

    fun retireCurrentPlayback() {
        retiredPlaybackInstanceId = player.currentPlaybackInstanceId
        pendingEof = false
    }

    fun cancel() {
        crossfadeJob?.cancel()
        attemptedPreload = null
        targetKey = null
        targetSongId = null
        preloadJob?.cancel()
        preloadJob = null
        preloadToken = null
        preloadSong = null
        preloadResource = null
        preloadInstanceId = 0L
        player.cancelNext()
        beatmatchJob?.cancel()
        beatmatchJob = null
        outgoingTempo = null
        incomingTempo = null
        incomingStartPhase = null
        outgoingEndPhase = null
        appliedBeatmatchSpeed = null
        djForcedCutAtMs = null
        resetCrossfade()
        pendingEof = false
    }

    fun failedOutgoingTrack(
        videoId: String?,
        instanceId: Long,
    ): SongItem? {
        val outgoing = originalSong ?: return null
        if (!isCrossfading || outgoing.id != videoId || originalInstanceId != instanceId) return null
        cancel()
        return outgoing
    }

    // Skipping during a fade finishes it quickly and keeps the incoming track playing instead of restarting it.
    fun finishCrossfadeForSkip(): Boolean {
        if (!isCrossfading || crossfadeJob?.isActive != true || !player.isPlaying.value || player.nextPlayerFailed) return false
        crossfadeSkip.compareAndSet(null, PlaybackCrossfadeSkip(crossfadeProgress, System.nanoTime() / 1_000_000L))
        return true
    }

    fun acceptsPlaybackEvent(instanceId: Long): Boolean {
        if (retiredPlaybackInstanceId != null && player.currentPlaybackInstanceId != retiredPlaybackInstanceId) {
            retiredPlaybackInstanceId = null
        }
        if (instanceId == retiredPlaybackInstanceId) return false
        return (isCrossfading && instanceId == originalInstanceId) || instanceId == player.currentPlaybackInstanceId
    }

    fun onEof(instanceId: Long): Boolean {
        if (!acceptsPlaybackEvent(instanceId)) return true
        if (!allowed() || !hasCurrentTarget()) {
            cancel()
            return false
        }
        if (isCrossfading) {
            pendingEof = true
            return true
        }
        return promotePreparedNext(instanceId)
    }

    fun promoteNext(
        startPlaying: Boolean,
        beforePromotion: () -> Unit,
    ): Boolean {
        if (isCrossfading || !allowed() || !hasCurrentTarget() || queue.peekNext()?.isPodcast == true) return false
        return promotePreparedNext(player.currentPlaybackInstanceId, startPlaying, beforePromotion)
    }

    private fun promotePreparedNext(
        instanceId: Long,
        startPlaying: Boolean? = null,
        beforePromotion: () -> Unit = {},
    ): Boolean {
        val token = preloadToken
        val song = preloadSong
        val resource = preloadResource
        if (token != null && song != null && resource != null && preloadInstanceId == instanceId) {
            if (!player.isPreloadedNextActive(token)) return false
            beforePromotion()
            crossfadeJob?.cancel()
            preloadToken = null
            preloadSong = null
            preloadResource = null
            preloadJob = null
            val previousSongId = player.currentSong.value?.id
            player.setNextVolume(100f)
            if (
                player.swapToNext(
                    token,
                    resource,
                    startPlaying = startPlaying,
                    beforeResume = {
                        queue.getNext()
                        player.setCurrentSong(song)
                    },
                )
            ) {
                targetKey = null
                targetSongId = null
                onSongChanged(song, resource, previousSongId)
                return true
            }
            player.cancelNext()
        }
        return false
    }

    fun queueChanged() {
        if (targetKey != null && (!allowed() || !hasCurrentTarget())) {
            val ended = pendingEof
            cancel()
            if (ended) scope.launch { onUnconsumedEof() }
        }
    }

    private fun hasCurrentTarget(): Boolean =
        targetKey != null &&
            queue.state.value.let {
                val target = it.entries.getOrNull(it.currentIndex + 1)
                target != null && target.key == targetKey && target.song.id == targetSongId
            }

    fun nearEnd(
        next: SongItem,
        gapless: Boolean,
        fadeDurationMs: Long = (Settings.shared.crossfadeDuration * 1_000f).toLong(),
        forcedCutAtMs: Long? = null,
    ) {
        queueChanged()
        if (!allowed()) return
        val state = queue.state.value
        val target = state.entries.getOrNull(state.currentIndex + 1)?.takeIf { it.song == next } ?: return
        val instanceId = player.currentPlaybackInstanceId
        val attempt = instanceId to target.key
        if (attemptedPreload == attempt) return
        attemptedPreload = attempt
        targetKey = target.key
        targetSongId = target.song.id
        val videoId = player.currentPlaybackResource.value?.videoId ?: player.currentSong.value?.id
        val crossfades = !gapless && (Settings.shared.crossfadeEnabled || Settings.shared.djModeEnabled) && fadeDurationMs > 0L
        preloadInstanceId = instanceId
        preloadJob =
            scope.launch {
                val resource = withContext(Dispatchers.IO) { fetch(next) } ?: return@launch
                if (!allowed() || !hasCurrentTarget() || player.currentPlaybackInstanceId != instanceId) return@launch
                if (next.isPodcast && episodeResumePosition(next, resource.durationSeconds?.times(1000L) ?: 0L) > 0L) return@launch
                val context = currentCoroutineContext()
                val token =
                    withContext(Dispatchers.IO) {
                        player.prepareNextTrack(
                            resource,
                            instanceId,
                            videoId,
                            startPaused = true,
                            shouldCommit = { context.isActive },
                            song = next,
                            continuous = !crossfades,
                        )
                    } ?: return@launch
                if (!allowed() || !hasCurrentTarget() || player.currentPlaybackInstanceId != instanceId) {
                    player.cancelNext()
                    return@launch
                }
                preloadSong = next
                preloadResource = resource
                preloadToken = token
                outgoingTempo = null
                incomingTempo = null
                incomingStartPhase = null
                outgoingEndPhase = null
                djTransitionPlan = null
                djNarration = null
                // TEST MODE mid-song cut: a cut point set by the caller, independent of the brain's plan, so the
                // blend fires here (mid-track) rather than only near the natural end.
                djForcedCutAtMs = forcedCutAtMs
                if (crossfades) {
                    crossfadeJob = launch { crossfade(next, resource, token, fadeDurationMs) }
                } else {
                    player.allowContinuousTransition(token)
                }
                if (Settings.shared.djModeEnabled) {
                    // Measure tempo off the critical path: the blend is already armed above, so this
                    // never delays when the incoming track starts. It only has to finish before the
                    // fade window is reached; if it does not, crossfade() falls back to a normal blend.
                    val outgoingResource = player.currentPlaybackResource.value
                    val outgoingSong = player.currentSong.value
                    launch {
                        incomingTempo = player.analyzeTempo(resource, startMs = 15_000L, windowMs = 30_000L)
                        outgoingTempo = outgoingResource?.let { player.analyzeTempo(it, startMs = 15_000L, windowMs = 30_000L) }
                        // Phase 2c: measure the beat phase where the transition happens (the incoming's
                        // start and the outgoing's end), so the incoming can be held back to land its
                        // beats on the outgoing's. Measured at the transition itself, not extrapolated.
                        incomingStartPhase = player.analyzeTempo(resource, startMs = 0L, windowMs = 20_000L)
                        val outDurationMs = player.duration.value
                        if (outgoingResource != null && outDurationMs > 35_000L) {
                            val windowStart = (outDurationMs - 30_000L).coerceAtLeast(0L)
                            outgoingPhaseWindowStartMs = windowStart
                            outgoingEndPhase = player.analyzeTempo(outgoingResource, startMs = windowStart, windowMs = 30_000L)
                        }
                        // Online second opinion: when AI is configured, ask it each track's BPM and
                        // raise the offline confidence where they agree, so the beatmatch gate below
                        // can trust tracks the DSP measured correctly but scored conservatively.
                        Settings.shared.djAiCredentials()?.let { credentials ->
                            incomingTempo = incomingTempo?.corroborate(resource.videoId, next, credentials)
                            if (outgoingResource != null && outgoingSong != null) {
                                outgoingTempo = outgoingTempo?.corroborate(outgoingResource.videoId, outgoingSong, credentials)
                            }
                            // Phase Cola: also measure the musical key of both tracks, rate the pairing, and
                            // let the AI brain plan the blend. It runs here, off the critical path, so its
                            // plan is usually ready before the fade fires; crossfade() reads it then and
                            // falls back to the DSP defaults when it is null.
                            if (outgoingSong != null) {
                                val incomingKey = player.analyzeKey(resource, startMs = 20_000L, windowMs = 40_000L)
                                val outgoingKey = outgoingResource?.let { player.analyzeKey(it, startMs = 20_000L, windowMs = 40_000L) }
                                // Phase Fraseo: how long the incoming track's intro is, so the brain can blend
                                // across it — its drop landing as the outgoing leaves, the classic DJ move.
                                val incomingIntroMs = player.analyzeIntroEnd(resource, windowMs = 45_000L)
                                val mix = mixCompatibility(outgoingTempo, outgoingKey, incomingTempo, incomingKey)
                                val plan =
                                    djAiSetOracle.planTransition(
                                        outgoing = outgoingSong.toDjHands(outgoingTempo, outgoingKey, player.duration.value),
                                        incoming =
                                            next.toDjHands(
                                                incomingTempo,
                                                incomingKey,
                                                resource.durationSeconds?.times(1000L),
                                                incomingIntroMs,
                                            ),
                                        compatibilitySummary = mix.summary,
                                        maxBlendSeconds = (fadeDurationMs / 1000L).toInt(),
                                        credentials = credentials,
                                    )
                                if (plan != null) {
                                    djTransitionPlan = plan
                                }
                            }
                        }
                    }
                }
                // Phase Voz: write the announcer line in its own light task, independent of the heavy tempo/key
                // analysis above, so it is ready well before the fade fires — the mid-song cut gives less lead than
                // the end-of-track flow, and the line only needs the incoming track name, not its DSP analysis.
                // A voice account without credits cannot speak the line, so the AI is not asked to write one.
                if (Settings.shared.djVoiceEnabled && Settings.shared.djVoiceApiKey.isNotBlank() &&
                    djVoiceAnnouncer?.unavailableReason() == null
                ) {
                    val outgoingForVoice = player.currentSong.value
                    launch {
                        Settings.shared.djAiCredentials()?.let { credentials ->
                            djVoiceAnnouncer?.let { announcer ->
                                if (djVoices.isEmpty()) djVoices = announcer.availableVoices()
                                if (djVoices.isNotEmpty()) {
                                    val narration =
                                        djAiSetOracle.narrateTransition(
                                            incoming = next.toDjHands(null, null, resource.durationSeconds?.times(1000L), null),
                                            recentTitles = djRecentTitles(outgoingForVoice),
                                            timeContext = djTimeContext(),
                                            language = djVoiceLanguage(),
                                            voices = djVoices,
                                            credentials = credentials,
                                            lastVoiceId = djLastVoiceId,
                                            recentLines = djRecentLines.toList(),
                                            mustSpeak = djSilentTransitions >= DJ_MAX_SILENT_TRANSITIONS,
                                        )
                                    if (narration != null) {
                                        djNarration = narration
                                        djLastVoiceId = narration.voiceId
                                        djRecentLines.addLast(narration.text)
                                        while (djRecentLines.size > DJ_RECENT_LINES_MAX) djRecentLines.removeFirst()
                                    }
                                }
                            }
                        }
                    }
                }
            }
    }

    private suspend fun TempoEstimate.corroborate(
        videoId: String,
        song: SongItem,
        credentials: DjAiCredentials,
    ): TempoEstimate {
        val artist = song.artists.joinToString(", ") { it.name }.ifBlank { null }
        val aiBpm = runCatching { djAiBpmOracle.bpmFor(videoId, song.title, artist, credentials) }.getOrNull()
        val boosted = corroboratedConfidence(this, aiBpm)
        return copy(confidence = boosted)
    }

    // Phase Voz: the DJ speaks in the app's language. DesktopLocaleManager sets the default locale from the
    // app-language setting (or the system locale when SYSTEM), so this follows the user's choice without a
    // hardcoded default. The English display name goes to the LLM as the target language, not to the user.
    private fun djVoiceLanguage(): String {
        val locale = Locale.getDefault()
        return locale.getDisplayLanguage(Locale.ENGLISH).ifBlank { locale.toLanguageTag() }
    }

    // Phase Voz: a factual moment for the announcer to riff on (weekday, part of day, month). Month rather than
    // season, since the hemisphere is unknown; the brain phrases it naturally in the target language.
    private fun djTimeContext(): String {
        val now = LocalDateTime.now()
        val partOfDay =
            when (now.hour) {
                in 5..11 -> "morning"
                in 12..17 -> "afternoon"
                in 18..22 -> "evening"
                else -> "late night"
            }
        val day = now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        val month = now.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        return "$day $partOfDay in $month"
    }

    // Phase Voz: a few recently played titles so the announcer can match the set's vibe.
    private fun SongItem.titleWithArtist(): String {
        val artist = artists.joinToString(", ") { it.name }.ifBlank { null }
        return if (artist == null) title else "$title by $artist"
    }

    private fun djRecentTitles(outgoing: SongItem?): List<String> {
        val snapshot = PlayerState.queue.snapshots.value
        val played =
            snapshot.displayedItems
                .take((snapshot.currentIndex + 1).coerceAtLeast(0))
                .takeLast(8)
                .map { it.titleWithArtist() }
        return (played + listOfNotNull(outgoing?.titleWithArtist())).distinct().takeLast(8)
    }

    private fun SongItem.toDjHands(
        tempo: TempoEstimate?,
        key: KeyEstimate?,
        durationMs: Long?,
        introEndMs: Long? = null,
    ): DjTrackHands =
        DjTrackHands(
            title = title,
            artist = artists.joinToString(", ") { it.name }.ifBlank { null },
            bpm = tempo?.bpm,
            bpmConfidence = tempo?.confidence,
            camelot = key?.camelot,
            keyConfidence = key?.confidence,
            durationMs = durationMs,
            introEndMs = introEndMs,
        )

    // DJ brain (Phase Cola): the blend length to actually use — the brain's choice when it has planned,
    // floored so a "hard cut" is near-instant but click-free, and never longer than the user's blend.
    // With no plan (AI off, or not ready before the fade fired) it stays the user's configured blend.
    private fun effectiveBlendMs(fadeDurationMs: Long): Long {
        val blendSeconds = (if (Settings.shared.djModeEnabled) djTransitionPlan else null)?.blendSeconds ?: return fadeDurationMs
        return (blendSeconds * 1000L).coerceIn(minOf(MIN_BRAIN_BLEND_MS, fadeDurationMs), fadeDurationMs)
    }

    // DJ brain (Phase Cola, C3): the position (ms) at which the brain wants the outgoing track cut early,
    // or null when it is letting the track run to its natural end. Only a cut that trims the tail counts.
    private fun djEarlyCutAtMs(durationMs: Long): Long? {
        // TEST MODE: a forced mid-song cut point wins over the brain's plan, so cuts are reliably audible.
        djForcedCutAtMs?.let { forced ->
            if (durationMs > 0L && forced in 1 until durationMs) return forced
        }
        val plan = (if (Settings.shared.djModeEnabled) djTransitionPlan else null) ?: return null
        if (!plan.cutEarly || plan.cutAtSeconds <= 0) return null
        val cutAtMs = plan.cutAtSeconds * 1000L
        if (durationMs <= 0L || cutAtMs >= durationMs) return null
        return cutAtMs
    }

    // DJ mode (Phase Fraseo): the outgoing position (ms) on which to begin a beat-matched blend so it starts
    // on a downbeat (a bar line of the detected beat grid) just before the natural fade point, instead of at
    // an arbitrary instant. Null when there is no confident beat grid, so the plain time-based trigger stands.
    private fun phraseSnapStartMs(
        durationMs: Long,
        blendMs: Long,
    ): Long? {
        if ((if (Settings.shared.djModeEnabled) djTransitionPlan else null)?.beatmatch == false) return null
        val phase = outgoingEndPhase ?: return null
        if (phase.confidence < DJ_BEAT_CONFIDENCE || phase.bpm <= 0f) return null
        val effectiveEnd = djEarlyCutAtMs(durationMs) ?: durationMs
        val fadeStartTarget = effectiveEnd - blendMs
        if (fadeStartTarget <= 0L) return null
        val barMs = (60_000f / phase.bpm) * DJ_PHRASE_SNAP_BEATS
        if (barMs < 1f) return null
        val anchor = outgoingPhaseWindowStartMs.toFloat() + phase.beatPhaseMs
        val delta = fadeStartTarget.toFloat() - anchor
        if (delta < 0f) return null
        val boundary = (anchor + (delta / barMs).toLong() * barMs).toLong()
        if (boundary < 0L || boundary > fadeStartTarget) return null
        return boundary
    }

    private suspend fun crossfade(
        next: SongItem,
        resource: PlaybackResource,
        token: MusicPlayer.PlaybackPreloadToken,
        fadeDurationMs: Long,
    ) {
        player.setCrossfadeSampling(fadeDurationMs)
        // DJ brain (Phase Cola): the fade fires within the brain's chosen blend of the end (shorter than
        // the user's max, down to a near-instant cut), re-read each sample so a plan that lands during the
        // approach still applies. Sampling stays armed at the full window so the shorter trigger is caught.
        // Early cut (C3): when the brain asks to cut the outgoing before its natural end, start the blend so
        // it finishes around cutAtSeconds, trimming the tail — reachable within the preload window near the end.
        // A new fade waits for the previous outgoing tail so it is not cut off.
        combine(
            player.currentPosition,
            player.duration,
            player.playbackSpeed,
            player.isPlaying,
            player.fadingOutSongId,
        ) { position, duration, speed, playing, fadingOutSongId ->
            if (!playing || fadingOutSongId != null) {
                false
            } else {
                val blend = effectiveBlendMs(fadeDurationMs)
                val naturalReached = desktopRemainingOutputMs(position, duration, speed) <= blend
                val cutAtMs = djEarlyCutAtMs(duration)
                val earlyCutReached = cutAtMs != null && position >= (cutAtMs - blend).coerceAtLeast(0L)
                val phraseStart = phraseSnapStartMs(duration, blend)
                val phraseReached = phraseStart != null && position >= phraseStart
                naturalReached || earlyCutReached || phraseReached
            }
        }.first { it }
        if (!allowed() || !hasCurrentTarget() || preloadToken != token || !player.isPreloadedNextActive(token)) {
            player.setCrossfadeSampling(null)
            return
        }
        originalSong = player.currentSong.value
        originalInstanceId = player.currentPlaybackInstanceId
        crossfadeSkip.value = null
        crossfadeProgress = 0f
        isCrossfading = true
        player.isCrossfading = true
        video.stopVideo()
        player.setNextVolume(0f)
        appliedBeatmatchSpeed = null
        // DJ brain (Phase Cola): read the AI's plan once so the whole blend is consistent. Null (AI off,
        // or the plan was not ready before the fade fired) means the DSP defaults apply. The brain only
        // narrows the DSP here: it can veto a beatmatch or an effect, never force one the DSP skipped.
        val djPlan = if (Settings.shared.djModeEnabled) djTransitionPlan else null
        val djBassSwap = djPlan == null || DjEffect.BASS_SWAP in djPlan.effects
        val djFilterOut = djPlan == null || DjEffect.FILTER_OUT in djPlan.effects
        // Phase Voz: speak the planned line over the incoming intro. Fire-and-forget so it never blocks or
        // delays the blend; the announcer boosts the voice and plays it on its own player.
        val narration = djNarration
        djNarration = null
        if (Settings.shared.djVoiceEnabled) {
            djSilentTransitions = if (narration != null) 0 else djSilentTransitions + 1
        }
        narration?.let { line ->
            scope.launch { djVoiceAnnouncer?.announce(line.text, line.voiceId) }
        }
        if (Settings.shared.djModeEnabled) {
            if (djBassSwap) {
                player.setTransitionLowGain(djBassSwapGainsDb(0f).first)
                player.setNextLowGain(djBassSwapGainsDb(0f).second)
            }
            // Beatmatch only when both tracks have a confidently steady beat and close-enough tempos, and
            // the brain (once it has planned) has not vetoed it.
            val out = outgoingTempo
            val inc = incomingTempo
            if (djPlan?.beatmatch != false &&
                out != null && inc != null && out.confidence >= DJ_BEAT_CONFIDENCE && inc.confidence >= DJ_BEAT_CONFIDENCE
            ) {
                val speed = beatmatchSpeed(out.bpm, inc.bpm)
                if (speed != null) {
                    player.setNextPlaybackSpeed(speed)
                    appliedBeatmatchSpeed = speed
                }
            }
        }
        // Phase 2c: with tempos matched, hold the incoming back so its first beat lands on an outgoing
        // beat. Needs a steady beat in both transition windows; the delay is under one beat, and the
        // incoming is fading up from silence, so the hold is inaudible. Otherwise it starts at once.
        appliedBeatmatchSpeed?.let { speed ->
            val outPhase = outgoingEndPhase
            val inPhase = incomingStartPhase
            if (outPhase != null && inPhase != null &&
                outPhase.confidence >= DJ_BEAT_CONFIDENCE && inPhase.confidence >= DJ_BEAT_CONFIDENCE
            ) {
                val periodMs = 60_000f / outPhase.bpm
                val alignMs =
                    beatAlignDelayMs(
                        outgoingWindowStartMs = outgoingPhaseWindowStartMs.toFloat(),
                        outgoingBeatPhaseMs = outPhase.beatPhaseMs,
                        outgoingPositionMs = player.currentPosition.value.toFloat(),
                        incomingBeatPhaseMs = inPhase.beatPhaseMs,
                        incomingSpeed = speed,
                        periodMs = periodMs,
                    )
                if (alignMs != null && alignMs.isFinite() && alignMs >= 1f) {
                    delay(alignMs.toLong())
                }
            }
        }
        if (!player.startNextPlayback(token)) {
            abortCrossfade()
            return
        }
        // The incoming song becomes current as soon as it starts; the outgoing player then fades out on its own clock.
        // Podcast SponsorBlock skips seek the current episode, which would cut the fade short, so a fade from or into an
        // episode keeps the swap at the fade's end. DJ mode also keeps the swap at the end, because its bass swap,
        // filter and beatmatch shape the outgoing player on every sample of the blend.
        if (!Settings.shared.djModeEnabled && !pendingEof && crossfadeSkip.value == null &&
            originalSong?.isPodcast != true && !next.isPodcast &&
            player.swapToNext(
                token,
                resource,
                initialTransitionGain = 0f,
                // A natural end clears the playback intent before the end-of-file handler runs.
                startPlaying = player.wantsPlayback || player.currentPlaybackReachedEnd,
                fadeOutDurationMs = fadeDurationMs,
                beforeResume = {
                    queue.getNext()
                    player.setCurrentSong(next)
                },
            )
        ) {
            preloadToken = null
            preloadSong = null
            preloadResource = null
            targetKey = null
            targetSongId = null
            onSongChanged(next, resource, originalSong?.id)
            player.setNextVolume(0f)
            player.setCrossfadeSampling(null)
            isCrossfading = false
            player.isCrossfading = false
            originalSong = null
            originalInstanceId = 0L
            crossfadeJob = null
            return
        }
        val startPosition = player.currentPosition.value
        val clock = DesktopCrossfadeClock(startPosition, effectiveBlendMs(fadeDurationMs))
        var progress = 0f
        while (progress < 1f) {
            if (!allowed() || !hasCurrentTarget() || !player.isPreloadedNextActive(token) || player.nextPlayerFailed) {
                abortCrossfade()
                return
            }
            val sampledPosition = player.currentPosition.value
            val sampledPlaying = player.isPlaying.value
            progress = maxOf(progress, clock.sample(sampledPosition, player.playbackSpeed.value, sampledPlaying, pendingEof))
            crossfadeSkip.value?.let { progress = maxOf(progress, it.progress(System.nanoTime() / 1_000_000L, sampledPlaying)) }
            crossfadeProgress = progress
            if (sampledPlaying || pendingEof) {
                val (outgoingGain, incomingGain) = playbackCrossfadeGains(progress)
                player.setTransitionVolume(outgoingGain * 100f)
                player.setNextVolume(incomingGain * 100f)
                if (Settings.shared.djModeEnabled) {
                    if (djBassSwap) {
                        val (outLowDb, inLowDb) = djBassSwapGainsDb(progress)
                        player.setTransitionLowGain(outLowDb)
                        player.setNextLowGain(inLowDb)
                    }
                    if (djFilterOut) {
                        player.setTransitionHighPass(djOutgoingHighPassHz(progress))
                    }
                }
            }
            if (progress < 1f && crossfadeSkip.value != null) {
                // A skip ramps on wall-clock frames, so it finishes even if the outgoing clock stalls.
                delay(16L)
            } else if (progress < 1f) {
                combine(
                    player.currentPosition,
                    player.isPlaying,
                    player.playbackStateChanges,
                    pendingEofState,
                    crossfadeSkip,
                ) { position, playing, _, eof, skip ->
                    position != sampledPosition || playing != sampledPlaying || eof || skip != null || player.nextPlayerFailed
                }.first { it }
            }
        }
        // Gains apply when PCM is queued, so keep the muted outgoing player until its queued audio has played; pauses hold the wait.
        var drainMs = player.queuedOutputMs().coerceAtMost(1_000L)
        var drainTickMs = System.nanoTime() / 1_000_000L
        while (drainMs > 0 && !pendingEof) {
            delay(16L)
            val nowMs = System.nanoTime() / 1_000_000L
            if (player.isPlaying.value) drainMs -= nowMs - drainTickMs
            drainTickMs = nowMs
        }
        if (!allowed() || !hasCurrentTarget() || !player.isPreloadedNextActive(token) || player.nextPlayerFailed) {
            abortCrossfade()
            return
        }
        val promoted =
            player.swapToNext(
                token,
                resource,
                startPlaying = pendingEof || player.wantsPlayback,
                beforeResume = {
                    queue.getNext()
                    player.setCurrentSong(next)
                },
            )
        if (!promoted) {
            abortCrossfade()
            return
        }
        preloadToken = null
        preloadSong = null
        preloadResource = null
        targetKey = null
        targetSongId = null
        onSongChanged(next, resource, originalSong?.id)
        player.setTransitionVolume(100f)
        player.setNextVolume(0f)
        player.setTransitionLowGain(0f)
        player.setNextLowGain(0f)
        player.setTransitionHighPass(0f)
        player.setCrossfadeSampling(null)
        // The beatmatched track is now current; ease it back from the matched tempo to the real one.
        appliedBeatmatchSpeed?.let { matched ->
            beatmatchJob?.cancel()
            beatmatchJob = scope.launch { glideBeatmatchBack(matched, player.userPlaybackSpeed()) }
        }
        appliedBeatmatchSpeed = null
        outgoingTempo = null
        incomingTempo = null
        incomingStartPhase = null
        outgoingEndPhase = null
        crossfadeSkip.value = null
        isCrossfading = false
        player.isCrossfading = false
        originalSong = null
        originalInstanceId = 0L
        pendingEof = false
    }

    // Eases the (now current) track from its blend-matched speed back to the user's speed over [durationMs].
    private suspend fun glideBeatmatchBack(
        from: Float,
        to: Float,
        durationMs: Long = 3_000L,
    ) {
        if (from == to) {
            player.setCurrentPlaybackSpeedTransient(to)
            return
        }
        val steps = 30
        val stepMs = (durationMs / steps).coerceAtLeast(1L)
        for (i in 1..steps) {
            if (!currentCoroutineContext().isActive) return
            val t = i.toFloat() / steps
            val eased = t * t * (3f - 2f * t)
            player.setCurrentPlaybackSpeedTransient(from + (to - from) * eased)
            delay(stepMs)
        }
        player.setCurrentPlaybackSpeedTransient(to)
    }

    private fun resetCrossfade() {
        crossfadeSkip.value = null
        isCrossfading = false
        player.isCrossfading = false
        player.setTransitionLowGain(0f)
        player.setNextLowGain(0f)
        player.setTransitionHighPass(0f)
        player.setCrossfadeSampling(null)
        crossfadeJob = null
        originalSong?.let { player.setCurrentSong(it) }
        originalSong = null
        originalInstanceId = 0L
        video.updateVideoAudioRouting()
    }

    private fun abortCrossfade() {
        preloadToken = null
        preloadSong = null
        preloadResource = null
        player.cancelNext()
        resetCrossfade()
        if (pendingEof) {
            pendingEof = false
            scope.launch { onUnconsumedEof() }
        }
    }
}

// Minimum detector confidence on BOTH tracks before DJ mode will beatmatch; below it, a plain blend.
// Set from real playback: an internet-vs-detected BPM check confirmed the offline detector is already
// accurate across the 0.4-0.57 band it reports, where the confidence metric is conservative rather than
// wrong. The tempo nudge is clamped to +/-6% after octave folding, so engaging here stays gentle even on
// a borderline estimate; a plain blend still covers anything weaker.
private const val DJ_BEAT_CONFIDENCE = 0.4f

// DJ brain (Phase Cola): floor for a brain-chosen blend, so even a "hard cut" fades over a few hundred
// milliseconds and never clicks, while still reading as an abrupt cut to the ear.
private const val MIN_BRAIN_BLEND_MS = 400L

// DJ mode (Phase Fraseo): beats per snap unit for starting a beat-matched blend. One bar (4 beats) lands
// the fade on a downbeat so the mix begins musically instead of at an arbitrary instant.
private const val DJ_PHRASE_SNAP_BEATS = 4

// DJ mode (Phase Voz): how many of the DJ's most recent spoken lines to keep, so the brain can avoid
// repeating their wording or opening across the set.
private const val DJ_RECENT_LINES_MAX = 5

// Phase Voz: after this many transitions in a row without a line, the next one is forced to speak.
private const val DJ_MAX_SILENT_TRANSITIONS = 2

internal fun desktopRemainingOutputMs(
    positionMs: Long,
    durationMs: Long,
    speed: Float,
): Long = ((durationMs - positionMs).coerceAtLeast(0L) / speed).toLong()

internal class DesktopCrossfadeClock(
    private var lastPositionMs: Long,
    private val durationMs: Long,
) {
    private var elapsedMs = 0.0

    fun sample(
        positionMs: Long,
        speed: Float,
        playing: Boolean,
        ended: Boolean,
    ): Float {
        if (playing) elapsedMs += (positionMs - lastPositionMs).coerceAtLeast(0L) / speed.toDouble()
        lastPositionMs = positionMs
        return if (ended) 1f else (elapsedMs / durationMs).toFloat().coerceIn(0f, 1f)
    }
}
