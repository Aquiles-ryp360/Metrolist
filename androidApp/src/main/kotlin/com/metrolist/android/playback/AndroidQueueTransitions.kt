package com.metrolist.android.playback

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.Player
import com.metrolist.android.deviceconnect.AndroidDeviceConnect
import com.metrolist.android.listentogether.AndroidListenTogetherManager
import com.metrolist.innertubex.extraction.strategy.PlaybackClientCatalog
import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import com.metrolist.shared.api.musicvideo.MusicVideoResolver
import com.metrolist.shared.api.voice.DjVoice
import com.metrolist.shared.api.voice.DjVoiceAnnouncer
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.canSwitchToAudioTrack
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.model.isVideoSong
import com.metrolist.shared.playback.ACAPELLA_PREROLL_MS
import com.metrolist.shared.playback.DJ_PREROLL_MS
import com.metrolist.shared.playback.DJ_VOICE_ALONE_STYLE
import com.metrolist.shared.playback.DjAcapellaTest
import com.metrolist.shared.playback.DjAiCredentials
import com.metrolist.shared.playback.DjAiSetOracle
import com.metrolist.shared.playback.DjCandidate
import com.metrolist.shared.playback.DjDiagnostics
import com.metrolist.shared.playback.DjEffect
import com.metrolist.shared.playback.DjMixMode
import com.metrolist.shared.playback.DjMixOptions
import com.metrolist.shared.playback.DjMixPlan
import com.metrolist.shared.playback.DjNarration
import com.metrolist.shared.playback.DjTimedMix
import com.metrolist.shared.playback.DjTrackAnalysis
import com.metrolist.shared.playback.DjTrackHands
import com.metrolist.shared.playback.KeyEstimate
import com.metrolist.shared.playback.MixingPair
import com.metrolist.shared.playback.MixingTransitionChanges
import com.metrolist.shared.playback.PLAYBACK_FORWARD_PRE_CACHE_COUNT
import com.metrolist.shared.playback.PLAYBACK_PRE_CACHE_DELAY_MS
import com.metrolist.shared.playback.PlaybackCrossfadeController
import com.metrolist.shared.playback.PlaybackCrossfadeSkip
import com.metrolist.shared.playback.SleepTimerController
import com.metrolist.shared.playback.TempoEstimate
import com.metrolist.shared.playback.analyzeDjTrack
import com.metrolist.shared.playback.audioQualityOf
import com.metrolist.shared.playback.automix.AUTOMIX_ARM_LEAD_MS
import com.metrolist.shared.playback.automix.Automix
import com.metrolist.shared.playback.automix.AutomixTransition
import com.metrolist.shared.playback.beatAlignDelayMs
import com.metrolist.shared.playback.beatmatchSpeed
import com.metrolist.shared.playback.camelotCompatible
import com.metrolist.shared.playback.djBassSwapGainsDb
import com.metrolist.shared.playback.djMixOptions
import com.metrolist.shared.playback.djOutgoingHighPassHz
import com.metrolist.shared.playback.djSyncNudge
import com.metrolist.shared.playback.ffmpeg.DirectPlaybackCache
import com.metrolist.shared.playback.incomingSwap
import com.metrolist.shared.playback.isMixingTransition
import com.metrolist.shared.playback.layeredBlend
import com.metrolist.shared.playback.mixCompatibility
import com.metrolist.shared.playback.normalizationGain
import com.metrolist.shared.playback.outgoingSwap
import com.metrolist.shared.playback.playbackCrossfadeDurationMs
import com.metrolist.shared.playback.playbackCrossfadeGains
import com.metrolist.shared.playback.playbackCrossfadeProgress
import com.metrolist.shared.playback.songsShareAlbum
import com.metrolist.shared.repository.LyricsRepository
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.settings.MixedPlaylists
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTube
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.context.GlobalContext
import timber.log.Timber
import java.io.File
import java.time.LocalDateTime
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

// The coordinator and ExoPlayer must agree on when to use the playlist path instead of ordinary crossfade.
internal fun AndroidPlaybackPlayer.isMixingPair(
    outgoing: SongItem?,
    incoming: SongItem,
): Boolean =
    Automix.isSupported && isMixingTransition(mixingOrigin, isShuffleEnabled, outgoing, incoming) &&
        !AndroidListenTogetherManager.playbackRequired.value && AndroidListenTogetherManager.currentManager?.isInRoom?.value != true

/** Whether [song] can be one side of a blend. */
internal fun AndroidPlaybackPlayer.isMixing(song: SongItem): Boolean = isMixingPair(song, song)

