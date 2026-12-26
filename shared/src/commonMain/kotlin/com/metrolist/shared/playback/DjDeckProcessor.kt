/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow

/** The knobs of one deck at one moment of a [DjTimedMix]. */
class DjDeckState {
    var gain = 1f

    /** Low cut in Hz; 0 leaves the sound whole. */
    var highPassHz = 0f

    /** Gain in dB of the range around [midHz], to make room for the other track's melody. */
    var midDb = 0f
    var midHz = VOICE_HZ

    /** How much of the deck goes into the echo. */
    var echoSend = 0f

    /** How loud the echo is heard. */
    var echoReturn = 0f
}

/** Sets [state] to what the outgoing deck does at [mixMs] of [mix]. */
fun outgoingDeckState(
    mix: DjTimedMix,
    mixMs: Double,
    state: DjDeckState,
) {
    val beat = mixMs / mix.beatMs
    if (mix.mode == DjMixMode.BLEND) {
        val swapped = swapped(mix, mixMs)
        val leaving = ramp(beat, 0.0, mix.tailBeats.toDouble())
        val crowded = ramp(beat, -mix.buildBeats.toDouble(), 1.0)
        // Full until the body of the incoming track needs room, then without its kick and bass, thinner and thinner.
        state.gain = (1f - (1f - SHARED_LEVEL) * crowded) * cos(leaving * PI.toFloat() / 2)
        state.midDb = SHARED_MID_DB * crowded
        state.highPassHz =
            if (swapped <= 0f) 0f else maxOf(sweep(OUTGOING_LOW_HZ, BODY_HZ, swapped), sweep(BODY_HZ, OUTGOING_HIGH_HZ, leaving))
        state.echoSend = 0f
        state.echoReturn = 0f
        return
    }
    val acapella = mix.mode == DjMixMode.ACAPELLA
    val layered = mix.layerBeats > 0 && !acapella
    // One beat before the drop the track itself stops and only its echo is left hanging.
    val cut = -1.0
    state.gain =
        when {
            beat >= cut -> 1f - ramp(mixMs, cut * mix.beatMs, CUT_MS)
            layered -> 1f - 0.15f * ramp(beat, -mix.layerBeats.toDouble(), 4.0)
            else -> 1f
        }
    val rise = ramp(beat, -mix.buildBeats.toDouble(), mix.buildBeats - 1.0)
    state.midDb = if (layered) -9f * ramp(beat, -mix.layerBeats.toDouble(), 4.0) else 0f
    state.highPassHz = if (rise <= 0f) 0f else sweep(OUTGOING_LOW_HZ, OUTGOING_HIGH_HZ, rise)
    if (acapella) {
        // The voice gets louder and loses what is below it while its music fades away, so that no moment gives the change away.
        val fadeMs = maxOf(mix.fadeBeats * mix.beatMs, OPEN_MS)
        val alone = ramp(mixMs, mix.layerStartMs - DECK_LEAD_MS - (if (mix.fadeBeats > 0) fadeMs else 0.0), fadeMs)
        state.gain *= 1f + (mix.voiceGain - 1f) * alone
        // Whoever listens to the voice alone wants to hear what the separation left in it.
        state.highPassHz = if (mix.voiceAlone || alone <= 0f) 0f else sweep(OUTGOING_LOW_HZ, VOICE_LOW_HZ, alone)
    }
    state.echoSend = if (beat >= cut - 1.0) 1f else 0f
    // The echo builds up unheard during the last beat and appears as the track is cut, then dies out by the end.
    state.echoReturn = ECHO_LEVEL * ramp(mixMs, cut * mix.beatMs - CUT_MS, CUT_MS) * (1f - ramp(beat, mix.tailBeats - 2.0, 2.0))
}

