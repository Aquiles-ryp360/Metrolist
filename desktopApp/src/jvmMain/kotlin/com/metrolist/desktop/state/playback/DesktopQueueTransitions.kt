package com.metrolist.desktop.state.playback

import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.playback.CrossfadeCurve
import com.metrolist.shared.playback.DjAiBpmOracle
import com.metrolist.shared.playback.DjAiCredentials
import com.metrolist.shared.playback.MusicPlayer
import com.metrolist.shared.playback.MusicQueue
import com.metrolist.shared.playback.TempoEstimate
import com.metrolist.shared.playback.beatmatchSpeed
import com.metrolist.shared.playback.corroboratedConfidence
import com.metrolist.shared.playback.djBassSwapGainsDb
import com.metrolist.shared.playback.djOutgoingHighPassHz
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
    private var originalResource: PlaybackResource? = null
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
    private var beatmatchJob: Job? = null
    private var appliedBeatmatchSpeed: Float? = null

    // DJ beatmatch (Phase 2, online second opinion): reuses the app's AI engine to corroborate BPM.
    private val djAiBpmOracle by lazy { DjAiBpmOracle(GlobalContext.get().get<LyricsTranslationClient>()) }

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
        appliedBeatmatchSpeed = null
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
                        player.setCurrentSong(song, resource)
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
        preloadInstanceId = instanceId
        preloadJob =
            scope.launch {
                val resource = withContext(Dispatchers.IO) { fetch(next) } ?: return@launch
                if (!allowed() || !hasCurrentTarget() || player.currentPlaybackInstanceId != instanceId) return@launch
                if (next.isPodcast && episodeResumePosition(next, resource.durationSeconds?.times(1000L) ?: 0L) > 0L) return@launch
                val context = currentCoroutineContext()
                val token =
                    withContext(Dispatchers.IO) {
                        player.prepareNextTrack(resource, instanceId, videoId, startPaused = true, shouldCommit = { context.isActive })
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
                if (!gapless && (Settings.shared.crossfadeEnabled || Settings.shared.djModeEnabled) && fadeDurationMs > 0L) {
                    crossfadeJob = launch { crossfade(next, resource, token, fadeDurationMs) }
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
                        // Online second opinion: when AI is configured, ask it each track's BPM and
                        // raise the offline confidence where they agree, so the beatmatch gate below
                        // can trust tracks the DSP measured correctly but scored conservatively.
                        Settings.shared.djAiCredentials()?.let { credentials ->
                            incomingTempo = incomingTempo?.corroborate(resource.videoId, next, credentials)
                            if (outgoingResource != null && outgoingSong != null) {
                                outgoingTempo = outgoingTempo?.corroborate(outgoingResource.videoId, outgoingSong, credentials)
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
        println(
            "[DJ-AI] ${song.title}: DSP=${bpm.toInt()}bpm conf ${(confidence * 100).toInt()}% | " +
                "AI=${aiBpm?.toInt() ?: "?"} -> conf ${(boosted * 100).toInt()}%",
        )
        return copy(confidence = boosted)
    }

    private suspend fun crossfade(
        next: SongItem,
        resource: PlaybackResource,
        token: MusicPlayer.PlaybackPreloadToken,
        fadeDurationMs: Long,
    ) {
        player.setCrossfadeSampling(fadeDurationMs)
        combine(player.currentPosition, player.duration, player.playbackSpeed, player.isPlaying) { position, duration, speed, playing ->
            playing && desktopRemainingOutputMs(position, duration, speed) <= fadeDurationMs
        }.first { it }
        if (!allowed() || !hasCurrentTarget() || preloadToken != token || !player.isPreloadedNextActive(token)) {
            player.setCrossfadeSampling(null)
            return
        }
        originalSong = player.currentSong.value
        originalResource = player.currentPlaybackResource.value
        originalInstanceId = player.currentPlaybackInstanceId
        isCrossfading = true
        player.isCrossfading = true
        video.stopVideo()
        player.setNextVolume(0f)
        appliedBeatmatchSpeed = null
        if (Settings.shared.djModeEnabled) {
            player.setTransitionLowGain(djBassSwapGainsDb(0f).first)
            player.setNextLowGain(djBassSwapGainsDb(0f).second)
            // Beatmatch only when both tracks have a confidently steady beat and close-enough tempos.
            val out = outgoingTempo
            val inc = incomingTempo
            if (out != null && inc != null && out.confidence >= DJ_BEAT_CONFIDENCE && inc.confidence >= DJ_BEAT_CONFIDENCE) {
                val speed = beatmatchSpeed(out.bpm, inc.bpm)
                if (speed != null) {
                    player.setNextPlaybackSpeed(speed)
                    appliedBeatmatchSpeed = speed
                    println("[DJ-MATCH] outgoing=${out.bpm.toInt()} incoming=${inc.bpm.toInt()} -> incoming speed ${"%.3f".format(speed)}")
                }
            }
        }
        if (!player.startNextPlayback(token)) {
            abortCrossfade()
            return
        }
        val startPosition = player.currentPosition.value
        val clock = DesktopCrossfadeClock(startPosition, fadeDurationMs)
        var progress = 0f
        while (progress < 1f) {
            if (!allowed() || !hasCurrentTarget() || !player.isPreloadedNextActive(token) || player.nextPlayerFailed) {
                abortCrossfade()
                return
            }
            val sampledPosition = player.currentPosition.value
            val sampledPlaying = player.isPlaying.value
            progress = maxOf(progress, clock.sample(sampledPosition, player.playbackSpeed.value, sampledPlaying, pendingEof))
            if (sampledPlaying || pendingEof) {
                val curve = if (Settings.shared.djModeEnabled) CrossfadeCurve.EQUAL_POWER else CrossfadeCurve.SMOOTH
                val (outgoingGain, incomingGain) = playbackCrossfadeGains(progress, curve)
                player.setTransitionVolume(outgoingGain * 100f)
                player.setNextVolume(incomingGain * 100f)
                if (Settings.shared.djModeEnabled) {
                    val (outLowDb, inLowDb) = djBassSwapGainsDb(progress)
                    player.setTransitionLowGain(outLowDb)
                    player.setNextLowGain(inLowDb)
                    player.setTransitionHighPass(djOutgoingHighPassHz(progress))
                }
            }
            if (progress < 1f) {
                combine(
                    player.currentPosition,
                    player.isPlaying,
                    player.playbackStateChanges,
                    pendingEofState,
                ) { position, playing, _, eof ->
                    position != sampledPosition || playing != sampledPlaying || eof || player.nextPlayerFailed
                }.first { it }
            }
        }
        val promoted =
            player.swapToNext(
                token,
                resource,
                startPlaying = pendingEof || player.wantsPlayback,
                beforeResume = {
                    queue.getNext()
                    player.setCurrentSong(next, resource)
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
        isCrossfading = false
        player.isCrossfading = false
        originalSong = null
        originalResource = null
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
        isCrossfading = false
        player.isCrossfading = false
        player.setTransitionLowGain(0f)
        player.setNextLowGain(0f)
        player.setTransitionHighPass(0f)
        player.setCrossfadeSampling(null)
        crossfadeJob = null
        originalSong?.let { player.setCurrentSong(it, originalResource) }
        originalSong = null
        originalResource = null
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
private const val DJ_BEAT_CONFIDENCE = 0.5f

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