internal class AndroidQueueTransitions(
    private val context: Context,
    private val player: AndroidPlaybackPlayer,
    private val scope: CoroutineScope,
    private val audioCacheManager: AudioCacheManager,
    private val musicVideoResolver: MusicVideoResolver,
    private val queue: AndroidQueueCoordinator,
    private val isCasting: () -> Boolean,
    private val fetchPlaybackResource: suspend (SongItem, Boolean, Boolean) -> PlaybackResource?,
    private val onPreloadFailure: suspend (PlaybackResource, SongItem, Boolean, Throwable) -> Unit,
    private val onAdvance: suspend () -> Unit,
    /** A mixed playlist's saved transition and stored analyses for a pair. */
    private val mixingPair: suspend (
        playlistId: String,
        from: SongItem,
        to: SongItem,
    ) -> MixingPair? = { _, _, _ -> null },
    private val episodeResumePosition: suspend (SongItem, Long) -> Long,
) {
    companion object {
        private const val TAG = "MusicService"
        private const val NEXT_RENDER_WAIT_TIMEOUT_MS = 5_000L
        private const val AUTOMIX_TAG = "Automix"
        private const val NEXT_TRACK_PRELOAD_MAX_ATTEMPTS = 3
        private const val NEXT_TRACK_PRELOAD_RETRY_DELAY_MS = 5_000L

        // DJ beatmatch: a steady beat must be found in both tracks before the incoming is sped up or
        // slowed to match; the window is read near the outgoing end and the incoming start.
        private const val DJ_BEAT_CONFIDENCE = 0.5f
        private const val DJ_ANALYSIS_WINDOW_MS = 45_000L
        private const val DJ_ANALYSIS_CACHE_MAX = 48

        // In test mode the mix happens inside this early stretch of the song instead of at its end.
        private const val DJ_TEST_WINDOW_START_MS = 12_000L
        private const val DJ_TEST_WINDOW_MS = 65_000L

        // Each step restarts the time stretch, so there are only as many as it takes for none to be noticed.
        private const val DJ_GLIDE_TOTAL_MS = 3_000L
        private const val DJ_GLIDE_STEPS = 10

        // Timed mixes (drop, mashup): how long before the muted run-up the next track is moved to its place, how far it
        // may be from the beat when it becomes audible, and how long its output takes to play what was already queued.
        private const val DJ_MIX_SETUP_MS = 6_000.0
        private const val DJ_MIX_READY_TIMEOUT_MS = 5_000L
        private const val DJ_MIX_RENDER_TIMEOUT_MS = 1_500L
        private const val DJ_MAX_FLAM_MS = 30.0
        private const val DJ_OUTPUT_SETTLE_MS = 600L
        private const val DJ_SYNC_SAMPLES = 15
        private const val DJ_MAX_START_LATENCY_MS = 900.0

        // An acapella: how long before its first word the voice must be in place, how far off the beat it may be, and the
        // shortest phrase worth waiting for the server for.
        private const val DJ_STEM_LEAD_MS = 1_200.0
        private const val DJ_MAX_VOICE_ERROR_MS = 60.0
        private const val DJ_MIN_PHRASE_MS = 9_000.0
        private const val ACAPELLA_LEAD_MS = ACAPELLA_PREROLL_MS + DJ_MIX_SETUP_MS + 1_000.0

        // Who picks a timed mix: the AI, or without its answer a one-in-three chance on pairs that surely fit. Never two
        // transitions in a row, so they stay a surprise.
        private const val DJ_SURPRISE_CHANCE = 1f / 3
        private const val DJ_RECENT_MODES_MAX = 6
        private const val DJ_AI_PLAN_TIMEOUT_MS = 30_000L

        // How long the transition will wait for the preload-time phase measurement before giving up on the
        // beatmatch and downbeat alignment, so a slow probe never stalls the blend.
        private const val DJ_ALIGN_WAIT_TIMEOUT_MS = 1_500L

        // DJ set ordering (Phase A5 / C1): how many upcoming tracks the brain may consider, how many of them
        // it may decode to measure a real BPM per transition, and how close two
        // tempos must fold to count as a beatmatchable pair worth reordering the queue for.
        private const val DJ_NEXT_CANDIDATE_WINDOW = 8
        private const val DJ_NEXT_ANALYZE_MAX = 2
        private const val DJ_TEMPO_MIX_TOLERANCE = 0.06f

        // Smart cut (Phase C3): the brain may end the outgoing track before its natural end, like a real DJ
        // dropping the next tune on a phrase. Never cut before this much has played, so the intro is kept.
        private const val DJ_MIN_CUT_POSITION_MS = 45_000L

        // Smart cut test window: in test mode the brain's cut point is pulled into [25s, 40s] so the brain-driven
        // early cut fires soon and is clearly audible, instead of waiting for the real-mode point late in the song.
        private const val DJ_TEST_CUT_MIN_MS = 25_000L
        private const val DJ_TEST_CUT_MAX_MS = 40_000L

        // DJ mode (Phase Voz): how many recent lines and titles the announcer gets, to vary its wording and
        // match the set's vibe.
        private const val DJ_RECENT_LINES_MAX = 6
        private const val DJ_RECENT_TITLES_MAX = 8
        private const val DJ_RECENT_VOICES_MAX = 4

        // Phase Voz: after this many transitions in a row without a line, the next one is forced to speak,
        // so the voice comes back at least every (DJ_MAX_SILENT_TRANSITIONS + 1) tracks.
        private const val DJ_MAX_SILENT_TRANSITIONS = 2

        // Diagnostics: start logging the blend decision this long before the blend window opens.
        private const val DJ_LOG_APPROACH_LEAD_MS = 10_000L

        // DJ mode (Phase Voz): how much of the incoming song's lyrics to hand the announcer as theme context,
        // and the pattern that strips LRC timing/metadata tags like [00:12.34] or [ar:...] to plain words.
        private const val DJ_LYRICS_EXCERPT_LINES = 6
        private const val DJ_LYRICS_EXCERPT_CHARS = 320
        private val DJ_URL = Regex("https?://\\S+")
        private val DJ_LRC_TAG = Regex("\\[[^\\]]*]")

        // DJ bass swap / filter-out strength on Android. The headphone/earbud output here benefits from a
        // deeper low-shelf cut and a higher, earlier high-pass sweep than the desktop defaults, so the bass
        // hand-off and the "lifting away" of the outgoing track are clearly audible, not just the volume fade.
        private const val DJ_BASS_SWAP_CUT_DB = 30f
        private const val DJ_FILTER_OUT_MAX_HZ = 900f
        private const val DJ_FILTER_OUT_START = 0.45f
    }

    private data class ForwardPreCacheKey(
        val sessionId: Long,
        val instanceId: Long,
        val upcomingIds: List<String>,
        val cacheSize: Int,
        val clientMode: String,
        val audioQuality: String,
    )

    private data class ForwardPreCacheSettings(
        val cacheSize: Int,
        val clientMode: String,
        val audioQuality: String,
    )

    private var nextTrackPreloadJob: Job? = null
    private var nextTrackPreloadToken: AndroidPlaybackPlayer.PlaybackPreloadToken? = null
    private val nextTrackPreloadResourceState = MutableStateFlow<PlaybackResource?>(null)
    private var nextTrackPreloadResource: PlaybackResource?
        get() = nextTrackPreloadResourceState.value
        set(value) {
            nextTrackPreloadResourceState.value = value
        }
    private var nextTrackPreloadSong: SongItem? = null
    private var nextTrackPreloadSourceSong: SongItem? = null
    private var nextTrackPreloadExpectedInstanceId = 0L
    private var nextTrackPreloadAudioQuality: String? = null
    private var nextTrackPreloadAttempt: NextTrackPreloadAttempt? = null

    /** An attempt whose blend went wrong mid-swap, so preparing it again keeps to the plain preload. */
    private var plainOnlyAttempt: NextTrackPreloadAttempt? = null
    private var lostPreload: NextTrackPreloadAttempt? = null
    private var lostPreloadCount = 0
    private val nextTrackPreloadInvalidation = MutableStateFlow(0L)
    private var crossfadeJob: Job? = null
    private var djBeatmatchJob: Job? = null
    private var djAppliedBeatmatchSpeed: Float? = null

    // DJ beat alignment (Phase A4): the outgoing track near the transition and the incoming track at its start,
    // measured once off the critical path during preload and reused by the timed mixes, the beatmatch and the
    // beat alignment, so none re-decodes the audio.
    private var djPhaseJob: Job? = null
    private var djOutgoingAnalysis: DjTrackAnalysis? = null
    private var djIncomingAnalysis: DjTrackAnalysis? = null

    private val djOutgoingEndPhase: TempoEstimate? get() = djOutgoingAnalysis?.tempo
    private val djIncomingStartPhase: TempoEstimate? get() = djIncomingAnalysis?.tempo

    // What became of each measurement, so a transition without a tempo can say why.
    private var djOutgoingNote = "not started"
    private var djIncomingNote = "not started"
    private val djAnalyses = LinkedHashMap<String, DjTrackAnalysis>()

    // The timed mix planned for the next transition, and the job that waits for its moment. The start latency is what
    // the last mixes measured between starting the next track and hearing it, so each one starts closer to the beat.
    private var djTimedMix: DjTimedMix? = null

    // An acapella needs both songs separated by the user's server. The stems belong to [djTimedMix] or the mix that runs.
    private var djMixStems: DjMixStems? = null
    private var djSeparating = false
    private var djTimedMixJob: Job? = null
    private val djRecentModes = ArrayDeque<DjMixMode>()
    private var djStartLatencyMs = 150.0
    private var djNextTrackMoved = false
    private var djRunUpStarted = false

    // DJ brain (Phase A5): the AI oracle reused from commonMain, the plan the brain hands down for the next transition.
    private val djAiSetOracle by lazy { DjAiSetOracle(GlobalContext.get().get<LyricsTranslationClient>()) }
    private val djLyricsRepository by lazy { GlobalContext.get().getOrNull<LyricsRepository>() }

    // Only one MediaCodec probe decodes at a time: several at once contend for the hardware opus decoder and
    // stall the audio path (and, through binder, the UI). Serializing them keeps the probing off the hot path.
    private val djProbeMutex = Mutex()
    private var djTransitionPlan: DjMixPlan? = null
    private val djStemSeparator by lazy { DjStemSeparator(context, GlobalContext.get().get(), djProbeMutex) }
    private val djAcapellaPlanner by lazy {
        DjAcapellaPlanner(
            scope = scope,
            separator = djStemSeparator,
            store = DjAcapellaStore(context),
            oracle = { djAiSetOracle },
            lyrics = { djLyricsRepository },
            credentials = { Settings.shared.djAiCredentials() },
            queue = { player.queueState.value.let { state -> state.entries.drop(state.currentIndex.coerceAtLeast(0)).map { it.song } } },
            isPlaying = { player.isPlaying.value },
            fetch = { fetchPlaybackResource(it, false, false) },
            analyze = { resource, startMs, windowMs -> analyzeTrack(resource, startMs, windowMs) },
            open = { MediaCodecPcmProbe.open(context, it, GlobalYouTube.client) },
        )
    }

    // DJ mode (Phase Voz): the announcer (null when the platform has none), the account's voices cached once,
    // the line planned for the next transition, and a short memory of the last voice and lines so the brain
    // varies both across the set.
    private val djVoiceAnnouncer by lazy { GlobalContext.get().getOrNull<DjVoiceAnnouncer>() }
    private var djVoices: List<DjVoice> = emptyList()
    private var djNarration: DjNarration? = null

    // The incoming track the current line was written for, so a line that is not ready in time (or belongs to
    // a different transition) is skipped rather than spoken over the wrong track. And a guard so only one line
    // speaks at a time — never a second voice over the first.
    private var djNarrationSongId: String? = null
    private var djVoiceSpeaking = false

    // Phase Voz: transitions in a row that went by without the announcer speaking.
    private var djSilentTransitions = 0

    // Phase Voz: the AI is asked once per upcoming song. Its answer (a line, or silence when it declined or
    // failed) is kept for the session and reused when the song comes up again, until the song has actually
    // played; then a coin decides between the kept line and a fresh one. Requests already sent run to the end
    // even if the queue changes, so their answer is not paid for twice.
    private data class DjLineOutcome(
        val narration: DjNarration?,
        val forPlay: Int,
    )

    private val djLineOutcomes = HashMap<String, DjLineOutcome>()
    private val djLineRequests = HashMap<String, Job>()
    private val djPlayCounts = HashMap<String, Int>()
    private var djNarrationTargetId: String? = null
    private var djLastVoiceId: String? = null
    private val djRecentLines = ArrayDeque<String>()
    private val djRecentVoiceIds = ArrayDeque<String>()
    var isCrossfading = false
        private set
    private val crossfadeCompletionGuard = CrossfadeCompletionGuard()
    private val crossfadeController = PlaybackCrossfadeController<SongItem>()
    private var crossfadeFramesActive = false
    private var crossfadeSkip: PlaybackCrossfadeSkip? = null
    val crossfadeState: StateFlow<AndroidCrossfadeState?> = crossfadeController.state
    private var armedAutomix: ArmedAutomix? = null

    val unclippedDurationMs: Long get() = armedAutomix?.originalDurationMs ?: player.duration.value
    val hasStartedMix: Boolean
        get() =
            armedAutomix?.let {
                player.isPreloadedPlaybackActive(it.token) && player.getRealtimePositionMs() >= it.transition.fadeStartMs
            } == true

    private val queuePreCacheScheduler = QueuePreCacheScheduler(scope)
    private val deferredSabrCacheSongs = linkedMapOf<String, SongItem>()
    private val pendingAutomaticCacheSongs = linkedMapOf<String, SongItem>()
    private val cacheRetryPolicy = CacheRetryPolicy(SystemClock::elapsedRealtime)
    private var cacheQueueSessionId: Long? = null
    private var preCacheJob: Job? = null

    private var sleepTimer: SleepTimerController? = null

    fun observe(sleepTimer: SleepTimerController) {
        this.sleepTimer = sleepTimer
        player.consumePreloadedNext = {
            // Before the mix starts, a skip plays the next song from its beginning rather than where the mix leaves it.
            val automix = armedAutomix
            if (automix != null && player.getRealtimePositionMs() < automix.transition.fadeStartMs) {
                false
            } else {
                consumePreloadedNext(player.currentPlaybackInstanceId)
            }
        }
        player.skipDuringCrossfade = ::finishCrossfadeForSkip

        scope.launch {
            // Phase Voz: count each time a song actually starts, so a kept line is only questioned after a replay.
            player.currentSong
                .map { it?.id }
                .distinctUntilChanged()
                .collect { songId ->
                    if (songId != null && Settings.shared.djModeEnabled) djPlayCounts[songId] = (djPlayCounts[songId] ?: 0) + 1
                }
        }

        scope.launch {
            // DJ set ordering (Phase A5 / C1): when a new track starts, measure its tempo and reorder the
            // upcoming queue so the next track mixes well, giving the beatmatch and downbeat alignment a
            // compatible pair to work with instead of a random draw. collectLatest cancels the probing when
            // the track changes first, so it never blocks playback.
            combine(player.currentPlaybackResource, player.currentSong) { resource, song -> resource to song }
                .distinctUntilChanged()
                .collectLatest { (resource, song) ->
                    if (!Settings.shared.djModeEnabled || resource == null) return@collectLatest
                    // A mixed playlist plays in the order its transitions were made for.
                    if (player.mixingOrigin?.let(MixedPlaylists::isMixed) == true) return@collectLatest
                    if (Settings.shared.djStemsEnabled) {
                        djAcapellaPlanner.restore()
                        djAcapellaPlanner.songStarted(queue.queueSessionId, test = forcedAcapella())
                        if (placePlannedSongs()) return@collectLatest
                    }
                    orderUpcomingSet(resource, song)
                }
        }

        scope.launch {
            snapshotFlow { forcedMixStyle() }.distinctUntilChanged().drop(1).collect { style ->
                if (!Settings.shared.djModeEnabled || !Settings.shared.djStemsEnabled) return@collect
                DjDiagnostics.log { "forced mix style is now ${style?.ifEmpty { "off" }}" }
                djAcapellaPlanner.testChanged(forcedAcapella())
            }
        }

        scope.launch {
            nextTrackPreloadTriggers(
                playbackPosition = player.currentPosition,
                currentMediaItemIndex = player.currentMediaItemIndex,
                songQueue = player.songQueue,
                repeatMode = queue.repeatMode,
                invalidation = nextTrackPreloadInvalidation,
                currentPlaybackInstanceId = { player.currentPlaybackInstanceId },
                hasMore = { queue.playlistPage?.hasMore == true },
                stopAfterCurrentSong = { sleepTimer.isStopAfterCurrentSong },
                isPreloadedTargetActive = { instanceId, nextVideoId ->
                    val token = nextTrackPreloadToken
                    token != null && token.queueSongId == nextVideoId &&
                        nextTrackPreloadExpectedInstanceId == instanceId &&
                        player.isPreloadedPlaybackActive(token)
                },
            ).collectLatest { trigger ->
                val attempt = nextTrackPreloadAttempt
                if (!isCrossfading && attempt != null &&
                    (attempt.currentPlaybackInstanceId != trigger.currentPlaybackInstanceId || attempt.nextVideoId != trigger.nextVideoId)
                ) {
                    cancelNextTrackPreload()
                } else if (trigger.shouldPreload && trigger.nextVideoId != null) {
                    if (!trigger.hasValidPreload) {
                        while (isCrossfading) delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                        // A lost blend is prepared again. A lost plain preload gets a bounded number of retries.
                        nextTrackPreloadToken?.let { token ->
                            if (player.isPreloadedPlaybackActive(token)) return@collectLatest
                            val lostMix = armedAutomix != null
                            cancelNextTrackPreload(resetAttempt = lostMix, reason = "the preload was lost")
                            if (!lostMix && allowLostPreloadRetry(trigger)) delay(NEXT_TRACK_PRELOAD_RETRY_DELAY_MS.milliseconds)
                        }
                        delay(NEXT_TRACK_PRELOAD_SETTLE_DELAY_MS.milliseconds)
                        scheduleNextTrackPreload(trigger)
                    }
                } else if (nextTrackPreloadToken != null || nextTrackPreloadJob?.isActive == true) {
                    // A restart of the same song can make a late blend playable again.
                    val keepMix =
                        nextTrackPreloadSourceSong?.let { isMixing(player.currentSong.value, it) } == true &&
                            (trigger.hasValidPreload || nextTrackPreloadJob?.isActive == true) &&
                            shouldPreloadNextTrack(
                                Long.MAX_VALUE,
                                trigger.nextVideoId,
                                queue.repeatMode.value,
                                sleepTimer.isStopAfterCurrentSong,
                            )
                    if (!keepMix) cancelNextTrackPreload()
                }
            }
        }

        scope.launch {
            combine(
                player.currentPosition,
                player.duration,
                player.isPlaying,
            ) { position, duration, isPlaying ->
                Triple(position, duration, isPlaying)
            }.collect { (position, duration, isPlaying) ->
                armedAutomix?.let { automix ->
                    val transition = automix.transition
                    if (!player.isPreloadedPlaybackActive(automix.token)) {
                        cancelNextTrackPreload(reason = "the player dropped the splice")
                    } else if (position >= transition.fadeStartMs) {
                        if (crossfadeController.state.value == null) {
                            crossfadeController.start(automix.nextSong, player.currentSong.value, isMix = true)
                        }
                        crossfadeController.update(transition.progressAt(position))
                    } else {
                        crossfadeController.cancel()
                    }
                    return@collect
                }
                val songs = player.songQueue.value
                val next =
                    nextQueuedIndex(
                        songs.size,
                        player.currentMediaItemIndex.value,
                        queue.repeatMode.value,
                        queue.playlistPage?.hasMore == true,
                    )?.let(songs::getOrNull)
                        ?: return@collect
                val current = player.currentSong.value
                val isGapless =
                    Settings.shared.crossfadeGapless && songsShareAlbum(current, next)
                val mixing = isMixing(current, next)
                // DJ mode drives its own equal-power blend even when the plain crossfade is off,
                // and uses its own, typically longer, blend length. A mixed playlist has its own transitions.
                val djMode = Settings.shared.djModeEnabled && !mixing
                val blendActive = Settings.shared.crossfadeEnabled || djMode
                val blendDurationSeconds = if (djMode) Settings.shared.djBlendDuration else Settings.shared.crossfadeDuration
                val crossfadeDurationMs =
                    playbackCrossfadeDurationMs(
                        enabled = blendActive,
                        preserveSameAlbumGapless = Settings.shared.crossfadeGapless,
                        sameAlbum = isGapless,
                        configuredDurationMs = (blendDurationSeconds * 1_000f).toLong().coerceAtLeast(1_000L),
                        outgoingDurationMs = duration,
                        incomingDurationMs = next.duration?.takeIf { it > 0L }?.times(1_000L) ?: duration,
                    )
                if (djMode && duration > 0L && duration - position in 1L..(crossfadeDurationMs + DJ_LOG_APPROACH_LEAD_MS)) {
                    logDjApproach(current?.id, crossfadeDurationMs, isPlaying, isGapless, sleepTimer.isStopAfterCurrentSong)
                }
                // A planned timed mix has its own clock; the plain blend is only for when there is none.
                if (djMode && djTimedMix != null) return@collect
                if (
                    shouldStartAndroidCrossfade(
                        playbackPositionMs = position,
                        durationMs = duration,
                        crossfadeDurationMs = crossfadeDurationMs,
                        isPlaying = isPlaying,
                        crossfadeEnabled = blendActive && !mixing,
                        // A new fade waits for the previous outgoing tail so it is not cut off.
                        isCrossfading = isCrossfading || player.fadingOutSongId.value != null,
                        repeatMode = queue.repeatMode.value,
                        isGapless = isGapless,
                        stopAfterCurrentSong = sleepTimer.isStopAfterCurrentSong,
                    )
                ) {
                    startAndroidCrossfade()
                } else if (djMode && !isCrossfading && djTransitionPlan?.cutEarly == true) {
                    // Smart cut (Phase C3): the brain planned to end the outgoing track early, like a real DJ
                    // dropping the next tune before the current one fades out.
                    maybeSmartCut(
                        position = position,
                        duration = duration,
                        crossfadeDurationMs = crossfadeDurationMs,
                        isPlaying = isPlaying,
                        isGapless = isGapless,
                        stopAfterCurrentSong = sleepTimer.isStopAfterCurrentSong,
                    )
                }
            }
        }

        scope.launch {
            combine(
                player.currentMediaItemIndex,
                player.songQueue,
                player.currentPlaybackResource,
                player.playbackStateFlow,
                nextTrackPreloadResourceState,
            ) { currentIndex, queue, resource, playbackState, preloaded ->
                val currentSongId = queue.getOrNull(currentIndex)?.id
                listOf(resource?.videoId, currentSongId, playbackState, preloaded?.videoId)
            }.combine(queue.repeatMode) { targets, repeat -> targets to repeat }
                .distinctUntilChanged()
                .collect { scheduleQueuePreCache(queue.queueSessionId) }
        }

        scope.launch {
            var previousFadingOutSongId: String? = null
            player.fadingOutSongId.collect { songId ->
                if (songId == null && previousFadingOutSongId != null) scheduleQueuePreCache(queue.queueSessionId)
                previousFadingOutSongId = songId
            }
        }

        scope.launch {
            combine(player.isPlaying, player.currentSong) { playing, song -> playing to song }
                .distinctUntilChanged()
                .collect { (playing, _) -> if (playing) scheduleQueuePreCache(queue.queueSessionId) }
        }

        scope.launch {
            snapshotFlow {
                listOf(
                    Settings.shared.videoViewerVisible,
                    Settings.shared.crossfadeEnabled || Settings.shared.djModeEnabled,
                    Settings.shared.crossfadeGapless,
                )
            }.distinctUntilChanged()
                .collect { cancelNextTrackPreload(reason = "a playback setting changed") }
        }

        scope.launch {
            combine(
                snapshotFlow { player.mixingOrigin?.let(MixedPlaylists::isMixed) == true },
                player.shuffleEnabled,
                AndroidListenTogetherManager.playbackRequired,
            ) { mixed, shuffled, room -> mixed to (mixed && !shuffled && !room) }
                .distinctUntilChanged()
                .drop(1)
                .collect { (_, eligible) ->
                    if (isCrossfading) return@collect
                    // The player cancels a changed occurrence. Let an unchanged audible pair finish.
                    if (hasStartedMix && !AndroidListenTogetherManager.playbackRequired.value) return@collect
                    val gapless =
                        !(Settings.shared.crossfadeEnabled || Settings.shared.djModeEnabled) ||
                            (Settings.shared.crossfadeGapless && songsShareAlbum(player.currentSong.value, nextTrackPreloadSourceSong))
                    if (!eligible && gapless && armedAutomix == null &&
                        nextTrackPreloadToken?.let(player::isPreloadedPlaybackActive) == true
                    ) {
                        // Stop the render but keep the ordinary source already queued at zero.
                        nextTrackPreloadJob?.cancel()
                        nextTrackPreloadJob = null
                    } else {
                        cancelNextTrackPreload(reason = "Mix eligibility changed")
                    }
                }
        }

        scope.launch {
            snapshotFlow { Settings.shared.maxSongCacheSize }
                .distinctUntilChanged()
                .collect { cacheSize ->
                    // Captures that fit the new limit stay, so the song that plays still fills and reaches the cache.
                    withContext(Dispatchers.IO) {
                        if (cacheSize == 0) {
                            DirectPlaybackCache.clear()
                        } else {
                            DirectPlaybackCache.retainWithin(playbackCaptureBudgetBytes(cacheSize))
                        }
                    }
                    audioCacheManager.sabrPlaybackCache.clear()
                    if (cacheSize == 0) {
                        preCacheJob?.cancel()
                        preCacheJob = null
                        deferredSabrCacheSongs.clear()
                        pendingAutomaticCacheSongs.clear()
                        cancelSongCache()
                    } else {
                        scheduleQueuePreCache(queue.queueSessionId)
                    }
                }
        }

        // Pre-cache up to two upcoming audio tracks independently of renderer preload, including repeat-all wraps and queue moves.
        scope.launch {
            combine(
                combine(player.currentPosition, player.isPlaying) { pos, playing -> playing && pos >= PLAYBACK_PRE_CACHE_DELAY_MS },
                player.currentMediaItemIndex,
                player.songQueue,
                queue.repeatMode,
                PlaybackNetworkStateStore.state.map { it.connected },
            ) { reached, currentIndex, songs, repeatMode, connected ->
                val upcomingIds =
                    if (!reached || !connected) {
                        emptyList()
                    } else {
                        upcomingPreCacheSongs(
                            queue = songs,
                            currentIndex = currentIndex,
                            repeatMode = repeatMode,
                            hasMore = queue.playlistPage?.hasMore == true,
                            maxCount = PLAYBACK_FORWARD_PRE_CACHE_COUNT,
                        ).map { it.id }
                    }
                ForwardPreCacheKey(
                    sessionId = queue.queueSessionId,
                    instanceId = player.currentPlaybackInstanceId,
                    upcomingIds = upcomingIds,
                    cacheSize = Settings.shared.maxSongCacheSize,
                    clientMode = Settings.shared.devtoolsPlaybackClient,
                    audioQuality = Settings.shared.audioQuality,
                )
            }.combine(
                snapshotFlow {
                    ForwardPreCacheSettings(
                        cacheSize = Settings.shared.maxSongCacheSize,
                        clientMode = Settings.shared.devtoolsPlaybackClient,
                        audioQuality = Settings.shared.audioQuality,
                    )
                },
            ) { key, settings ->
                key.copy(
                    cacheSize = settings.cacheSize,
                    clientMode = settings.clientMode,
                    audioQuality = settings.audioQuality,
                )
            }.distinctUntilChanged()
                .collect { key ->
                    if (key.upcomingIds.isEmpty()) {
                        preCacheJob?.cancel()
                        preCacheJob = null
                    } else {
                        scheduleForwardPreCache(key.sessionId, key.instanceId, nextTrackPreloadResource, key.audioQuality)
                    }
                }
        }

        // Fetches the rest of the current stream once playback passes 1/3 of the song, so skipped tracks are not cached needlessly.
        scope.launch {
            combine(
                player.currentPlaybackResource,
                PlaybackNetworkStateStore.state.map { it.connected },
            ) { resource, connected -> cacheableAudioResource(resource)?.takeIf { connected && it.isDirectFile } }
                .distinctUntilChanged()
                .collectLatest { resource ->
                    if (resource == null) return@collectLatest
                    combine(
                        player.isPlaying,
                        player.currentPosition,
                        player.duration,
                    ) { isPlaying, positionMs, durationMs ->
                        val thresholdMs =
                            if (durationMs > 0L) {
                                durationMs / 3L
                            } else {
                                (Settings.shared.historyDuration * 1_000L).toLong()
                            }
                        isPlaying && positionMs >= thresholdMs
                    }.first { it }
                    withContext(Dispatchers.IO) { DirectPlaybackCache.complete(resource) }
                }
        }
    }

    /** Allows a bounded number of new attempts after the player dropped a prepared track, for example when its stream failed. */
    private fun allowLostPreloadRetry(trigger: NextTrackPreloadTrigger): Boolean {
        val lost = nextTrackPreloadAttempt ?: return false
        // Another song or playback instance gets its own attempt.
        if (lost.currentPlaybackInstanceId != trigger.currentPlaybackInstanceId || lost.nextVideoId != trigger.nextVideoId) return false
        lostPreloadCount = if (lostPreload == lost) lostPreloadCount + 1 else 1
        lostPreload = lost
        if (lostPreloadCount > NEXT_TRACK_PRELOAD_MAX_ATTEMPTS) return false
        nextTrackPreloadAttempt = null
        return true
    }

    fun scheduleNextTrackPreload(trigger: NextTrackPreloadTrigger) {
        if (trigger.invalidationGeneration != nextTrackPreloadInvalidation.value) return
        if (isCasting() && player.mixingOrigin?.let(MixedPlaylists::isMixed) == true) return
        if (AndroidDeviceConnect.manager.remote.isFollowing || AndroidListenTogetherManager.isGuestPlaybackLocked) return
        val nextVideoId = trigger.nextVideoId ?: return
        val preloadToken = nextTrackPreloadToken
        if (
            preloadToken?.queueSongId == trigger.nextVideoId &&
            nextTrackPreloadExpectedInstanceId == trigger.currentPlaybackInstanceId &&
            player.isPreloadedPlaybackActive(preloadToken)
        ) {
            return
        }
        val sessionId = queue.queueSessionId
        val currentVideoId =
            player.currentPlaybackResource.value?.videoId ?: run {
                return
            }
        val nextSong =
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.takeIf { it.id == trigger.nextVideoId } ?: return
        if (SoundProof.matches(nextSong)) return
        val sourceSong = SongMetadataState.apply(nextSong)
        val wantNextVideo =
            shouldRequestQueueVideo(
                isVideoSong = nextSong.isVideoSong,
                isVideoModeActive = Settings.shared.videoViewerVisible,
                isLocal = nextSong.isLocal || nextSong.id.startsWith("local_"),
                isPodcast = nextSong.isPodcast,
                videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
            )
        val attempt = NextTrackPreloadAttempt(trigger.currentPlaybackInstanceId, nextSong.id, wantNextVideo)
        if (nextTrackPreloadAttempt == attempt) {
            return
        }
        cancelNextTrackPreload(resetAttempt = false)
        nextTrackPreloadAttempt = attempt
        nextTrackPreloadJob =
            scope.launch {
                var attempts = 0
                while (isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) {
                    if (prepareNextTrack(sessionId, trigger, currentVideoId, nextSong, sourceSong, wantNextVideo, attempt)) return@launch
                    if (++attempts == NEXT_TRACK_PRELOAD_MAX_ATTEMPTS) return@launch
                    delay(NEXT_TRACK_PRELOAD_RETRY_DELAY_MS.milliseconds)
                    PlaybackNetworkStateStore.state.first { it.connected }
                }
            }
    }

    /**
     * Returns whether the attempt is settled; false means that preparing the track failed and can be retried.
     * For a Mix pair it stays active to replace the preload with the blend and to follow later edits.
     */
    private suspend fun prepareNextTrack(
        sessionId: Long,
        trigger: NextTrackPreloadTrigger,
        currentVideoId: String,
        nextSong: SongItem,
        sourceSong: SongItem,
        wantNextVideo: Boolean,
        attempt: NextTrackPreloadAttempt,
    ): Boolean {
        val preloadAudioQuality = Settings.shared.audioQuality
        val cachedAudio =
            if (!wantNextVideo && sourceSong.canSwitchToAudioTrack) {
                audioCacheManager.getCachedPlaybackResource(sourceSong)
            } else {
                null
            }
        val selection =
            resolveAndroidAudioTrackSelection(
                sourceSong = sourceSong,
                positionMs = 0L,
                wantVideo = wantNextVideo,
                cachedAudio = cachedAudio,
                allowCounterpartLookup =
                    canSwapToAudioCounterpart(
                        videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
                        networkConnected = PlaybackNetworkStateStore.current.connected,
                        // The shared queue must keep its track IDs, so a session target plays each entry as queued.
                        remotePlaybackActive = AndroidDeviceConnect.manager.remote.isActive,
                        guestPlaybackLocked = AndroidListenTogetherManager.isGuestPlaybackLocked,
                        mixed = player.isMixing(sourceSong),
                    ),
                isCounterpartAllowed = { !BlockedContent.isBlocked(it) && !SoundProof.matches(it) },
                resolveMusicTrack = musicVideoResolver::resolveMusicTrack,
            )
        var playbackSong = selection.song
        var playbackPositionMs = selection.positionMs
        var resource = selection.cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo, false)
        if (resource == null && playbackSong.id != nextSong.id) {
            playbackSong = sourceSong
            playbackPositionMs = 0L
            resource = cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo, false)
        }
        if (resource == null) return false
        if (!isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) return true
        if (playbackSong.isPodcast && episodeResumePosition(playbackSong, resource.durationSeconds?.times(1000L) ?: 0L) > 0L) {
            return true
        }

        suspend fun prepare(
            prepared: PlaybackResource,
            positionMs: Long,
            mixSource: File? = null,
        ) = player.prepareNextTrack(
            resource = prepared,
            expectedCurrentPlaybackInstanceId = trigger.currentPlaybackInstanceId,
            expectedCurrentVideoId = currentVideoId,
            startPaused = true,
            queueSongId = nextSong.id,
            positionMs = positionMs,
            playbackSong = playbackSong,
            sourceSong = sourceSong,
            mixSource = mixSource,
            onFailure = preloadFailureHandler(prepared, playbackSong, wantNextVideo),
        )

        var token = prepare(resource, playbackPositionMs)
        if (token == null && playbackSong.id != nextSong.id) {
            playbackSong = sourceSong
            playbackPositionMs = 0L
            resource = cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo, false) ?: return false
            token = prepare(resource, playbackPositionMs)
        }
        val preparedToken = token ?: return false
        if (!isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) {
            if (player.isPreloadedPlaybackActive(preparedToken)) player.cancelNext()
            return true
        }
        nextTrackPreloadToken = preparedToken
        nextTrackPreloadResource = resource
        nextTrackPreloadSong = playbackSong
        nextTrackPreloadSourceSong = sourceSong
        nextTrackPreloadExpectedInstanceId = trigger.currentPlaybackInstanceId
        nextTrackPreloadAudioQuality = preloadAudioQuality.takeIf { it == Settings.shared.audioQuality }
        if (!isMixing(player.currentSong.value, nextSong)) {
            if (Settings.shared.djModeEnabled) DjDiagnostics.log { "preload ready: ${playbackSong.id}" }
            scheduleDjPhaseMeasurement(player.currentPlaybackResource.value, resource, player.duration.value)
            scheduleDjNarration(playbackSong)
            return true
        }
        if (wantNextVideo || playbackPositionMs != 0L) return true
        val origin = queue.mixingOrigin ?: return true
        val from = player.songQueue.value.getOrNull(player.currentMediaItemIndex.value) ?: return true
        // Never apply playlist edits or beat times to a different recording.
        if (currentVideoId != (from.originalQueueItemId ?: from.id) ||
            resource.videoId != (nextSong.originalQueueItemId ?: nextSong.id)
        ) {
            Timber.tag(AUTOMIX_TAG).d("Mix skipped for %s: %s -> %s plays other recordings", nextSong.id, currentVideoId, resource.videoId)
            return true
        }
        val edits = MixingTransitionChanges.forPair(origin, from.id, nextSong.id, includeCurrent = attempt != plainOnlyAttempt)

        fun gainRatio() = resource.normalizationGain() / player.currentPlaybackResource.value.normalizationGain()

        val gains =
            snapshotFlow { Settings.shared.audioNormalization to Settings.shared.loudnessLevel }
                .combine(player.currentPlaybackResource) { _, _ -> gainRatio() }
                .distinctUntilChanged()
        edits.combine(gains) { _, gain -> gain }.collectLatest { gain ->
            fun isCurrentMix() =
                isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo) &&
                    isMixing(player.currentSong.value, nextSong) && origin == player.mixingOrigin && gain == gainRatio()

            try {
                // The sink can already have written the mix ahead of the playback head.
                armedAutomix?.let { armed ->
                    player.currentPosition.first { player.canArmAutomixSplice(armed.transition, AUTOMIX_ARM_LEAD_MS) }
                }
                if (!isCurrentMix()) return@collectLatest
                // The ordinary preload is still a valid gapless fallback.
                if (armedAutomix != null || nextTrackPreloadToken == null) {
                    endAutomix("the transition or normalization changed")
                    nextTrackPreloadToken = null
                    nextTrackPreloadToken = prepare(resource, playbackPositionMs) ?: return@collectLatest
                }
                // Keep the gapless preload until the replacement PCM is ready.
                var mixSource: File? = null
                val transition =
                    Automix.renderForQueue(
                        current = player.currentPlaybackResource.value,
                        next = resource,
                        pair = { mixingPair(origin, from, nextSong) },
                        outgoingFile = { current ->
                            player.currentSong.value?.let {
                                audioCacheManager.automixSourceFile(it, current)
                            }
                        },
                        incomingFile = {
                            audioCacheManager
                                .automixSourceFile(nextTrackPreloadSong ?: nextSong, resource, forPlayer = true)
                                .also { mixSource = it }
                        },
                        playbackPosition = player.currentPosition,
                        positionMs = player::getRealtimePositionMs,
                        isCurrent = ::isCurrentMix,
                        lead = AUTOMIX_ARM_LEAD_MS,
                        outputSampleRate = { player.automixSpliceSampleRate },
                    ) ?: return@collectLatest
                if (!isCurrentMix() || !player.canArmAutomixSplice(transition, AUTOMIX_ARM_LEAD_MS)) return@collectLatest
                val mixToken = prepare(resource, transition.nextStartMs, mixSource)
                val originalDurationMs = player.duration.value
                if (mixToken != null && isCurrentMix() && player.armAutomixSplice(mixToken, transition)) {
                    nextTrackPreloadToken = mixToken
                    armedAutomix = ArmedAutomix(mixToken, transition, playbackSong, originalDurationMs)
                    Timber.tag(AUTOMIX_TAG).d("Armed %s -> %s, blend at %d", currentVideoId, nextSong.id, transition.fadeStartMs)
                } else {
                    nextTrackPreloadToken = null
                    nextTrackPreloadToken = prepare(resource, playbackPositionMs)
                }
            } finally {
                // Failed with nothing preloaded: let a new trigger prepare the plain preload again.
                if (nextTrackPreloadToken == null && currentCoroutineContext().isActive && nextTrackPreloadAttempt == attempt) {
                    plainOnlyAttempt = attempt
                    nextTrackPreloadAttempt = null
                    nextTrackPreloadInvalidation.value++
                    nextTrackPreloadJob?.cancel()
                }
            }
        }
        return true
    }

    private fun isMixing(
        outgoing: SongItem?,
        incoming: SongItem,
    ): Boolean = player.isMixingPair(outgoing, incoming) && !isCasting()

    /** Forgets the armed splice; the player drops the splice itself with its preload. */
    private fun endAutomix(disarmReason: String? = null) {
        if (armedAutomix == null) return
        disarmReason?.let { Timber.tag(AUTOMIX_TAG).d("Disarmed: %s", it) }
        armedAutomix = null
        crossfadeController.cancel()
    }

    private fun scheduleForwardPreCache(
        sessionId: Long,
        expectedInstanceId: Long,
        preloadedNextResource: PlaybackResource?,
        audioQualitySetting: String = Settings.shared.audioQuality,
    ) {
        preCacheJob?.cancel()
        preCacheJob = null
        if (Settings.shared.maxSongCacheSize == 0 || !PlaybackNetworkStateStore.current.connected) return
        if (Settings.shared.devtoolsPlaybackClient != PlaybackClientCatalog.AUTOMATIC_ID &&
            Settings.shared.devtoolsPlaybackClient != PlaybackClientCatalog.SABR_FIRST_ID
        ) {
            return
        }
        if (AndroidDeviceConnect.manager.remote.isFollowing || AndroidListenTogetherManager.isGuestPlaybackLocked) return
        val upcoming =
            upcomingPreCacheSongs(
                queue = player.songQueue.value,
                currentIndex = player.currentMediaItemIndex.value,
                repeatMode = queue.repeatMode.value,
                hasMore = queue.playlistPage?.hasMore == true,
                maxCount = PLAYBACK_FORWARD_PRE_CACHE_COUNT,
            )
        if (upcoming.isEmpty()) return
        val quality = audioQualityOf(audioQualitySetting)
        val preloadedQueueSongId = nextTrackPreloadToken?.queueSongId
        val preloadedAudioQuality = nextTrackPreloadAudioQuality
        preCacheJob =
            scope.launch(Dispatchers.IO) {
                for ((index, candidate) in upcoming.withIndex()) {
                    if (sessionId != queue.queueSessionId || player.currentPlaybackInstanceId != expectedInstanceId ||
                        Settings.shared.audioQuality != audioQualitySetting
                    ) {
                        return@launch
                    }
                    if (!PlaybackNetworkStateStore.current.connected || Settings.shared.maxSongCacheSize == 0) return@launch
                    if (BlockedContent.isBlocked(candidate) ||
                        audioCacheManager.isDownloaded(candidate.id, readSpanProbe = true) ||
                        audioCacheManager.isCached(candidate.id, readSpanProbe = true)
                    ) {
                        continue
                    }
                    val resource =
                        if (index == 0 && preloadedNextResource != null &&
                            preloadedAudioQuality == audioQualitySetting &&
                            (preloadedNextResource.videoId == candidate.id || preloadedQueueSongId == candidate.id)
                        ) {
                            preloadedNextResource
                        } else {
                            fetchPlaybackResource(candidate, false, true)
                        } ?: continue
                    if (sessionId != queue.queueSessionId || player.currentPlaybackInstanceId != expectedInstanceId ||
                        Settings.shared.audioQuality != audioQualitySetting
                    ) {
                        return@launch
                    }
                    audioCacheManager.prefetchPlayback(resource, audioQuality = quality)
                }
            }
    }

    // DJ mode (Phase Voz): write the announcer line in its own light task the moment the next track is
    // preloaded, independent of the heavy tempo/key analysis, so it is ready well before the transition fires
    // (the mid-song cut gives less lead than an end-of-track transition). The line only needs the incoming
    // track name, not its DSP analysis.
    private fun scheduleDjNarration(incoming: SongItem?) {
        djNarration = null
        djNarrationSongId = null
        djNarrationTargetId = incoming?.id
        if (incoming == null) return
        if (!Settings.shared.djModeEnabled || !Settings.shared.djVoiceEnabled) return
        if (Settings.shared.djVoiceApiKey.isBlank()) {
            DjDiagnostics.log { "voice line skipped: no ElevenLabs key" }
            return
        }
        val songId = incoming.id
        val playCount = djPlayCounts[songId] ?: 0
        djLineOutcomes[songId]?.let { outcome ->
            if (outcome.forPlay == playCount) {
                DjDiagnostics.log { "voice line reused for $songId: ${if (outcome.narration != null) "kept line" else "kept silence"}" }
                applyDjLine(songId, outcome)
                return
            }
            // The song has played since this answer: heads keeps it, tails asks for a fresh one.
            val keep = Random.nextBoolean()
            DjDiagnostics.log { "voice coin for replayed $songId: ${if (keep) "heads, keep the earlier answer" else "tails, ask anew"}" }
            if (keep) {
                val kept = outcome.copy(forPlay = playCount)
                djLineOutcomes[songId] = kept
                applyDjLine(songId, kept)
                return
            }
            djLineOutcomes.remove(songId)
        }
        if (djLineRequests[songId]?.isActive == true) {
            DjDiagnostics.log { "voice line for $songId already requested, waiting for it" }
            return
        }
        val credentials =
            Settings.shared.djAiCredentials() ?: run {
                DjDiagnostics.log { "voice line skipped: no usable AI provider or key (the AI writes the line)" }
                return
            }
        djLineRequests[songId] =
            scope.launch {
                try {
                    val lyricsExcerpt = fetchLyricsExcerpt(incoming)
                    val narration =
                        prepareDjNarration(
                            incoming =
                                DjTrackHands(
                                    title = incoming.title,
                                    artist = incoming.artists.firstOrNull()?.name,
                                    bpm = null,
                                    bpmConfidence = null,
                                    camelot = null,
                                    keyConfidence = null,
                                    durationMs = incoming.duration,
                                ),
                            incomingSongId = songId,
                            credentials = credentials,
                            lyricsExcerpt = lyricsExcerpt,
                        ) ?: return@launch
                    val outcome = DjLineOutcome(narration.getOrNull(), forPlay = djPlayCounts[songId] ?: 0)
                    djLineOutcomes[songId] = outcome
                    if (djNarrationTargetId == songId) applyDjLine(songId, outcome)
                } finally {
                    djLineRequests.remove(songId)
                }
            }
    }

    private fun applyDjLine(
        songId: String,
        outcome: DjLineOutcome,
    ) {
        djNarration = outcome.narration
        djNarrationSongId = songId.takeIf { outcome.narration != null }
    }

    // DJ mode (Phase Voz): a few plain lines of the incoming song's lyrics, so the announcer's line can fit
    // what the song is about. Off the main thread; null when there are none, which just means no lyric hint.
    private suspend fun fetchLyricsExcerpt(song: SongItem): String? {
        val repository = djLyricsRepository ?: return null
        val artist = song.artists.joinToString(", ") { it.name }.ifBlank { return null }
        val raw =
            withContext(Dispatchers.IO) {
                runCatching {
                    repository
                        .getLyrics(song.id, song.title, artist, song.duration)
                        ?.lyrics
                }.getOrNull()
            } ?: return null
        val plain =
            raw
                .lineSequence()
                .map { it.replace(DJ_LRC_TAG, "").trim() }
                .filter { it.isNotBlank() }
                .take(DJ_LYRICS_EXCERPT_LINES)
                .joinToString(" / ")
        return plain.take(DJ_LYRICS_EXCERPT_CHARS).ifBlank { null }
    }

    // DJ beat alignment (Phase A4): analyse the end of the outgoing track and the start of the incoming one once, off
    // the critical path, as soon as the next track is preloaded, so everything is ready by the time the transition
    // fires. The outgoing window brackets where the transition will happen: the track end, or an early stretch in test
    // mode.
    private fun scheduleDjPhaseMeasurement(
        outgoingResource: PlaybackResource?,
        incomingResource: PlaybackResource,
        outgoingDurationMs: Long,
    ) {
        clearDjAnalysis()
        if (!Settings.shared.djModeEnabled) return
        if (outgoingResource == null) {
            djOutgoingNote = "the current track has no stream"
            return
        }
        val durationMs = outgoingDurationMs.takeIf { it > 0L } ?: outgoingResource.durationSeconds?.times(1_000L) ?: 0L
        val testMode = Settings.shared.djTestModeEnabled
        val windowMs = if (testMode) DJ_TEST_WINDOW_MS else DJ_ANALYSIS_WINDOW_MS
        val windowStart =
            if (testMode) DJ_TEST_WINDOW_START_MS else (durationMs - DJ_ANALYSIS_WINDOW_MS).coerceAtLeast(0L)
        djPhaseJob =
            scope.launch {
                // A finished acapella has its own measurements, so it takes its place at once. The rest is measured all the
                // same, for the blend that plays if something gets in its way.
                val forced = forcedMixMode()
                val isPlanned =
                    (forced == null || forced == DjMixMode.ACAPELLA) &&
                        djAcapellaPlanner.planFor(player.currentSong.value?.id)?.prepared != null &&
                        playPlannedAcapella()
                val startedAt = SystemClock.elapsedRealtime()
                djOutgoingAnalysis = analyzeTrack(outgoingResource, windowStart, windowMs) { djOutgoingNote = it }
                djIncomingAnalysis = analyzeTrack(incomingResource, 0L, DJ_ANALYSIS_WINDOW_MS) { djIncomingNote = it }
                DjDiagnostics.log {
                    "analysis out=${describeTempo(djOutgoingEndPhase)} key ${describeKey(djOutgoingAnalysis?.key)} | " +
                        "in=${describeTempo(djIncomingStartPhase)} key ${describeKey(djIncomingAnalysis?.key)} " +
                        "in ${SystemClock.elapsedRealtime() - startedAt}ms"
                }
                if (!isPlanned) planNextTransition()
            }
    }

    // The same job goes on to ask the AI, which nothing that only needs the measurements should wait for.
    private suspend fun awaitDjAnalysis() {
        withTimeoutOrNull(DJ_ALIGN_WAIT_TIMEOUT_MS) {
            while (djPhaseJob?.isActive == true && djIncomingAnalysis == null) delay(20)
        }
    }

    private fun clearDjAnalysis() {
        djPhaseJob?.cancel()
        djPhaseJob = null
        djOutgoingAnalysis = null
        djIncomingAnalysis = null
        djOutgoingNote = "not started"
        djIncomingNote = "not started"
        clearTimedMix()
    }

    private fun clearTimedMix() {
        djTimedMix?.let { DjDiagnostics.log { "mix mode: ${it.mode} taken back, the next track is being replaced" } }
        djTimedMixJob?.cancel()
        djTimedMixJob = null
        djTimedMix = null
        djMixStems = null
        djSeparating = false
    }

    // The measurements say which mixes this pair allows, the AI picks among them, and the measurements again say where
    // the picked one goes, because the answer can take seconds and the song has moved on by then.
    private suspend fun planNextTransition() {
        val forced = forcedMixMode()
        if ((forced == null || forced == DjMixMode.ACAPELLA) && playPlannedAcapella()) return
        if (forced == DjMixMode.ACAPELLA) {
            scheduleTimedMix(null, "forced for testing ($forced), none is ready for these songs", timedMixOptions(unchecked = true))
            computeDjTransitionPlan(emptyList())
            return
        }
        if (forced != null) {
            val options = timedMixOptions(unchecked = true)
            scheduleTimedMix(options.mixes.firstOrNull { it.mode == forced }, "forced for testing ($forced)", options)
            computeDjTransitionPlan(emptyList())
            return
        }
        val options = timedMixOptions()
        val possible = options.mixes.map { it.mode }
        DjDiagnostics.log { "mix modes possible: ${possible.ifEmpty { "only BLEND" }}, ${options.reason}" }
        computeDjTransitionPlan(possible)
        val plan = djTransitionPlan
        val last = djRecentModes.lastOrNull { it != DjMixMode.BLEND }
        val (mode, chooser) =
            when {
                possible.isEmpty() -> DjMixMode.BLEND to "the measurements"
                plan != null -> (plan.mode ?: DjMixMode.BLEND) to "the AI: ${plan.reason.take(120)}"
                !Settings.shared.djSurpriseMixesEnabled -> DjMixMode.BLEND to "no AI answer, surprise mixes are off"
                !options.sure -> DjMixMode.BLEND to "no AI answer, pair not sure enough to surprise with"
                Random.nextFloat() >= DJ_SURPRISE_CHANCE -> DjMixMode.BLEND to "no AI answer, chance said no"
                else -> (possible.filter { it != last }.ifEmpty { possible }).random() to "no AI answer, chance said yes"
            }
        val placed = if (mode == DjMixMode.BLEND) options else timedMixOptions()
        scheduleTimedMix(placed.mixes.firstOrNull { it.mode == mode }, "$mode chosen by $chooser", placed)
    }

    // Only the debug build can choose a style; anywhere else a leftover value must not force one.
    private fun forcedMixMode(): DjMixMode? =
        if (forcedAcapella() != null) DjMixMode.ACAPELLA else DjMixMode.entries.firstOrNull { it.id == forcedMixStyle() }

    private fun forcedAcapella(): DjAcapellaTest? =
        when (forcedMixStyle()) {
            DjMixMode.ACAPELLA.id -> DjAcapellaTest.FITTING
            DJ_VOICE_ALONE_STYLE -> DjAcapellaTest.VOICE_ALONE
            else -> null
        }

    private fun forcedMixStyle(): String? = Settings.shared.djMixStyle.takeIf { DjDiagnostics.sink != null }

    // The acapella that was planned songs ago for this very pair. False when there is none or it cannot be played, which
    // leaves the transition to the usual choice.
    private suspend fun playPlannedAcapella(): Boolean {
        if (!Settings.shared.djStemsEnabled) return false
        val plan = djAcapellaPlanner.planFor(player.currentSong.value?.id) ?: return false

        fun notPlayed(why: String): Boolean {
            plan.obstacle = why
            DjDiagnostics.log { "planned acapella ${plan.name} not played: $why" }
            return false
        }
        if (nextTrackPreloadToken?.queueSongId != plan.base.id) {
            return notPlayed("${nextTrackPreloadToken?.queueSongId ?: "nothing"} is loaded as the next song")
        }
        timedMixObstacle(allowRepeat = true)?.let { return notPlayed(it) }
        djSeparating = true
        try {
            while (!plan.isSettled) {
                if (player.getRealtimePositionMs() + ACAPELLA_LEAD_MS + DJ_MIN_PHRASE_MS > plan.phrase.endMs) {
                    return notPlayed("its voice is not separated yet")
                }
                delay(500)
            }
            val prepared = plan.prepared ?: return notPlayed("it could not be prepared")
            if (player.currentPlaybackResource.value?.videoId != prepared.outgoingId ||
                nextTrackPreloadResource?.videoId != prepared.incomingId
            ) {
                return notPlayed("another version of a song is playing")
            }
            val positionMs = player.getRealtimePositionMs()
            val (mix, stems) =
                prepared.place(positionMs + ACAPELLA_LEAD_MS) { notPlayed("$it at ${positionMs}ms") } ?: return false
            DjDiagnostics.log {
                "acapella ready: voice stretched x${mix.voiceStretch}, " +
                    "played at x${mix.voiceGain}, music at x${mix.musicGain}, " +
                    when {
                        mix.voiceAlone -> "nothing plays under it"
                        mix.rhythmOnly -> "only the rhythm of the next song plays under it"
                        stems.music == null -> "next song has no voice there, plays as it is"
                        else -> "next song plays without its voice"
                    }
            }
            djMixStems = stems
            plan.obstacle = null
            scheduleTimedMix(mix, "planned ahead: ${plan.reason.take(120)}", DjMixOptions(listOf(mix), sure = true, "planned"))
            return true
        } finally {
            djSeparating = false
        }
    }

    // Why no timed mix can play now, or null. [allowRepeat] lifts the rule that two special ones never follow each other.
    private fun timedMixObstacle(allowRepeat: Boolean): String? {
        val current = player.currentSong.value
        val next = nextTrackPreloadSong
        return when {
            current == null || next == null -> "no next track"
            isCrossfading -> "a transition is already running"
            !allowRepeat && djRecentModes.lastOrNull().let { it != null && it != DjMixMode.BLEND } -> "the last one was special"
            player.playbackSpeed() != 1f -> "playback speed is not 1x"
            Settings.shared.skipSilence -> "skip silence is on"
            current.isPodcast || next.isPodcast -> "podcast"
            !player.isNextPlaybackSeparate -> "the next track is not in its own player"
            Settings.shared.crossfadeGapless && songsShareAlbum(current, next) -> "gapless album"
            else -> null
        }
    }

    private suspend fun timedMixOptions(unchecked: Boolean = false): DjMixOptions {
        val obstacle = timedMixObstacle(allowRepeat = unchecked)
        if (obstacle != null) return DjMixOptions(emptyList(), sure = false, obstacle)
        val outgoing = djOutgoingAnalysis
        val incoming = djIncomingAnalysis
        val earliestStartMs = player.getRealtimePositionMs() + DJ_PREROLL_MS + DJ_MIX_SETUP_MS + 1_000.0
        return withContext(Dispatchers.Default) { djMixOptions(outgoing, incoming, earliestStartMs, unchecked) }
    }

    private fun scheduleTimedMix(
        mix: DjTimedMix?,
        choice: String,
        options: DjMixOptions,
    ) {
        DjDiagnostics.log {
            if (mix == null) {
                "mix mode: BLEND will play, $choice, ${options.reason}"
            } else {
                "mix mode: ${mix.mode} will play, $choice, ${options.reason}; out drop ${mix.outDropMs.roundToLong()}ms, " +
                    "in drop ${mix.inDropMs.roundToLong()}ms, speed x${mix.speed}, beat ${mix.beatMs.roundToInt()}ms, " +
                    "hats ${mix.introBeats} beats, fade ${mix.fadeBeats}, together ${mix.layerBeats}, rise ${mix.buildBeats}, echo ${mix.tailBeats}"
            }
        }
        if (mix == null) return
        djTimedMix = mix
        djTimedMixJob = scope.launch { awaitTimedMix(mix) }
    }

    // Position updates come only every few seconds in the background, so the mix is timed from the player's own clock.
    private suspend fun awaitTimedMix(mix: DjTimedMix) {
        val setupAtMs = mix.outDropMs + mixRunUpStartMs(mix) - DJ_MIX_SETUP_MS
        while (true) {
            val remainingMs = setupAtMs - player.getRealtimePositionMs()
            if (remainingMs <= 0.0) break
            delay(remainingMs.toLong().coerceIn(20L, 1_000L))
        }
        val lateMs = player.getRealtimePositionMs() - setupAtMs
        djTimedMix = null
        val problem =
            when {
                lateMs > DJ_MIX_SETUP_MS / 2 -> "its moment had passed by ${lateMs.roundToLong()}ms"
                isCrossfading -> "a transition is already running"
                !player.isPlaying.value -> "playback is paused"
                queue.repeatMode.value == Player.REPEAT_MODE_ONE -> "the song repeats"
                !Settings.shared.djModeEnabled || Settings.shared.skipSilence || player.playbackSpeed() != 1f -> "the settings changed"
                sleepTimer?.isStopAfterCurrentSong == true -> "playback stops after this song"
                else -> null
            }
        if (problem != null) {
            DjDiagnostics.log { "mix mode: ${mix.mode} dropped, $problem" }
            if (mix.mode == DjMixMode.ACAPELLA) djAcapellaPlanner.planFor(player.currentSong.value?.id)?.obstacle = problem
            return
        }
        startAndroidCrossfade(mix)
    }

    /** Mix time at which the incoming track starts playing, muted. */
    private fun mixRunUpStartMs(mix: DjTimedMix): Double = -mix.leadBeats * mix.beatMs - mix.prerollMs

    // Moves the next track to its place, starts it muted and brings it onto the beat before anyone hears it. Returns the
    // mix to play, without its overlap if the two tracks could not be brought close enough, or null to give up.
    private suspend fun runUpTimedMix(mix: DjTimedMix): DjTimedMix? {
        val runUpMs = mixRunUpStartMs(mix)
        val stems = djMixStems
        djMixStems = null

        fun outgoingMixMs() = player.getRealtimePositionMs() - mix.outDropMs
        if (!player.setDjTimedMix(mix)) {
            DjDiagnostics.log { "${mix.mode} given up: the audio output cannot be shaped" }
            return null
        }
        if (mix.mode == DjMixMode.ACAPELLA) {
            val music = stems?.music
            if (stems == null || (music != null && !player.playDjIncomingStem(mix.incomingSwap(music)))) {
                DjDiagnostics.log { "ACAPELLA given up: the separated music does not match the next track's audio" }
                return null
            }
        }
        djNextTrackMoved = true
        player.setNextPlaybackBeatmatch(mix.speed)
        player.seekNextPlayback(mix.incomingPositionMs(runUpMs).roundToLong())
        // A seek leaves the ready state on the next pass of the playback thread, so an instant answer is still the old one.
        delay(100)
        val ready =
            withTimeoutOrNull(DJ_MIX_READY_TIMEOUT_MS) {
                while (!player.isNextPlaybackReady) delay(20)
                true
            } == true
        if (!ready || outgoingMixMs() > runUpMs + mix.prerollMs / 4) {
            DjDiagnostics.log { "${mix.mode} given up: the next track was not ready in time" }
            return null
        }
        while (outgoingMixMs() < runUpMs - djStartLatencyMs) delay(if (player.isPlaying.value) 5 else 100)
        if (!player.setDjTimedMix(mix) || !player.startNextPlayback()) return null
        djRunUpStarted = true
        val rendering =
            withTimeoutOrNull(DJ_MIX_RENDER_TIMEOUT_MS) {
                while (!player.isNextPlaybackRendering) delay(CROSSFADE_UPDATE_INTERVAL_MS)
                true
            } == true
        if (!rendering) return null
        djAppliedBeatmatchSpeed = mix.speed

        // The voice has to be swapped in before the output takes the samples it starts with.
        val stemLeadMs = if (mix.mode == DjMixMode.ACAPELLA) DJ_STEM_LEAD_MS else 0.0
        val heardAtMs = -mix.leadBeats * mix.beatMs - stemLeadMs
        var errorMs = Double.POSITIVE_INFINITY
        var firstMeasure = true
        while (outgoingMixMs() < heardAtMs - DJ_OUTPUT_SETTLE_MS - DJ_SYNC_SAMPLES * CROSSFADE_UPDATE_INTERVAL_MS) {
            delay(DJ_OUTPUT_SETTLE_MS)
            errorMs = measureSyncErrorMs(mix)
            DjDiagnostics.log { "sync: next track ${errorMs.roundToInt()}ms behind at mix time ${outgoingMixMs().roundToLong()}ms" }
            if (firstMeasure) {
                djStartLatencyMs = (djStartLatencyMs + errorMs).coerceIn(0.0, DJ_MAX_START_LATENCY_MS)
                firstMeasure = false
            }
            val nudge = djSyncNudge(errorMs) ?: break
            // A correction that would still be running when the track is first heard is worse than the error.
            if (outgoingMixMs() + nudge.durationMs + DJ_OUTPUT_SETTLE_MS > heardAtMs) break
            player.setNextPlaybackBeatmatch(mix.speed * nudge.speedFactor)
            delay(nudge.durationMs)
            player.setNextPlaybackBeatmatch(mix.speed)
        }
        if (mix.mode == DjMixMode.ACAPELLA) {
            // Singing is looser than a drum, so it bears a larger error than two beats on top of each other.
            val problem =
                when {
                    stems == null -> "no voice"

                    !mix.voiceAlone && abs(errorMs) > DJ_MAX_VOICE_ERROR_MS -> "$errorMs ms off the beat"

                    !player.playDjOutgoingStem(
                        mix.outgoingSwap(stems.voice),
                    ) -> "the voice came too late or does not match the track's audio"

                    else -> null
                }
            if (problem == null) {
                djAcapellaPlanner.mixPlayed(player.currentSong.value?.id)
                // Two sets of drums next to each other need to be closer than a voice and its music.
                return if (abs(errorMs) > DJ_MAX_FLAM_MS) mix.copy(introBeats = 0) else mix
            }
            DjDiagnostics.log { "ACAPELLA reduced to DROP: $problem" }
            return mix.withoutLayer()
        }
        if (mix.layerBeats > 0 && abs(errorMs) > DJ_MAX_FLAM_MS) {
            DjDiagnostics.log { "MASHUP reduced to DROP: ${errorMs.roundToInt()}ms apart would sound like two drummers" }
            return mix.withoutLayer()
        }
        return mix
    }

    private suspend fun measureSyncErrorMs(mix: DjTimedMix): Double {
        val errors = ArrayList<Double>(DJ_SYNC_SAMPLES)
        while (errors.size < DJ_SYNC_SAMPLES) {
            if (player.isPlaying.value && player.isNextPlaybackRendering) {
                errors += mix.syncErrorMs(player.getRealtimePositionMs().toDouble(), player.nextPlaybackPositionMs.toDouble())
            }
            delay(CROSSFADE_UPDATE_INTERVAL_MS)
        }
        return errors.sorted()[DJ_SYNC_SAMPLES / 2]
    }

    // Leaves everything as it was before the run-up, so the plain blend can still happen at the end of the track.
    private fun abandonTimedMix() {
        djAppliedBeatmatchSpeed = null
        player.setDjTimedMix(null)
        if (djRunUpStarted) {
            // It already plays, muted and out of place, so it is prepared again from the start.
            cancelNextTrackPreload()
            return
        }
        player.setNextPlaybackBeatmatch(player.playbackSpeed())
        player.seekNextPlayback(0L)
        djNextTrackMoved = false
    }

    private fun preloadFailureHandler(
        resource: PlaybackResource,
        song: SongItem,
        wantVideo: Boolean,
    ): (Throwable) -> Unit =
        { error ->
            scope.launch(Dispatchers.IO) { onPreloadFailure(resource, song, wantVideo, error) }
        }

    fun invalidateMixForCast() {
        if (armedAutomix != null || (!isCrossfading && player.mixingOrigin?.let(MixedPlaylists::isMixed) == true)) {
            cancelNextTrackPreload(reason = "Cast ownership changed")
        }
    }

    fun cancelNextTrackPreload(
        resetAttempt: Boolean = true,
        reason: String = "the queue or playback changed",
    ) {
        clearDjAnalysis()
        djNextTrackMoved = false
        djRunUpStarted = false
        djTransitionPlan = null
        djNarration = null
        djNarrationSongId = null
        djNarrationTargetId = null
        nextTrackPreloadJob?.cancel()
        nextTrackPreloadJob = null
        nextTrackPreloadToken = null
        nextTrackPreloadResource = null
        nextTrackPreloadSong = null
        nextTrackPreloadSourceSong = null
        nextTrackPreloadExpectedInstanceId = 0L
        nextTrackPreloadAudioQuality = null
        if (resetAttempt) {
            nextTrackPreloadAttempt = null
            plainOnlyAttempt = null
            nextTrackPreloadInvalidation.value++
        }
        endAutomix(reason)
        player.cancelNext()
    }

    // Smart cut (Phase C3): when the brain's plan asks to end the outgoing track early, start the transition
    // so the blend lands around the requested point — but only past the intro and with room left for the
    // blend. Silent when there is no early-cut plan or the preload is not ready yet.
    private fun maybeSmartCut(
        position: Long,
        duration: Long,
        crossfadeDurationMs: Long,
        isPlaying: Boolean,
        isGapless: Boolean,
        stopAfterCurrentSong: Boolean,
    ) {
        val plan = djTransitionPlan ?: return
        if (!plan.cutEarly || duration <= 0L || djSeparating) return
        if (nextTrackPreloadToken == null || !isPlaying || isGapless || stopAfterCurrentSong) return
        if (queue.repeatMode.value == Player.REPEAT_MODE_ONE) return
        // Test mode pulls the brain's cut into a short early window so it is quick and obvious to hear; real
        // mode honours the brain's point as long as it is past the intro and leaves room for the blend.
        val testMode = Settings.shared.djTestModeEnabled
        val floor = if (testMode) DJ_TEST_CUT_MIN_MS else DJ_MIN_CUT_POSITION_MS
        val cutAtMs =
            if (testMode) {
                (plan.cutAtSeconds * 1_000L).coerceIn(DJ_TEST_CUT_MIN_MS, DJ_TEST_CUT_MAX_MS)
            } else {
                plan.cutAtSeconds * 1_000L
            }
        if (cutAtMs < floor || cutAtMs >= duration) return
        val triggerAt = (cutAtMs - crossfadeDurationMs).coerceAtLeast(floor)
        if (position >= triggerAt && duration - position > crossfadeDurationMs) {
            startAndroidCrossfade()
        }
    }

    fun startAndroidCrossfade(timedMix: DjTimedMix? = null) {
        val djMode = Settings.shared.djModeEnabled
        if (AndroidDeviceConnect.manager.remote.isFollowing || AndroidListenTogetherManager.isGuestPlaybackLocked) {
            if (djMode) DjDiagnostics.log { "transition skipped: remote playback or Listen Together guest" }
            return
        }
        val token =
            nextTrackPreloadToken ?: run {
                if (djMode) DjDiagnostics.log { "transition skipped: next track not preloaded" }
                return
            }
        val resource =
            nextTrackPreloadResource ?: run {
                if (djMode) DjDiagnostics.log { "transition skipped: next track has no resource" }
                return
            }
        val expectedInstanceId = nextTrackPreloadExpectedInstanceId
        if (player.currentSong.value == null) return
        val nextSong = nextTrackPreloadSong ?: player.songQueue.value.firstOrNull { it.id == token.queueSongId } ?: return
        if (expectedInstanceId != player.currentPlaybackInstanceId) {
            if (djMode) DjDiagnostics.log { "transition skipped: preload belongs to another playback instance" }
            return
        }
        if (!isPreloadedPlaybackModeCurrent()) {
            if (djMode) DjDiagnostics.log { "transition skipped: playback mode changed since preload" }
            cancelNextTrackPreload()
            return
        }
        isCrossfading = true
        if (djMode) {
            DjDiagnostics.log {
                val plan = djTransitionPlan
                "transition start: ${player.currentSong.value?.id} -> ${nextSong.id} ${timedMix?.mode ?: DjMixMode.BLEND} " +
                    (
                        plan?.let { "plan blend=${it.blendSeconds}s beatmatch=${it.beatmatch} effects=${it.effects} cut=${it.cutEarly}" }
                            ?: "no AI plan"
                    )
            }
        }
        if (djMode && timedMix == null && Settings.shared.djStemsEnabled) {
            djAcapellaPlanner.planFor(player.currentSong.value?.id)?.let { plan ->
                DjDiagnostics.log {
                    "acapella ${plan.name} replaced by this blend: " +
                        (plan.obstacle ?: if (plan.prepared == null) "not finished" else "it was never placed")
                }
            }
        }
        if (Settings.shared.djModeEnabled && timedMix == null) {
            startDjBeatmatch()
            speakDjLine(nextSong)
        }
        crossfadeFramesActive = false
        crossfadeSkip = null
        crossfadeCompletionGuard.arm(expectedInstanceId)
        crossfadeJob?.cancel()
        crossfadeJob =
            scope.launch {
                val modeCurrent = isPreloadedPlaybackModeCurrent()
                val mix = if (modeCurrent && timedMix != null) runUpTimedMix(timedMix) else null
                if (timedMix != null && mix == null) {
                    abandonTimedMix()
                    crossfadeCompletionGuard.clear()
                    isCrossfading = false
                    crossfadeJob = null
                    return@launch
                }
                val alignedDropMs =
                    if (modeCurrent && timedMix == null && Settings.shared.djModeEnabled) alignIncomingDownbeat() else null
                val started = modeCurrent && if (timedMix == null) player.startNextPlayback() else true
                if (!started) {
                    val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    crossfadeCompletionGuard.clear()
                    cancelNextTrackPreload(resetAttempt = false)
                    isCrossfading = false
                    if (advanceAfterAbort) onAdvance()
                    return@launch
                }
                val endPositionMs = player.duration.value
                val renderWaitStartedAt = SystemClock.elapsedRealtime()
                while (
                    isActive && isPreloadedPlaybackModeCurrent() && player.isPreloadedPlaybackActive(token) &&
                    !player.isNextPlaybackRendering &&
                    SystemClock.elapsedRealtime() - renderWaitStartedAt < NEXT_RENDER_WAIT_TIMEOUT_MS
                ) {
                    delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                }
                if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token) || !player.isNextPlaybackRendering) {
                    val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    crossfadeCompletionGuard.clear()
                    cancelNextTrackPreload()
                    isCrossfading = false
                    crossfadeJob = null
                    if (advanceAfterAbort) onAdvance()
                    return@launch
                }
                val startPositionMs = mix?.outStartMs?.roundToLong() ?: player.getRealtimePositionMs()
                // DJ blends run over a fixed window (the configured blend length) from where they start,
                // so an early/test-mode transition fades over ~12s instead of being spread across the
                // whole remaining track. At the natural end this equals the track end, as before.
                val blendEndPositionMs =
                    if (mix != null) {
                        minOf(endPositionMs, mix.outEndMs.roundToLong())
                    } else if (Settings.shared.djModeEnabled) {
                        minOf(endPositionMs, startPositionMs + djBlendMs())
                    } else {
                        endPositionMs
                    }
                // The brain may turn the bass swap off, which leaves the plain crossfade.
                val swapsBass = djTransitionPlan?.effects?.contains(DjEffect.BASS_SWAP) != false
                val blend =
                    if (Settings.shared.djModeEnabled && mix == null && swapsBass) {
                        layeredBlend(
                            outgoing = djOutgoingAnalysis,
                            incoming = djIncomingAnalysis,
                            outPositionMs = startPositionMs.toDouble(),
                            inPositionMs = player.nextPlaybackPositionMs.toDouble(),
                            durationMs = (blendEndPositionMs - startPositionMs).toDouble(),
                            speed = djAppliedBeatmatchSpeed ?: 1f,
                            dropMs = alignedDropMs,
                        )
                    } else {
                        null
                    }
                if (blend != null && alignedDropMs != null) learnStartLatency(blend)
                blend?.let {
                    DjDiagnostics.log {
                        "blend layers: hats ${it.layerBeats} beats before the drop, snare and melody ${it.buildBeats}, " +
                            "gone ${it.tailBeats} after, " +
                            "kick and bass at ${it.outDropMs.roundToLong()}ms (next track ${it.inDropMs.roundToLong()}ms), " +
                            if (it.onBeat) "on the beat" else "gradually, no sure beat"
                    }
                }
                var progress = if (crossfadeCompletionGuard.hasConsumedCompletion) 1f else 0f
                if (Settings.shared.djModeEnabled) {
                    DjDiagnostics.log { "blend running ${blendEndPositionMs - startPositionMs}ms from ${startPositionMs}ms" }
                }
                var dropHeard = false
                // The incoming song becomes current once it is audible; the outgoing player only fades out.
                // Podcast SponsorBlock skips seek the current episode, which would cut the fade short, so a fade from or into
                // an episode keeps the swap at the fade's end. DJ mode also keeps the swap at the end, because its bass swap,
                // filter and beatmatch shape both players on every frame of the blend.
                if (!Settings.shared.djModeEnabled &&
                    player.canFadeOutAfterPromotion &&
                    player.currentSong.value?.isPodcast != true &&
                    !nextSong.isPodcast &&
                    expectedInstanceId == player.currentPlaybackInstanceId &&
                    player.swapToPreloadedQueueNext(
                        token,
                        resource,
                        preloadedQueueSongForPromotion(),
                        transitionGain = playbackCrossfadeGains(progress).second,
                        fadeOutEndPositionMs = endPositionMs,
                    )
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    nextTrackPreloadJob?.cancel()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                    isCrossfading = false
                    crossfadeJob = null
                    return@launch
                }
                crossfadeController.start(
                    nextSong = nextSong,
                    outgoingSong = player.currentSong.value,
                    positionMs = player.nextPlaybackPositionMs,
                    durationMs = player.nextPlaybackDurationMs,
                )
                val playbackActive =
                    combine(player.wantsPlaybackState, player.isPlaying, player.playbackStateFlow) { requested, playing, state ->
                        requested && (playing || state == Player.STATE_ENDED)
                    }
                crossfadeFramesActive = true
                runCrossfadeFrames(playbackActive) {
                    if (AndroidDeviceConnect.manager.remote.isFollowing || AndroidListenTogetherManager.isGuestPlaybackLocked) {
                        cancelAndroidCrossfade()
                        cancelNextTrackPreload()
                        return@launch
                    }
                    if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token)) {
                        val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                        player.setTransitionVolume(100f)
                        player.clearDjTransition()
                        crossfadeFramesActive = false
                        crossfadeController.cancel()
                        crossfadeCompletionGuard.clear()
                        cancelNextTrackPreload()
                        isCrossfading = false
                        crossfadeJob = null
                        if (advanceAfterAbort) onAdvance()
                        return@launch
                    }
                    progress =
                        maxOf(
                            progress,
                            playbackCrossfadeProgress(
                                startPositionMs,
                                blendEndPositionMs,
                                player.getRealtimePositionMs(),
                                outgoingHasEnded = crossfadeCompletionGuard.hasConsumedCompletion,
                            ),
                        )
                    val djActive = Settings.shared.djModeEnabled
                    crossfadeSkip?.let {
                        progress =
                            maxOf(
                                progress,
                                it.progress(player.nextPlaybackPositionMs, playing = true, clockSpeed = player.playbackSpeed.value),
                            )
                    }
                    val playingMix = (mix ?: blend)?.takeIf { crossfadeSkip == null }
                    val shaped = playingMix != null && player.setDjTimedMix(playingMix)
                    if (playingMix == null || !shaped) {
                        player.setCrossfadeProgress(progress, blendEndPositionMs - startPositionMs)
                    } else if (!dropHeard && player.getRealtimePositionMs() >= playingMix.outDropMs) {
                        dropHeard = true
                        DjDiagnostics.log {
                            val errorMs =
                                playingMix.syncErrorMs(
                                    player.getRealtimePositionMs().toDouble(),
                                    player.nextPlaybackPositionMs.toDouble(),
                                )
                            "${playingMix.mode} drop: next track ${errorMs.roundToInt()}ms behind the beat"
                        }
                    }
                    if (djActive && mix == null && !shaped) {
                        // Bass swap keeps only one bassline at a time; the outgoing track is also high-passed
                        // so it thins and lifts away as it leaves. The brain may enable only some of these.
                        val plan = djTransitionPlan
                        val bassSwap = plan == null || DjEffect.BASS_SWAP in plan.effects
                        val filterOut = plan == null || DjEffect.FILTER_OUT in plan.effects
                        val (outgoingLowDb, incomingLowDb) = djBassSwapGainsDb(progress, cutDb = DJ_BASS_SWAP_CUT_DB)
                        val highPassHz =
                            if (filterOut) {
                                djOutgoingHighPassHz(progress, maxHz = DJ_FILTER_OUT_MAX_HZ, startAt = DJ_FILTER_OUT_START)
                            } else {
                                0f
                            }
                        player.setDjTransitionOutgoing(if (bassSwap) outgoingLowDb else 0f, highPassHz)
                        player.setDjTransitionIncoming(if (bassSwap) incomingLowDb else 0f)
                    }
                    crossfadeController.update(
                        progress = progress,
                        positionMs = player.nextPlaybackPositionMs,
                        durationMs = player.nextPlaybackDurationMs,
                    )
                    progress < 1f
                }
                crossfadeController.complete()
                djBeatmatchJob?.cancel()
                crossfadeFramesActive = false
                crossfadeSkip = null
                var advanceAfterAbort = false
                if (
                    expectedInstanceId == player.currentPlaybackInstanceId && isPreloadedPlaybackModeCurrent() &&
                    player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    nextTrackPreloadJob?.cancel()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                    djNextTrackMoved = false
                    djRunUpStarted = false
                    if (Settings.shared.djModeEnabled) DjDiagnostics.log { "transition done: incoming promoted" }
                    djRecentModes.addLast(mix?.mode ?: DjMixMode.BLEND)
                    while (djRecentModes.size > DJ_RECENT_MODES_MAX) djRecentModes.removeFirst()
                    if (mix != null) {
                        // After the drop, so the announcer does not talk over the moment the mix was built for.
                        speakDjLine(nextSong)
                    }
                    // The promoted track inherited the incoming's beatmatched rate; ease it back to normal.
                    djAppliedBeatmatchSpeed?.let { glideBeatmatchBack(it) }
                } else {
                    crossfadeController.cancel()
                    advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    cancelNextTrackPreload(resetAttempt = false)
                    if (Settings.shared.djModeEnabled) DjDiagnostics.log { "transition failed: incoming not promoted, skipping ahead" }
                    djAppliedBeatmatchSpeed = null
                    if (!advanceAfterAbort && expectedInstanceId == player.currentPlaybackInstanceId) player.skipToNext()
                }
                player.clearDjTransition()
                isCrossfading = false
                crossfadeJob = null
                if (advanceAfterAbort) onAdvance()
            }
    }

    // Phase Voz: speak the planned line, but only when it was written for this very track and no other line is still
    // speaking, so the voice never describes the wrong track or talks over itself. Fire-and-forget so it never blocks
    // or delays the blend.
    private fun speakDjLine(nextSong: SongItem) {
        val narration = djNarration
        djNarration = null
        val willSpeak = narration != null && djNarrationSongId == nextSong.id && !djVoiceSpeaking
        if (Settings.shared.djVoiceEnabled) {
            djSilentTransitions = if (willSpeak) 0 else djSilentTransitions + 1
            DjDiagnostics.log {
                val why =
                    when {
                        willSpeak -> "speaking ${narration?.text?.length ?: 0} chars"
                        narration == null -> "no line ready"
                        djNarrationSongId != nextSong.id -> "line was written for another track"
                        else -> "previous line still speaking"
                    }
                "voice decision: $why, silent streak=$djSilentTransitions"
            }
        }
        if (willSpeak && narration != null) {
            djVoiceSpeaking = true
            scope.launch {
                try {
                    djVoiceAnnouncer?.announce(narration.text, narration.voiceId, narration.volume)
                } finally {
                    djVoiceSpeaking = false
                }
            }
        }
    }

    // DJ beatmatch (Phase A2): when both beats are steady and close, speed the incoming to match. Reuses the
    // tempos measured for the beat alignment (Phase A4) instead of decoding again. The pitch stays put, so two tracks
    // measured to be in key still are. Falls back to the plain equal-power blend when detection is unsure.
    private fun startDjBeatmatch() {
        djBeatmatchJob?.cancel()
        djAppliedBeatmatchSpeed = null
        if (djTransitionPlan?.beatmatch == false) {
            DjDiagnostics.log { "beatmatch skipped: the AI plan vetoed it" }
            return
        }
        djBeatmatchJob =
            scope.launch {
                awaitDjAnalysis()
                val out =
                    djOutgoingEndPhase ?: run {
                        DjDiagnostics.log { "beatmatch skipped: outgoing tempo not measured, $djOutgoingNote" }
                        return@launch
                    }
                val inc =
                    djIncomingStartPhase ?: run {
                        DjDiagnostics.log { "beatmatch skipped: incoming tempo not measured, $djIncomingNote" }
                        return@launch
                    }
                if (out.confidence < DJ_BEAT_CONFIDENCE || inc.confidence < DJ_BEAT_CONFIDENCE) {
                    DjDiagnostics.log { "beatmatch skipped: beat confidence out=${out.confidence} in=${inc.confidence}" }
                    return@launch
                }
                val speed =
                    beatmatchSpeed(out.bpm, inc.bpm) ?: run {
                        DjDiagnostics.log { "beatmatch skipped: tempos too far apart (${out.bpm} vs ${inc.bpm} BPM)" }
                        return@launch
                    }
                if (!isCrossfading) return@launch
                player.setNextPlaybackBeatmatch(speed)
                djAppliedBeatmatchSpeed = speed
                DjDiagnostics.log { "beatmatch applied: incoming speed x$speed (${out.bpm} vs ${inc.bpm} BPM)" }
            }
    }

    // The brain may shorten the blend (never lengthen past the user's setting).
    private fun djBlendMs(): Long {
        val userBlendSec = Settings.shared.djBlendDuration
        val blendSec = djTransitionPlan?.blendSeconds?.toFloat()?.coerceIn(0f, userBlendSec) ?: userBlendSec
        return (blendSec * 1000f).toLong()
    }

    // DJ beat alignment (Phase A4): hold the incoming track back by up to one beat so that the bar where its kick takes
    // over lands on the outgoing track's beat grid, instead of at an arbitrary point. At that bar and not at the start,
    // because tracks whose tempos were not matched have drifted apart by then. Uses the phases measured during preload;
    // skips silently when the beats are not confident enough to trust. Returns the position of that bar.
    private suspend fun alignIncomingDownbeat(): Double? {
        awaitDjAnalysis()
        val outgoing = djOutgoingAnalysis ?: return null
        val incoming = djIncomingAnalysis ?: return null
        val outPhase = outgoing.tempo ?: return null
        val inPhase = incoming.tempo ?: return null
        if (outPhase.confidence < DJ_BEAT_CONFIDENCE || inPhase.confidence < DJ_BEAT_CONFIDENCE) return null
        if (outPhase.bpm <= 0f) return null
        val speed = djAppliedBeatmatchSpeed ?: 1f
        val positionMs = player.getRealtimePositionMs()
        val blend =
            layeredBlend(
                outgoing = outgoing,
                incoming = incoming,
                outPositionMs = positionMs.toDouble(),
                inPositionMs = 0.0,
                durationMs = minOf(djBlendMs(), player.duration.value - positionMs).coerceAtLeast(1L).toDouble(),
                speed = speed,
            )
        if (!blend.onBeat) return null
        val periodMs = 60_000f / outPhase.bpm
        val alignMs =
            beatAlignDelayMs(
                outgoingWindowStartMs = outgoing.startMs.toFloat(),
                outgoingBeatPhaseMs = outPhase.beatPhaseMs,
                // The incoming track is only heard some time after it is told to start.
                outgoingPositionMs = positionMs.toFloat() + djStartLatencyMs.toFloat(),
                incomingBeatPhaseMs = blend.inDropMs.toFloat(),
                incomingSpeed = speed,
                periodMs = periodMs,
            )
        if (alignMs != null && alignMs.isFinite() && alignMs >= 1f && alignMs < periodMs) {
            DjDiagnostics.log { "downbeat align: holding incoming ${alignMs.toLong()}ms" }
            delay(alignMs.toLong())
        }
        return blend.inDropMs
    }

    // What remains between the drop and the outgoing beat comes from how long the start really took, so the next one is closer.
    private fun learnStartLatency(blend: DjTimedMix) {
        val beat = djOutgoingAnalysis?.grid ?: return
        val lateMs = (blend.outDropMs - beat.firstDownbeatMs + beat.beatMs / 2).mod(beat.beatMs) - beat.beatMs / 2
        DjDiagnostics.log { "blend sync: the drop is ${lateMs.roundToInt()}ms behind the outgoing beat" }
        djStartLatencyMs = (djStartLatencyMs + lateMs / 2).coerceIn(0.0, DJ_MAX_START_LATENCY_MS)
    }

    // Always decodes on the IO dispatcher: MediaCodec probing is heavy and must never run on the caller's
    // thread (the player scope is the main thread, where it would freeze the UI and trip an ANR). A window is decoded
    // once per session: a song that is reordered, preloaded again or was a candidate before reuses its result.
    private suspend fun analyzeTrack(
        resource: PlaybackResource,
        startMs: Long,
        windowMs: Long,
        onNote: (String) -> Unit = {},
    ): DjTrackAnalysis? {
        val key = "${resource.videoId}@$startMs+$windowMs"
        djAnalyses[key]?.let {
            onNote("measured earlier")
            return it
        }
        onNote("waiting for another measurement to finish")
        var problem: String? = null
        val analysis =
            withContext(Dispatchers.IO) {
                djProbeMutex.withLock {
                    ensureActive()
                    onNote("still being measured")
                    val probe =
                        MediaCodecPcmProbe.open(context, resource, GlobalYouTube.client) { problem = describeProbeError(it) }
                    if (probe == null) {
                        problem = "could not open it (${problem ?: "no readable audio"})"
                        return@withLock null
                    }
                    try {
                        analyzeDjTrack(probe, startMs, windowMs, keepGoing = { isActive }).also {
                            if (it?.grid != null) return@also
                            val cause = probe.streamFailure?.let(::describeProbeError)
                            problem = if (it == null) "too little audio decoded (${cause ?: "no stream error"})" else "no steady beat"
                        }
                    } catch (error: Exception) {
                        problem = describeProbeError(error)
                        null
                    } finally {
                        probe.close()
                    }
                }
            }
        val outcome = problem ?: "measured"
        onNote(outcome)
        if (problem != null) DjDiagnostics.log { "analysis of $key: $outcome" }
        if (analysis != null) {
            djAnalyses[key] = analysis
            while (djAnalyses.size > DJ_ANALYSIS_CACHE_MAX) djAnalyses.remove(djAnalyses.keys.first())
        }
        return analysis
    }

    // Stream errors can quote signed media URLs, which do not belong in a log.
    private fun describeProbeError(error: Throwable): String =
        generateSequence(error) { it.cause }
            .take(3)
            .joinToString(" < ") { DjDiagnostics.describeError(it).replace(DJ_URL, "url") }

    // DJ set ordering (Phase A5 / C1): measure this track's tempo, then reorder the upcoming queue so the next
    // track is the most beatmatchable one. Each candidate's BPM is measured at most once (cached per video).
    // When nothing upcoming is tempo-compatible, the brain picks by energy/genre so the set still flows.
    private suspend fun orderUpcomingSet(
        resource: PlaybackResource,
        currentSong: SongItem?,
    ) {
        if (!Settings.shared.djAiEnabled) return
        val analysis = analyzeTrack(resource, 0L, DJ_ANALYSIS_WINDOW_MS)
        val tempo = analysis?.tempo
        val currentBpm = tempo?.bpm?.takeIf { it > 0f } ?: return
        val snapshot = player.queueState.value
        val upcoming =
            snapshot.entries
                .drop(snapshot.currentIndex + 1)
                .filterNot { isHeldForAcapella(it.song.id) }
                .take(DJ_NEXT_CANDIDATE_WINDOW)
        if (upcoming.size < 2) return
        var probed = 0
        var bestSongId: String? = null
        var bestDistance = Float.MAX_VALUE
        var bestInKey = false
        for (entry in upcoming) {
            var candidate = djAnalyses["${entry.song.id}@0+$DJ_ANALYSIS_WINDOW_MS"]
            if (candidate == null && probed < DJ_NEXT_ANALYZE_MAX) {
                probed++
                val candResource = withContext(Dispatchers.IO) { fetchPlaybackResource(entry.song, false, false) }
                candidate = candResource?.let { analyzeTrack(it, 0L, DJ_ANALYSIS_WINDOW_MS) }
            }
            val distance = candidate?.tempo?.let { tempoFoldDistance(currentBpm, it.bpm) } ?: continue
            if (distance > DJ_TEMPO_MIX_TOLERANCE) continue
            // Any tempo inside the tolerance can be matched, but a key cannot, so among those the key decides first.
            val currentKey = analysis.key
            val candidateKey = candidate.key
            val inKey = currentKey != null && candidateKey != null && camelotCompatible(currentKey, candidateKey)
            if (bestSongId == null || (inKey && !bestInKey) || (inKey == bestInKey && distance < bestDistance)) {
                bestDistance = distance
                bestSongId = entry.song.id
                bestInKey = inKey
            }
        }
        // The search takes seconds, in which a mix may have been planned with the song it found.
        if (bestSongId != null && isHeldForAcapella(bestSongId)) return
        if (bestSongId != null) {
            DjDiagnostics.log {
                "set order: moved $bestSongId next by tempo (current $currentBpm BPM, distance $bestDistance, in key=$bestInKey)"
            }
            moveToNextSlot(bestSongId)
        } else {
            Settings.shared.djAiCredentials()?.let { credentials ->
                val current =
                    DjTrackHands(
                        title = currentSong?.title ?: (resource.videoId ?: ""),
                        artist = currentSong?.artists?.firstOrNull()?.name,
                        bpm = tempo?.bpm,
                        bpmConfidence = tempo?.confidence,
                        camelot = null,
                        keyConfidence = null,
                        durationMs = currentSong?.duration,
                    )
                val candidates =
                    upcoming.map { entry ->
                        DjCandidate(
                            entry.song.id,
                            entry.song.title,
                            entry.song.artists
                                .firstOrNull()
                                ?.name,
                        )
                    }
                val chosenId = withContext(Dispatchers.IO) { djAiSetOracle.chooseNextTrack(current, candidates, credentials) }
                DjDiagnostics.log { "set order: AI picked ${chosenId ?: "nothing"} among ${candidates.size}" }
                if (chosenId != null && !isHeldForAcapella(chosenId)) {
                    moveToNextSlot(chosenId)
                }
            }
        }
    }

    private fun isHeldForAcapella(songId: String) = Settings.shared.djStemsEnabled && djAcapellaPlanner.isPlanned(songId)

    // Gives the songs of the planned acapellas their place, now that a song starts. True when that settles which one is next:
    // the partner of the current voice, or the voice of a finished mix whose turn has come. Otherwise others play first.
    private suspend fun placePlannedSongs(): Boolean {
        while (isCrossfading) delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
        djAcapellaPlanner.planFor(player.currentSong.value?.id)?.let { plan ->
            DjDiagnostics.log { "acapella turn: ${plan.voice.id} is playing, ${plan.base.id} goes next" }
            moveToNextSlot(plan.base.id)
            return true
        }
        djAcapellaPlanner.dueMix()?.let { plan ->
            DjDiagnostics.log { "acapella turn: ${plan.voice.id} goes next and ${plan.base.id} after it" }
            moveToNextSlot(plan.base.id)
            moveToNextSlot(plan.voice.id)
            return true
        }
        val upcoming = player.queueState.value.let { state -> state.entries.drop(state.currentIndex + 1).map { it.song.id } }
        if (upcoming.firstOrNull()?.let(::isHeldForAcapella) == true) {
            upcoming.firstOrNull { !isHeldForAcapella(it) }?.let { other ->
                DjDiagnostics.log { "acapella turn: ${upcoming.first()} waits for its mix, $other plays first" }
                moveToNextSlot(other)
            }
        }
        return false
    }

    private fun moveToNextSlot(songId: String) {
        // Changing the next track under a running mix would cut it off.
        if (isCrossfading) return
        val latest = player.queueState.value
        val nextSlot = latest.currentIndex + 1
        val fromIndex = (nextSlot..latest.entries.lastIndex).firstOrNull { latest.entries[it].song.id == songId } ?: return
        if (fromIndex > nextSlot) player.moveQueueItem(fromIndex, nextSlot)
    }

    private fun tempoFoldDistance(
        current: Float,
        candidate: Float,
    ): Float {
        if (current <= 0f || candidate <= 0f) return Float.MAX_VALUE
        var folded = candidate
        while (folded < current / 1.414f) folded *= 2f
        while (folded > current * 1.414f) folded /= 2f
        return abs(folded - current) / current
    }

    // DJ brain (Phase A5): ask the AI oracle how to mix the preloaded track in — blend length, whether to
    // beatmatch, which effects, whether to cut early — reusing the tempos measured for the alignment. Runs off
    // the critical path during preload so the plan is ready when the transition fires. Logs only for now where
    // it cannot act yet; the crossfade reads [djTransitionPlan] to narrow the blend, veto the beatmatch and
    // gate the effects.
    private suspend fun computeDjTransitionPlan(possibleModes: List<DjMixMode>) {
        djTransitionPlan = null
        if (!Settings.shared.djAiEnabled) {
            DjDiagnostics.log { "AI plan skipped: AI brain is off" }
            return
        }
        val credentials =
            Settings.shared.djAiCredentials() ?: run {
                DjDiagnostics.log { "AI plan skipped: no usable AI provider or key" }
                return
            }
        val out = djOutgoingEndPhase
        val inc = djIncomingStartPhase
        val currentSong = player.currentSong.value
        val nextSong = nextTrackPreloadSong
        val outKey = djOutgoingAnalysis?.key
        val inKey = djIncomingAnalysis?.key
        // The outgoing length is the live playback duration (ms); the incoming length comes from the preloaded
        // resource (seconds → ms). Without a real length the brain cannot place a cut and skips every early cut.
        val outgoingDurationMs = player.duration.value.takeIf { it > 0L }
        val incomingDurationMs = nextTrackPreloadResource?.durationSeconds?.takeIf { it > 0L }?.times(1000L)
        val outHands =
            DjTrackHands(
                title = currentSong?.title ?: "",
                artist = currentSong?.artists?.firstOrNull()?.name,
                bpm = out?.bpm,
                bpmConfidence = out?.confidence,
                camelot = outKey?.camelot,
                keyConfidence = outKey?.confidence,
                durationMs = outgoingDurationMs,
            )
        val inHands =
            DjTrackHands(
                title = nextSong?.title ?: "",
                artist = nextSong?.artists?.firstOrNull()?.name,
                bpm = inc?.bpm,
                bpmConfidence = inc?.confidence,
                camelot = inKey?.camelot,
                keyConfidence = inKey?.confidence,
                durationMs = incomingDurationMs,
            )
        val compat = mixCompatibility(out, outKey, inc, inKey).summary
        val maxBlend = Settings.shared.djBlendDuration.toInt()
        // Test mode asks the brain to be bold so the smart cut (cutEarly) actually fires and can be heard.
        val bold = Settings.shared.djTestModeEnabled
        val plan =
            withTimeoutOrNull(DJ_AI_PLAN_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    djAiSetOracle.planTransition(
                        outgoing = outHands,
                        incoming = inHands,
                        compatibilitySummary = compat,
                        maxBlendSeconds = maxBlend,
                        credentials = credentials,
                        bold = bold,
                        specialModes = possibleModes,
                        recentModes = djRecentModes.toList(),
                    )
                }
            }
        djTransitionPlan = plan
        DjDiagnostics.log {
            plan?.let {
                "AI plan: blend=${it.blendSeconds}s beatmatch=${it.beatmatch} key=${it.matchKey} effects=${it.effects} " +
                    "cut=${it.cutEarly}@${it.cutAtSeconds}s mode=${it.mode ?: "not asked"}"
            } ?: "AI plan: none, DSP defaults apply"
        }
    }

    // DJ mode (Phase Voz): write the short spoken line for the upcoming track, off the critical path during
    // preload, so it is ready to speak the moment the blend fires. Independent of the DSP plan: it only needs
    // the incoming track name, not its tempo/key analysis.
    private suspend fun prepareDjNarration(
        incoming: DjTrackHands,
        incomingSongId: String?,
        credentials: DjAiCredentials,
        lyricsExcerpt: String?,
    ): Result<DjNarration?>? {
        val announcer = djVoiceAnnouncer ?: return null
        if (djVoices.isEmpty()) djVoices = announcer.availableVoices()
        if (djVoices.isEmpty()) {
            DjDiagnostics.log { "voice line skipped: the ElevenLabs account returned no voices" }
            return null
        }
        val mustSpeak = djSilentTransitions >= DJ_MAX_SILENT_TRANSITIONS
        val outgoing = player.currentSong.value
        val narration =
            djAiSetOracle.narrateTransition(
                incoming = incoming,
                recentTitles = djRecentTitles(outgoing),
                timeContext = djTimeContext(),
                language = djVoiceLanguage(),
                voices = djVoices,
                credentials = credentials,
                bold = Settings.shared.djTestModeEnabled,
                lastVoiceId = djLastVoiceId,
                recentLines = djRecentLines.toList(),
                lyricsExcerpt = lyricsExcerpt,
                mustSpeak = mustSpeak,
            ) ?: run {
                DjDiagnostics.log { "voice line: AI chose silence or failed (mustSpeak=$mustSpeak) for $incomingSongId" }
                return Result.success(null)
            }
        // Enforce variety: rotate through all available voices instead of letting the brain settle on a few.
        // If the picked voice was used recently, swap it for one that was not, so the voice clearly changes.
        val recent = djRecentVoiceIds.toSet()
        val voiceId =
            if (narration.voiceId !in recent) {
                narration.voiceId
            } else {
                djVoices.map { it.id }.firstOrNull { it !in recent } ?: narration.voiceId
            }
        val line = narration.copy(voiceId = voiceId)
        DjDiagnostics.log {
            "voice line ready for $incomingSongId: ${narration.text.length} chars, voice=$voiceId, ${line.volume.id}, mustSpeak=$mustSpeak"
        }
        djLastVoiceId = voiceId
        djRecentVoiceIds.addLast(voiceId)
        val recentVoiceCap = (djVoices.size - 1).coerceIn(1, DJ_RECENT_VOICES_MAX)
        while (djRecentVoiceIds.size > recentVoiceCap) djRecentVoiceIds.removeFirst()
        djRecentLines.addLast(narration.text)
        while (djRecentLines.size > DJ_RECENT_LINES_MAX) djRecentLines.removeFirst()
        return Result.success(line)
    }

    // DJ mode (Phase Voz): the DJ speaks in the app's language, derived from the default locale (set from the
    // app-language setting, or the system locale when SYSTEM). The English display name goes to the LLM as the
    // target language, never shown to the user.
    private fun djVoiceLanguage(): String {
        val locale = Locale.getDefault()
        return locale.getDisplayLanguage(Locale.ENGLISH).ifBlank { locale.toLanguageTag() }
    }

    // DJ mode (Phase Voz): a factual moment for the announcer to riff on. Month rather than season, since the
    // hemisphere is unknown; the brain phrases it naturally in the target language.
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

    // DJ mode (Phase Voz): a few recently played titles so the announcer can match the set's vibe.
    private fun djRecentTitles(outgoing: SongItem?): List<String> {
        val state = player.queueState.value
        val played =
            state.entries
                .take((state.currentIndex + 1).coerceAtLeast(0))
                .takeLast(DJ_RECENT_TITLES_MAX)
                .map { it.song.titleWithArtist() }
        return (played + listOfNotNull(outgoing?.titleWithArtist())).distinct().takeLast(DJ_RECENT_TITLES_MAX)
    }

    private fun SongItem.titleWithArtist(): String {
        val artist = artists.joinToString(", ") { it.name }.ifBlank { null }
        return if (artist == null) title else "$title by $artist"
    }

    private var djApproachLogKey: String? = null

    // Logs the state that decides whether the DJ blend can start, once per change, while a track nears its end.
    private fun logDjApproach(
        songId: String?,
        crossfadeDurationMs: Long,
        isPlaying: Boolean,
        isGapless: Boolean,
        stopAfterCurrentSong: Boolean,
    ) {
        if (DjDiagnostics.sink == null) return
        val preloaded = nextTrackPreloadToken != null
        val key = "$songId|$crossfadeDurationMs|$isPlaying|$isGapless|$isCrossfading|$preloaded|$stopAfterCurrentSong"
        if (key == djApproachLogKey) return
        djApproachLogKey = key
        DjDiagnostics.log {
            "approach song=$songId blendMs=$crossfadeDurationMs playing=$isPlaying gapless=$isGapless " +
                "crossfading=$isCrossfading preloaded=$preloaded stopAfter=$stopAfterCurrentSong repeat=${queue.repeatMode.value}"
        }
    }

    private fun describeTempo(tempo: TempoEstimate?): String =
        tempo?.let { "${it.bpm.roundToInt()} BPM (${(it.confidence * 100).roundToInt()}%)" } ?: "none"

    private fun describeKey(key: KeyEstimate?): String = key?.let { "${it.camelot} (${(it.confidence * 100).roundToInt()}%)" } ?: "none"

    private suspend fun glideBeatmatchBack(fromSpeed: Float) {
        val target = player.playbackSpeed()
        if (fromSpeed != target) {
            for (i in 1..DJ_GLIDE_STEPS) {
                val t = i / DJ_GLIDE_STEPS.toFloat()
                val eased = t * t * (3f - 2f * t)
                player.setCurrentPlaybackBeatmatchTransient(fromSpeed + (target - fromSpeed) * eased)
                delay(DJ_GLIDE_TOTAL_MS / DJ_GLIDE_STEPS)
            }
            player.setCurrentPlaybackBeatmatchTransient(target)
        }
        djAppliedBeatmatchSpeed = null
    }

    // Skipping during an audible fade finishes it quickly and keeps the incoming track playing instead of restarting it.
    private fun finishCrossfadeForSkip(): Boolean {
        val state = crossfadeController.state.value ?: return false
        if (!crossfadeFramesActive || crossfadeJob?.isActive != true || !player.isPlaying.value || state.progress >= 1f) return false
        // The incoming position only advances while audio plays, so pauses and late frames cannot skew the skip ramp.
        if (crossfadeSkip == null) crossfadeSkip = PlaybackCrossfadeSkip(state.progress, player.nextPlaybackPositionMs)
        return true
    }

    fun cancelAndroidCrossfade() {
        crossfadeJob?.cancel()
        crossfadeJob = null
        clearTimedMix()
        djNextTrackMoved = false
        djRunUpStarted = false
        djBeatmatchJob?.cancel()
        djAppliedBeatmatchSpeed = null
        player.clearDjTransition()
        crossfadeFramesActive = false
        crossfadeSkip = null
        crossfadeController.cancel()
        crossfadeCompletionGuard.clear()
        player.cancelNext()
        isCrossfading = false
    }

    fun cancelSongCache() {
        queuePreCacheScheduler.cancel()
    }

    // A song still fading out stays deferred until its tail's playback time has been counted.
    private fun activeSabrCacheIds(): Set<String> =
        activeSabrCacheTargets(
            current = player.currentPlaybackResource.value,
            currentSongId = player.currentSong.value?.id,
            playbackState = player.playbackStateFlow.value,
            preloaded = nextTrackPreloadResource,
            preloadedSongId = nextTrackPreloadToken?.queueSongId,
        ) + listOfNotNull(player.fadingOutSongId.value)

    fun scheduleQueuePreCache(sessionId: Long) {
        if (cacheQueueSessionId != sessionId) {
            cacheQueueSessionId = sessionId
            deferredSabrCacheSongs.clear()
            cacheRetryPolicy.reset()
        }
        if (Settings.shared.maxSongCacheSize == 0) {
            deferredSabrCacheSongs.clear()
            cancelSongCache()
            return
        }
        val currentResource = player.currentPlaybackResource.value
        val currentSong = player.currentSong.value
        pendingAutomaticCacheSongs.clear()
        automaticCacheTracks(currentSong, currentResource, player.isPlaying.value)
            .forEach { pendingAutomaticCacheSongs[it.id] = it }
        val targets = (deferredSabrCacheSongs.values + pendingAutomaticCacheSongs.values).distinctBy { it.id }
        if (targets.isEmpty()) return
        queuePreCacheScheduler.schedule {
            cacheQueueSequentially(
                targets = targets.filter { cacheRetryPolicy.canAttempt(it.id) },
                isCurrent = { sessionId == queue.queueSessionId },
                isCached = { id ->
                    audioCacheManager.isCached(id, readSpanProbe = true).also { cached ->
                        if (cached) {
                            audioCacheManager.sabrPlaybackCache.discard(id)
                            deferredSabrCacheSongs.remove(id)
                            pendingAutomaticCacheSongs.remove(id)
                            cacheRetryPolicy.succeeded(id)
                        }
                    }
                },
                cache = { song ->
                    if (!song.isLocal) {
                        cacheWhenSabrReleased(
                            song = song,
                            deferred = deferredSabrCacheSongs,
                            activeIds = ::activeSabrCacheIds,
                            resolve = {
                                val direct =
                                    player.currentPlaybackResource.value?.takeIf { it.videoId == song.id && !it.isSabr }
                                        ?: nextTrackPreloadResource?.takeIf { it.videoId == song.id && !it.isSabr }
                                val sabr = audioCacheManager.sabrPlaybackCache.candidate(song.id)
                                if (direct != null) {
                                    direct
                                } else if (sabr?.capture != null) {
                                    sabr.resource
                                } else if ((sabr != null || deferredSabrCacheSongs.containsKey(song.id)) &&
                                    sabr?.canDownload(Settings.shared.historyDuration) != true
                                ) {
                                    deferredSabrCacheSongs.remove(song.id)
                                    null
                                } else {
                                    fetchPlaybackResource(song, false, true).also { if (it == null) cacheRetryPolicy.failed(song.id) }
                                }
                            },
                            store = { resource ->
                                audioCacheManager.cacheSong(
                                    song = song,
                                    resource = resource,
                                    playbackInstanceId = player.currentPlaybackInstanceId,
                                    isCurrentSong = song.id == player.currentSong.value?.id,
                                )
                                audioCacheManager.isCached(resource.musicVideoId ?: song.id, readSpanProbe = true).also { cached ->
                                    if (cached) {
                                        pendingAutomaticCacheSongs.remove(song.id)
                                        cacheRetryPolicy.succeeded(song.id)
                                    } else if (resource.isSabr) {
                                        cacheRetryPolicy.failed(song.id)
                                    }
                                }
                            },
                        )
                    }
                },
                onFailure = { song, error ->
                    cacheRetryPolicy.failed(song.id)
                    Timber.tag(TAG).w(error, "Failed to cache song in queue: %s", song.id)
                },
            )
        }
    }

    fun consumeCrossfadeCompletion(completedPlaybackInstanceId: Long?): Boolean =
        crossfadeCompletionGuard.consume(completedPlaybackInstanceId)

    fun startPreloadedNextAtEof(completedPlaybackInstanceId: Long): Boolean {
        val token = nextTrackPreloadToken ?: return false
        if (!isPreloadedPlaybackModeCurrent()) {
            cancelNextTrackPreload()
            return false
        }
        if (nextTrackPreloadResource == null || nextTrackPreloadExpectedInstanceId != completedPlaybackInstanceId ||
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.id != token.queueSongId ||
            !player.isPreloadedPlaybackActive(token)
        ) {
            return false
        }
        player.setNextVolume(100f)
        return player.startNextPlayback().also { if (!it) player.setNextVolume(0f) }
    }

    fun consumePreloadedNext(completedPlaybackInstanceId: Long): Boolean {
        val token = nextTrackPreloadToken ?: return false
        val resource = nextTrackPreloadResource ?: return false
        if (!isPreloadedPlaybackModeCurrent() || nextTrackPreloadExpectedInstanceId != completedPlaybackInstanceId ||
            AndroidDeviceConnect.manager.remote.isFollowing || AndroidListenTogetherManager.isGuestPlaybackLocked
        ) {
            cancelNextTrackPreload()
            return false
        }
        // A skip during the set-up of a timed mix finds the next track moved to where the mix wanted it.
        if (djNextTrackMoved) abandonTimedMix()
        val swapped = player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
        endAutomix("the handover failed".takeUnless { swapped })
        // A render still running is for a change that has now happened.
        nextTrackPreloadJob?.cancel()
        nextTrackPreloadJob = null
        nextTrackPreloadToken = null
        nextTrackPreloadResource = null
        nextTrackPreloadSong = null
        nextTrackPreloadSourceSong = null
        nextTrackPreloadExpectedInstanceId = 0L
        nextTrackPreloadAudioQuality = null
        nextTrackPreloadAttempt = null
        if (swapped) crossfadeController.cancel() else player.cancelNext()
        return swapped
    }

    private fun isPreloadedPlaybackModeCurrent(): Boolean {
        val sourceSong = nextTrackPreloadSourceSong ?: return false
        if (SoundProof.matches(sourceSong) || nextTrackPreloadSong?.let { SoundProof.matches(it) } == true) return false
        val attempt = nextTrackPreloadAttempt ?: return false
        return isQueuePlaybackModeCurrent(
            song = sourceSong,
            requestedWantVideo = attempt.wantVideo,
            currentVideoViewerVisible = Settings.shared.videoViewerVisible,
            videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
        )
    }

    private fun preloadedQueueSongForPromotion(): SongItem? {
        val sourceSong = nextTrackPreloadSourceSong ?: return nextTrackPreloadSong
        val selectedSong = nextTrackPreloadSong ?: return null
        val queueSong =
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.takeIf { it.id == nextTrackPreloadToken?.queueSongId }
                ?.let(SongMetadataState::apply) ?: return selectedSong
        return mergeSelectedQueueSong(selectedSong, sourceSong, queueSong)
    }

    private fun isCurrentPreloadTarget(
        sessionId: Long,
        trigger: NextTrackPreloadTrigger,
        currentVideoId: String,
        nextSong: SongItem,
        wantVideo: Boolean,
    ): Boolean =
        !AndroidDeviceConnect.manager.remote.isFollowing &&
            !AndroidListenTogetherManager.isGuestPlaybackLocked &&
            sessionId == queue.queueSessionId &&
            trigger.invalidationGeneration == nextTrackPreloadInvalidation.value &&
            player.currentPlaybackInstanceId == trigger.currentPlaybackInstanceId &&
            player.currentPlaybackResource.value?.videoId == currentVideoId &&
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.id == nextSong.id &&
            shouldRequestQueueVideo(
                isVideoSong = nextSong.isVideoSong,
                isVideoModeActive = Settings.shared.videoViewerVisible,
                isLocal = nextSong.isLocal || nextSong.id.startsWith("local_"),
                isPodcast = nextSong.isPodcast,
                videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
            ) == wantVideo

    private class ArmedAutomix(
        val token: AndroidPlaybackPlayer.PlaybackPreloadToken,
        val transition: AutomixTransition,
        val nextSong: SongItem,
        val originalDurationMs: Long,
    )

    internal data class NextTrackPreloadAttempt(
        val currentPlaybackInstanceId: Long,
        val nextVideoId: String,
        val wantVideo: Boolean,
    )
}

internal suspend fun cacheQueueSequentially(
    targets: List<SongItem>,
    isCurrent: () -> Boolean,
    isCached: suspend (String) -> Boolean,
    cache: suspend (SongItem) -> Unit,
    onFailure: (SongItem, Exception) -> Unit,
) {
    for (song in targets) {
        if (!isCurrent()) return
        try {
            if (!isCached(song.id)) cache(song)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onFailure(song, error)
        }
    }
}