/** Sets [state] to what the incoming deck does at [mixMs] of [mix]. */
fun incomingDeckState(
    mix: DjTimedMix,
    mixMs: Double,
    state: DjDeckState,
) {
    state.midDb = 0f
    state.echoSend = 0f
    state.echoReturn = 0f
    // The beat is measured where the hit rises, so opening a little earlier keeps its attack.
    val dropped = ramp(mixMs, -DECK_LEAD_MS, OPEN_MS)
    if (mix.layerBeats == 0 || mix.voiceAlone) {
        state.gain = dropped
        state.highPassHz = 0f
        return
    }
    val beat = mixMs / mix.beatMs
    if (mix.mode == DjMixMode.BLEND) {
        // The hats first, then down to the snare and the melody, and the kick and the bass on the beat of the drop.
        val swapped = swapped(mix, mixMs)
        val hats = HATS_LEVEL * ramp(beat, -mix.layerBeats.toDouble(), minOf(2.0, mix.layerBeats / 2.0))
        val body = ramp(beat, -mix.buildBeats - 1.0, 1.0)
        val before = hats + (SHARED_LEVEL - hats) * body
        state.gain = before + (1f - before) * swapped
        state.highPassHz =
            when {
                swapped >= 1f -> 0f
                swapped > 0f -> sweep(BODY_HZ, OUTGOING_LOW_HZ, swapped)
                else -> sweep(HATS_HZ, BODY_HZ, body)
            }
        return
    }
    if (mix.mode == DjMixMode.ACAPELLA) {
        if (mixMs < mix.layerStartMs - DECK_LEAD_MS) {
            // Its hats play along with the outgoing drums and open up in the last bar, before the music takes over.
            val layer = -mix.layerBeats.toDouble()
            state.gain = if (mix.introBeats == 0) 0f else HATS_LEVEL * ramp(beat, layer - mix.introBeats, 2.0)
            state.highPassHz = sweep(HATS_HZ, SNARE_HZ, ramp(beat, layer - 4.0, 2.0))
            return
        }
        // The music comes in with its kick and bass, because the outgoing track has just let go of its own, and thins out before
        // the drop.
        state.gain =
            (mix.musicGain + (1f - mix.musicGain) * dropped) *
            ramp(mixMs, mix.layerStartMs - DECK_LEAD_MS, OPEN_MS).coerceAtLeast(if (mix.introBeats > 0) HATS_LEVEL else 0f)
        if (mix.rhythmOnly && dropped <= 0f) {
            state.midDb = RHYTHM_MID_DB
            state.midHz = CHORDS_HZ
        }
        val thin = ramp(beat, -mix.buildBeats.toDouble(), mix.buildBeats.toDouble())
        state.highPassHz = if (dropped >= 1f || thin <= 0f) 0f else sweep(OUTGOING_LOW_HZ, MUSIC_HIGH_HZ, thin)
        return
    }
    val layerStart = -mix.layerBeats.toDouble()
    val layerGain = LAYER_LEVEL * ramp(beat, layerStart - 0.05, 1.0)
    state.gain = layerGain + (1f - layerGain) * dropped
    val rise = ramp(beat, -mix.buildBeats.toDouble(), mix.buildBeats.toDouble())
    val opening = sweep(HATS_HZ, INCOMING_LOW_HZ, ramp(beat, layerStart, 4.0))
    state.highPassHz = if (dropped >= 1f) 0f else maxOf(opening, sweep(INCOMING_LOW_HZ, INCOMING_HIGH_HZ, rise))
}

/** How far the kick and the bass of a blend have changed hands: at once on a beat, gradually where none was found. */
private fun swapped(
    mix: DjTimedMix,
    mixMs: Double,
): Float = if (mix.onBeat) ramp(mixMs, -DECK_LEAD_MS, OPEN_MS) else ramp(mixMs, -mix.beatMs, 2 * mix.beatMs)

/** 0 before [start], 1 once [length] has passed, straight in between. */
private fun ramp(
    at: Double,
    start: Double,
    length: Double,
): Float = ((at - start) / length).coerceIn(0.0, 1.0).toFloat()

private fun sweep(
    fromHz: Float,
    toHz: Float,
    amount: Float,
): Float = fromHz * (toHz / fromHz).pow(amount)

/**
 * Plays one deck of a [DjTimedMix]: level, low cut, voice cut and echo, all placed by mix time so they land on the
 * beat no matter how much audio is already queued for output. Not thread-safe.
 */
class DjDeckProcessor(
    val mix: DjTimedMix,
    private val incoming: Boolean,
    private val sampleRate: Int,
    private val channels: Int,
) {
    private val state = DjDeckState()
    private val highPass = List(HIGH_PASS_QS.size) { Biquad(channels) }
    private val voice = Biquad(channels)
    private val echoCut = Biquad(channels)
    private val echo = FloatArray((mix.beatMs * ECHO_BEATS * sampleRate / 1_000).toInt().coerceAtLeast(1) * channels)
    private val echoDamp = FloatArray(channels)
    private var echoAt = 0
    private var gain = Float.NaN

    /** The level the last processed frame was played at, so a plain fade can take over from it without a jump. */
    val level: Float get() = if (gain.isNaN()) 1f else gain
    private var send = 0f
    private var ret = 0f
    private var filtered = 0f
    private var headroom = 1f
    private var dry = FloatArray(0)
    private var wet = FloatArray(0)

    /** Processes [frames] interleaved frames in place. The first one is heard at [mixMs]. */
    fun process(
        samples: ShortArray,
        frames: Int,
        mixMs: Double,
    ) {
        var done = 0
        while (done < frames) {
            val count = minOf(BLOCK_FRAMES, frames - done)
            block(samples, done * channels, count, mixMs + (done + count) * 1_000.0 / sampleRate)
            done += count
        }
    }

    private fun block(
        samples: ShortArray,
        offset: Int,
        frames: Int,
        endMixMs: Double,
    ) {
        if (incoming) incomingDeckState(mix, endMixMs, state) else outgoingDeckState(mix, endMixMs, state)
        val startGain = if (gain.isNaN()) state.gain else gain
        val filterTarget = if (state.highPassHz > 0f || state.midDb != 0f) 1f else 0f
        val startFiltered = filtered
        val endFiltered = filtered + (filterTarget - filtered).coerceIn(-FILTER_FADE_PER_BLOCK, FILTER_FADE_PER_BLOCK)
        val quiet = state.echoSend == 0f && send == 0f && state.echoReturn == 0f && ret == 0f
        if (quiet && headroom == 1f && startGain == 1f && state.gain == 1f && startFiltered == 0f && endFiltered == 0f) {
            // Untouched audio stays bit-exact, so entering and leaving the mix cannot be heard.
            gain = 1f
            return
        }
        val size = frames * channels
        if (dry.size < size) {
            dry = FloatArray(BLOCK_FRAMES * channels)
            wet = FloatArray(BLOCK_FRAMES * channels)
        }
        for (i in 0 until size) dry[i] = samples[offset + i].toFloat()
        if (startFiltered > 0f || endFiltered > 0f) {
            dry.copyInto(wet, 0, 0, size)
            if (startFiltered == 0f) {
                highPass.forEach { it.resetState() }
                voice.resetState()
            }
            if (state.highPassHz > 0f) {
                highPass.forEachIndexed { i, filter -> filter.setHighPass(sampleRate, state.highPassHz.toDouble(), HIGH_PASS_QS[i]) }
            } else if (state.midDb != 0f) {
                highPass.forEach { it.bypass() }
            }
            if (state.midDb != 0f) {
                voice.setPeaking(sampleRate, state.midHz, state.midDb.toDouble(), VOICE_Q)
            } else if (state.highPassHz > 0f) {
                voice.bypass()
            }
            if (!voice.bypassed) voice.process(wet, size, channels)
            for (filter in highPass) if (!filter.bypassed) filter.process(wet, size, channels)
        }
        for (frame in 0 until frames) {
            val t = (frame + 1f) / frames
            val level = startGain + (state.gain - startGain) * t
            val mixWet = startFiltered + (endFiltered - startFiltered) * t
            for (channel in 0 until channels) {
                val i = frame * channels + channel
                dry[i] = if (mixWet == 0f) dry[i] else dry[i] + (wet[i] - dry[i]) * mixWet
                wet[i] = dry[i] * level
            }
        }
        if (!quiet) addEcho(frames, size)
        limit(frames, size)
        for (i in 0 until size) samples[offset + i] = wet[i].coerceIn(-32_768f, 32_767f).toInt().toShort()
        gain = state.gain
        filtered = endFiltered
        send = state.echoSend
        ret = state.echoReturn
    }

    // A stem that is turned up can go over full scale for a moment. Turning it down for that moment is not heard, cutting its
    // peaks off is. It goes down within a block and comes back over a few tenths of a second.
    private fun limit(
        frames: Int,
        size: Int,
    ) {
        var peak = 0f
        for (i in 0 until size) peak = maxOf(peak, abs(wet[i]))
        val start = headroom
        headroom = minOf(1f, start + LIMITER_RELEASE_PER_BLOCK, if (peak > 32_767f) 32_767f / peak else 1f)
        if (start == 1f && headroom == 1f) return
        for (frame in 0 until frames) {
            val level = start + (headroom - start) * (frame + 1f) / frames
            for (channel in 0 until channels) wet[frame * channels + channel] *= level
        }
    }

    // [dry] holds the deck before its level, so what was playing when it was cut keeps feeding the echo until the send closes.
    private fun addEcho(
        frames: Int,
        size: Int,
    ) {
        val feedLevel = gain.takeUnless { it.isNaN() } ?: 1f
        echoCut.setHighPass(sampleRate, ECHO_LOW_CUT_HZ, HIGH_PASS_QS[0])
        for (frame in 0 until frames) {
            val t = (frame + 1f) / frames
            val into = (send + (state.echoSend - send) * t) * (feedLevel + (state.gain - feedLevel) * t)
            val out = ret + (state.echoReturn - ret) * t
            for (channel in 0 until channels) {
                val i = frame * channels + channel
                val repeat = echo[echoAt]
                echoDamp[channel] += ECHO_DAMPING * (repeat - echoDamp[channel])
                echo[echoAt] = dry[i] * into + echoDamp[channel] * ECHO_FEEDBACK
                echoAt = (echoAt + 1) % echo.size
                dry[i] = repeat * out
            }
        }
        // The repeats must not fight the bass of the track that lands on top of them.
        echoCut.process(dry, size, channels)
        for (i in 0 until size) wet[i] += dry[i]
    }
}

/** How far ahead of its beat a deck opens or closes, because the beat is measured where the hit has already risen. */
internal const val DECK_LEAD_MS = 20.0
private const val BLOCK_FRAMES = 64
private const val FILTER_FADE_PER_BLOCK = 0.15f
private const val LIMITER_RELEASE_PER_BLOCK = 0.004f

// The two sections of a fourth-order Butterworth filter.
private val HIGH_PASS_QS = doubleArrayOf(0.5412, 1.3066)
private const val VOICE_HZ = 1_200.0
private const val VOICE_Q = 0.5
private const val CUT_MS = 15.0
private const val OPEN_MS = 10.0
private const val LAYER_LEVEL = 0.8f
private const val OUTGOING_LOW_HZ = 30f
private const val OUTGOING_HIGH_HZ = 900f
private const val INCOMING_LOW_HZ = 250f
private const val INCOMING_HIGH_HZ = 1_200f

// The layers a track enters in: above the first only hats and air, above the second the crack of the snare, and above the
// last everything but the kick and the bass.
private const val HATS_HZ = 5_000f
private const val SNARE_HZ = 1_500f
private const val BODY_HZ = 220f
private const val HATS_LEVEL = 0.7f

// Both tracks while they share the range of the voices.
private const val SHARED_LEVEL = 0.8f
private const val SHARED_MID_DB = -4f

// Below the lowest notes of a voice there are only leftovers of the kick and the bass it was separated from.
private const val VOICE_LOW_HZ = 80f
internal const val MUSIC_LEVEL = 0.85f

// Where most of the chords and melodies are, between the kick and the crack of the snare.
private const val CHORDS_HZ = 450.0
private const val RHYTHM_MID_DB = -20f
private const val MUSIC_HIGH_HZ = 400f
private const val ECHO_BEATS = 0.5
private const val ECHO_LEVEL = 0.8f
private const val ECHO_FEEDBACK = 0.55f
private const val ECHO_DAMPING = 0.5f
private const val ECHO_LOW_CUT_HZ = 250.0
