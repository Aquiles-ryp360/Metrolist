/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class DjMixMode(
    /** The name the AI brain and the settings know it by. */
    val id: String,
) {
    /** The plain blend. See [layeredBlend] for how the incoming track enters. */
    BLEND("blend"),

    /** The outgoing track is cut short with an echo and the incoming one lands at full power on beat 1. */
    DROP("drop"),

    /** Both tracks play together, the outgoing with the rhythm and the incoming with the melody, and then a [DROP]. */
    MASHUP("mashup"),

    /**
     * The outgoing track loses everything but its voice, which goes on singing over the music of the incoming one until
     * the phrase ends, and then the whole incoming track drops. It needs both tracks separated into voice and music.
     */
    ACAPELLA("acapella"),
}

/** The style that a test build can force to hear a separated voice by itself: see [DjTimedMix.voiceAlone]. */
const val DJ_VOICE_ALONE_STYLE = "acapella-voice"

/** How a test build looks for acapellas, if it does not leave them to the AI. */
enum class DjAcapellaTest {
    /** Any songs that fit, picked by the measurements. */
    FITTING,

    /** Any song that has a voice. See [DjTimedMix.voiceAlone]. */
    VOICE_ALONE,
}

/**
 * A mix that is timed in beats. Everything is laid out around the drop: [outDropMs] of the outgoing track and
 * [inDropMs] of the incoming one, both a beat 1, are heard at the same instant. Mix time is the outgoing track's
 * milliseconds counted from there, so it is negative before the drop.
 */
data class DjTimedMix(
    val mode: DjMixMode,
    val outDropMs: Double,
    val inDropMs: Double,
    /** Playback speed of the incoming track, with its pitch kept, that matches the outgoing tempo. */
    val speed: Float,
    val beatMs: Double,
    /** How long both tracks are heard together before the drop. 0 for [DjMixMode.DROP]. */
    val layerBeats: Int,
    /** The rise before the drop, where filters take the bass away. */
    val buildBeats: Int,
    /** How long the echo of the outgoing track, or in a [DjMixMode.BLEND] the track itself, is heard over the incoming one. */
    val tailBeats: Int,
    /** How long the hats of the incoming track announce an acapella before its music takes over. */
    val introBeats: Int = 0,
    /** False when no beat was found to place the drop on, so that nothing should change abruptly there. */
    val onBeat: Boolean = true,
    /** How much louder the separated voice of an acapella plays, and at what level the music under it. See [balanced]. */
    val voiceGain: Float = 1f,
    val musicGain: Float = MUSIC_LEVEL,
    /** How long the music of the outgoing track takes to fade away under its voice before an acapella begins. */
    val fadeBeats: Int = 0,
    /** Keeps the incoming track of an acapella silent until the drop, to judge the separated voice by itself. */
    val voiceAlone: Boolean = false,
    /** Leaves little more than the drums of the music under an acapella, whose melody would clash with the voice. */
    val rhythmOnly: Boolean = false,
    /** How much longer the voice of an acapella takes than in its own track, to meet the incoming tempo halfway. */
    val voiceStretch: Double = 1.0,
) {
    /** When the two tracks are first layered, or the rise begins. */
    val layerStartMs: Double get() = -maxOf(layerBeats, buildBeats) * beatMs

    /** When the mix first changes what is heard. */
    val startMs: Double get() = layerStartMs - maxOf(introBeats, fadeBeats) * beatMs
    val endMs: Double get() = tailBeats * beatMs

    /** How long before the drop the first of the two decks starts to play its part of the mix, without the rise. */
    val leadBeats: Int get() = layerBeats + maxOf(introBeats, fadeBeats)
    val outStartMs: Double get() = outDropMs + startMs
    val outEndMs: Double get() = outDropMs + endMs

    /** How long the incoming track plays muted before it is first heard, to bring it onto the beat. */
    val prerollMs: Double get() = if (mode == DjMixMode.ACAPELLA) ACAPELLA_PREROLL_MS else DJ_PREROLL_MS

    /** The position the incoming track must be at when mix time is [mixMs]. */
    fun incomingPositionMs(mixMs: Double): Double = inDropMs + mixMs * speed

    /**
     * How far the incoming track runs behind its place in the mix, given both positions read at the same instant.
     * Negative when it runs ahead.
     */
    fun syncErrorMs(
        outPositionMs: Double,
        inPositionMs: Double,
    ): Double = (outPositionMs - outDropMs) - (inPositionMs - inDropMs) / speed

    /** The same drop without the stretch where both tracks overlap, for when they could not be brought in step. */
    fun withoutLayer(): DjTimedMix =
        copy(
            mode = DjMixMode.DROP,
            layerBeats = 0,
            buildBeats = DROP_BUILD_BEATS,
            tailBeats = DROP_TAIL_BEATS,
            fadeBeats = 0,
            voiceAlone = false,
        )
}

/**
 * The timed mixes a pair of tracks allows, at most one per mode, and the measurements that decided it for the
 * diagnostics. [sure] is set when the beat and the bars leave no doubt, enough to surprise with one unasked.
 */
class DjMixOptions(
    val mixes: List<DjTimedMix>,
    val sure: Boolean,
    val reason: String,
    /** Whether this pair is good for a [DjMixMode.ACAPELLA]. Where it goes is only known once the voices are: see [placeAcapella]. */
    val acapella: Boolean = false,
)

/** How long the incoming track plays muted before it is first heard, so that its start delay can be measured and corrected. */
const val DJ_PREROLL_MS = 3_500.0

/** Longer for a [DjMixMode.ACAPELLA], whose voice has to be swapped in well before it is heard and after that correction. */
const val ACAPELLA_PREROLL_MS = 5_000.0

/**
 * Finds how [incoming] (analysed from its start) could be mixed into [outgoing] (analysed around where the mix may
 * happen) in time. A timed mix needs both beats, both bar starts and the tempo to be certain; the overlap of a mashup
 * also needs keys that share their notes, while a drop only has an echo over the new track and just avoids a plain clash.
 *
 * [earliestStartMs] is the first position of the outgoing track that can still be prepared for. [unchecked] skips the
 * certainty checks, for listening tests. [barsKnown] says that the bar starts were confirmed in some other way.
 */
fun djMixOptions(
    outgoing: DjTrackAnalysis?,
    incoming: DjTrackAnalysis?,
    earliestStartMs: Double,
    unchecked: Boolean = false,
    barsKnown: Boolean = false,
): DjMixOptions {
    fun none(reason: String) = DjMixOptions(emptyList(), sure = false, reason)
    if (outgoing == null || incoming == null) return none("not analysed: out=${outgoing != null} in=${incoming != null}")
    val out = outgoing.grid
    val inc = incoming.grid
    if (out == null || inc == null) return none("no beat found: out=${out != null} in=${inc != null}")

    val matchedSpeed = beatmatchSpeed(out.bpm, inc.bpm)
    val notes = similarity(outgoing.harmony.average, incoming.harmony.average)
    val sameCamelot = outgoing.key != null && incoming.key != null && camelotCompatible(outgoing.key, incoming.key)
    val beat = minOf(out.confidence, inc.confidence)
    val bar = minOf(out.downbeatConfidence, inc.downbeatConfidence)
    val measured =
        "bpm ${out.bpm.oneDecimal()}/${inc.bpm.oneDecimal()} beat ${out.confidence.percent()}/${inc.confidence.percent()} " +
            "bar ${out.downbeatConfidence.percent()}/${inc.downbeatConfidence.percent()} " +
            "key ${outgoing.key?.camelot}/${incoming.key?.camelot} notes ${notes.toFloat().percent()}"
    if (!unchecked) {
        val doubt =
            when {
                beat < SURE_BEAT -> "beat not certain"
                bar < DJ_SURE_DOWNBEAT && !barsKnown -> "bar start not certain"
                else -> null
            }
        if (doubt != null) return none("$doubt ($measured)")
        if (matchedSpeed == null) {
            val acapella = voiceMeeting(out.bpm, inc.bpm) != null
            val verdict = if (acapella) "tempos only a voice can bridge" else "tempos too far apart"
            return DjMixOptions(emptyList(), sure = false, "$verdict ($measured)", acapella)
        }
    }
    val sure = beat >= VERY_SURE_BEAT && bar >= VERY_SURE_DOWNBEAT
    if (!unchecked && notes < CLASHING_NOTES) {
        return DjMixOptions(emptyList(), sure, "keys clash ($measured)", acapella = matchedSpeed != null)
    }
    val speed = matchedSpeed ?: 1f
    val inKey = unchecked || (sameCamelot && notes >= COMPATIBLE_NOTES) || notes >= MATCHING_NOTES
    val drop = placeMix(DjMixMode.DROP, 0, outgoing, incoming, out, inc, speed, earliestStartMs)
    val mashup =
        MASHUP_LAYER_BEATS
            .takeIf { inKey }
            .orEmpty()
            .filter { it * out.beatMs <= MAX_LAYER_MS }
            .firstNotNullOfOrNull { placeMix(DjMixMode.MASHUP, it, outgoing, incoming, out, inc, speed, earliestStartMs) }
    val mixes = listOfNotNull(drop, mashup)
    val verdict =
        when {
            mixes.isEmpty() -> "no room left for it"
            inKey -> "keys match"
            else -> "keys only allow a drop"
        }
    return DjMixOptions(mixes, sure, "$verdict ($measured)", acapella = matchedSpeed != null)
}

/** Whether one track could sing over the other, from their tempo alone, for choosing pairs ahead of time. See [singsInKey]. */
fun canSingOver(
    voice: DjTrackAnalysis,
    base: DjTrackAnalysis,
): Boolean {
    val over = voice.grid?.takeIf { it.confidence >= SURE_BEAT } ?: return false
    val under = base.grid?.takeIf { it.confidence >= SURE_BEAT } ?: return false
    return voiceMeeting(over.bpm, under.bpm) != null
}

/** How a voice and the music under it reach one tempo: the music plays at [speed] and the voice takes [stretch] times as long. */
private class VoiceMeeting(
    val speed: Float,
    val stretch: Double,
)

/**
 * The incoming track alone moves as far as in any beatmatch. Past that, the separated voice comes half of the way, because
 * without its drums nobody hears that its tempo changed.
 */
private fun voiceMeeting(
    voiceBpm: Float,
    musicBpm: Float,
): VoiceMeeting? {
    beatmatchSpeed(voiceBpm, musicBpm)?.let { return VoiceMeeting(it, 1.0) }
    val whole = beatmatchSpeed(voiceBpm, musicBpm, FARTHEST_VOICE) ?: return null
    val half = sqrt(whole.toDouble())
    return VoiceMeeting(half.toFloat(), half)
}

/**
 * Whether the voice of one track shares its notes with the music of the other. A voice keeps its own pitch, because moving it
 * is heard, so one that does not fit only gets the rhythm under it: see [DjTimedMix.rhythmOnly].
 */
fun singsInKey(
    voice: DjTrackAnalysis,
    base: DjTrackAnalysis,
): Boolean {
    val notes = similarity(voice.harmony.average, base.harmony.average)
    val sameCamelot = voice.key != null && base.key != null && camelotCompatible(voice.key, base.key)
    return notes >= if (sameCamelot) COMPATIBLE_NOTES else MATCHING_NOTES
}

/**
 * Where a [DjMixMode.ACAPELLA] goes, whether the incoming track sings under it and must be reduced to its music, and whether
 * the singer had no pause for the drop.
 */
class DjAcapella(
    val mix: DjTimedMix,
    val incomingSings: Boolean,
    val cutsPhrase: Boolean,
)

/**
 * Finds the phrase of [outgoing] to keep singing and the bar of [incoming] to land on. The phrase should be sung through,
 * end within the last beat before the drop, and leave the drop to a new phrase of the incoming voice. Null when there is
 * no such phrase left. The voices may cover less than the analyses; the mix stays inside them. [phraseEndMs] and [dropMs]
 * are where somebody would like the phrase to end and the incoming track to drop. With [voiceAlone] nothing plays under
 * the voice, so the tempos need not match. [unchecked] accepts a phrase that seems hardly sung, for when only the lyrics
 * are known. A singer who never pauses for a drop is cut off at one, into the echo. The rest is as in [djMixOptions].
 */
fun placeAcapella(
    outgoing: DjTrackAnalysis,
    incoming: DjTrackAnalysis,
    outgoingVoice: DjVoiceActivity,
    incomingVoice: DjVoiceActivity,
    earliestStartMs: Double,
    unchecked: Boolean = false,
    phraseEndMs: Double? = null,
    dropMs: Double? = null,
    voiceAlone: Boolean = false,
): DjAcapella? =
    // Without room for the fade, a sudden change is still better than no mix.
    listOf(MIN_FINISHED, 0.0).firstNotNullOfOrNull { minFinished ->
        listOf(true, false).firstNotNullOfOrNull { hasFade ->
            placeAcapella(
                outgoing,
                incoming,
                outgoingVoice,
                incomingVoice,
                earliestStartMs,
                unchecked,
                phraseEndMs,
                dropMs,
                voiceAlone,
                hasFade,
                minFinished,
            )
        }
    }

private fun placeAcapella(
    outgoing: DjTrackAnalysis,
    incoming: DjTrackAnalysis,
    outgoingVoice: DjVoiceActivity,
    incomingVoice: DjVoiceActivity,
    earliestStartMs: Double,
    unchecked: Boolean,
    phraseEndMs: Double?,
    dropMs: Double?,
    voiceAlone: Boolean,
    hasFade: Boolean,
    minFinished: Double,
): DjAcapella? {
    val out = outgoing.grid ?: return null
    val inc = incoming.grid ?: return null
    val meeting = if (voiceAlone) VoiceMeeting(1f, 1.0) else voiceMeeting(out.bpm, inc.bpm) ?: return null
    val speed = meeting.speed
    val beat = out.beatMs
    // Both are heard at this one. The bars are still looked for in the outgoing track's own time.
    val mixBeat = beat * meeting.stretch
    val lengthMs = outgoing.endMs - outgoing.startMs
    val fadeBeats = if (hasFade) VOICE_FADE_BEATS else 0
    // Drums alone carry a voice for a few bars, not for a whole verse.
    val rhythmOnly = !voiceAlone && !singsInKey(outgoing, incoming)
    val layers = if (rhythmOnly) ACAPELLA_LAYER_BEATS.takeLast(1) else ACAPELLA_LAYER_BEATS
    val candidates =
        layers.filter { it * mixBeat <= MAX_ACAPELLA_MS }.flatMap { layerBeats ->
            val layerMs = layerBeats * beat
            val mixLayerMs = layerBeats * mixBeat
            val firstDrop = maxOf((ACAPELLA_PREROLL_MS + fadeBeats * mixBeat) * speed, incomingVoice.startMs) + mixLayerMs * speed
            val inDrop =
                incomingDrop(incoming, inc, firstDrop, incomingVoice.endMs) { bar ->
                    val opens = 1.0 - incomingVoice.between(bar - 1.5 * inc.beatMs, bar - 0.25 * inc.beatMs)
                    0.8 * incomingVoice.between(bar, bar + 2 * inc.barMs) + 0.6 * opens +
                        musicUnder(incoming, inc, bar - mixLayerMs * speed, bar) -
                        (dropMs?.let { abs(bar - it) / WISH_MS } ?: 0.0)
                } ?: return@flatMap emptyList()
            val missedLine = dropMs?.let { (abs(inDrop - it) / WISH_MS).coerceAtMost(1.0) } ?: 0.0
            val firstStart = maxOf(earliestStartMs, outgoing.startMs, outgoingVoice.startMs) + fadeBeats * mixBeat
            val longerMs = (mixLayerMs - layerMs).coerceAtLeast(0.0)
            val lastDrop = minOf(outgoing.endMs - ACAPELLA_TAIL_BEATS * mixBeat - longerMs, outgoingVoice.endMs + beat)
            bars(out, firstStart + layerMs, lastDrop)
                .mapNotNull { outDrop ->
                    val sung = outgoingVoice.between(outDrop - layerBeats * beat, outDrop - beat)
                    val sungToTheEnd = outgoingVoice.between(outDrop - 5 * beat, outDrop - beat)
                    val finished = 1.0 - outgoingVoice.between(outDrop - 0.9 * beat, outDrop)
                    if (sung < if (unchecked) 0.1 else MIN_SUNG) return@mapNotNull null
                    if (!unchecked && !voiceAlone && finished < minFinished) return@mapNotNull null
                    val late = (outDrop - outgoing.startMs) / lengthMs
                    val score =
                        1.5 * sung + finished + 0.5 * sungToTheEnd + 0.4 * late + (if (layerBeats >= 32) 0.3 else 0.0) -
                            (phraseEndMs?.let { abs(outDrop - it) / WISH_MS } ?: 0.0) - missedLine
                    val mix =
                        DjTimedMix(
                            mode = DjMixMode.ACAPELLA,
                            outDropMs = outDrop - layerMs + mixLayerMs,
                            inDropMs = inDrop,
                            speed = speed,
                            beatMs = mixBeat,
                            layerBeats = layerBeats,
                            buildBeats = ACAPELLA_BUILD_BEATS,
                            tailBeats = ACAPELLA_TAIL_BEATS,
                            voiceAlone = voiceAlone,
                            rhythmOnly = rhythmOnly,
                            voiceStretch = meeting.stretch,
                            fadeBeats = fadeBeats,
                        )
                    score to mix
                }
        }
    val mix = candidates.maxByOrNull { it.first }?.second ?: return null
    val sings = incomingVoice.between(mix.incomingPositionMs(mix.layerStartMs), mix.inDropMs)
    return DjAcapella(mix, incomingSings = !voiceAlone && sings > SINGS_UNDER, cutsPhrase = minFinished <= 0.0)
}

// A voice needs music to sing over. How full it is in the stretch from [fromMs] to the drop, and above all how it enters.
private fun musicUnder(
    track: DjTrackAnalysis,
    grid: DjBeatGrid,
    fromMs: Double,
    dropMs: Double,
): Double {
    val from = fromMs - track.startMs
    val peak = track.harmony.peakLevel.coerceAtLeast(1e-4f)
    val whole = (track.harmony.levelBetween(from, dropMs - track.startMs) / peak).coerceAtMost(1f)
    val entry = (track.harmony.levelBetween(from, from + 2 * grid.barMs) / peak).coerceAtMost(1f)
    return 0.4 * whole + 0.4 * entry
}

/**
 * Sets how loud the [voice] and the [music] of an acapella play. Each came out of a full mix in which something else was
 * louder, by a different amount in every song, so left alone either could drown the other. Both are brought to a fixed share
 * of the loudness of their own track, the voice a little above the music, and together about as loud as the track that drops
 * next. Without [music] the incoming track plays as it is and its analysis tells its level.
 */
fun DjTimedMix.balanced(
    voice: DjStem,
    music: DjStem?,
    outgoing: DjTrackAnalysis,
    incoming: DjTrackAnalysis,
): DjTimedMix {
    val voiceLevel = voice.levelBetween(outDropMs + layerStartMs, outDropMs)
    val fromMs = incomingPositionMs(layerStartMs)
    // Its last beats are thinned out anyway.
    val untilMs = incomingPositionMs(-buildBeats * beatMs)
    val musicLevel =
        music?.levelBetween(fromMs, untilMs)
            ?: incoming.harmony.levelBetween(fromMs - incoming.startMs, untilMs - incoming.startMs)
    return copy(
        voiceGain = gainTo(VOICE_SHARE * outgoing.harmony.peakLevel, voiceLevel, 1f, MAX_VOICE_GAIN),
        musicGain = gainTo(MUSIC_SHARE * incoming.harmony.peakLevel, musicLevel, MUSIC_LEVEL, MAX_MUSIC_GAIN),
    )
}

private fun gainTo(
    target: Float,
    level: Float,
    least: Float,
    most: Float,
): Float = if (level <= 0f) least else (target / level).coerceIn(least, most)

/**
 * The separated outgoing voice as this mix plays it. It is stretched only from where the incoming music takes over, because
 * until then it sounds together with the rest of its own track.
 */
fun DjTimedMix.fittedVoice(voice: DjStem): DjStem = voice.stretchedFrom(outDropMs + layerStartMs - DECK_LEAD_MS, voiceStretch)

/**
 * The outgoing voice in place of its track. The voice is part of the track, so as one fades into the other the singing goes on
 * unchanged and only the music around it goes away.
 */
fun DjTimedMix.outgoingSwap(voice: DjStem): DjStemSwap {
    val takesOverMs = outDropMs + layerStartMs - DECK_LEAD_MS
    val fadeMs = minOf(fadeBeats * beatMs, takesOverMs - voice.startMs)
    return DjStemSwap(voice, takesOverMs - fadeMs.coerceAtLeast(0.0), Double.POSITIVE_INFINITY, fadeMs)
}

/** The incoming music in place of its track, from where it takes over until the drop. The hats before that come from the track. */
fun DjTimedMix.incomingSwap(music: DjStem): DjStemSwap =
    DjStemSwap(music, incomingPositionMs(layerStartMs - DECK_LEAD_MS), inDropMs - DECK_LEAD_MS * speed)

/**
 * Lets the hats of the incoming track play over the end of the outgoing music, for as many bars as both tracks have room
 * for, so that its drums do not start all at once. Not when the voice is stretched, because then the outgoing drums keep
 * another tempo. [earliestStartMs] is as in [djMixOptions].
 */
fun DjTimedMix.withIntro(earliestStartMs: Double): DjTimedMix {
    if (voiceStretch != 1.0) return this
    val beats =
        INTRO_BEATS.firstOrNull { beats ->
            val startsMs = layerStartMs - beats * beatMs
            outDropMs + startsMs >= earliestStartMs && incomingPositionMs(startsMs - prerollMs) >= 0.0
        }
    return copy(introBeats = beats ?: 0)
}

/**
 * The plain blend, laid out in layers: the incoming track enters with its hats, then its snare and melody, and its kick and
 * bass take over from the outgoing ones in one go. That moment is the drop of the mix. It goes on a bar of [incoming] near
 * the middle of the blend, on a beat if the bars are not certain, and earlier if the music of [outgoing] ends before.
 *
 * Tracks that keep different tempos, because nothing could match them, are layered only for a bar on each side of the drop:
 * two drummers out of step cannot be mixed, only relieved.
 *
 * Both positions are those heard right now, as the blend begins. [dropMs] is the place in [incoming] to drop, if it was already chosen. Without a beat the layers follow
 * each other gradually.
 */
fun layeredBlend(
    outgoing: DjTrackAnalysis?,
    incoming: DjTrackAnalysis?,
    outPositionMs: Double,
    inPositionMs: Double,
    durationMs: Double,
    speed: Float,
    dropMs: Double? = null,
): DjTimedMix {
    val grid = incoming?.grid?.takeIf { it.confidence >= SURE_BEAT }
    val beatMs = (grid?.beatMs ?: UNKNOWN_BEAT_MS) / speed
    val musicLeftMs = outgoing?.musicEndMs()?.minus(outPositionMs) ?: Double.POSITIVE_INFINITY
    val wishMs = minOf(durationMs * SWAP_AT, musicLeftMs).coerceAtLeast(durationMs * EARLIEST_SWAP_AT)
    var swapMs = wishMs
    val chosenMs = dropMs?.let { (it - inPositionMs) / speed }
    if (grid != null && chosenMs != null && chosenMs in 0.0..durationMs) {
        swapMs = chosenMs
    } else if (grid != null) {
        val steps = if (grid.downbeatConfidence >= DJ_SURE_DOWNBEAT) listOf(DJ_BEATS_PER_BAR, 1) else listOf(1)
        swapMs =
            steps.firstNotNullOfOrNull { beats ->
                val step = beats * grid.beatMs
                val line = ((inPositionMs + wishMs * speed - grid.firstDownbeatMs) / step).roundToInt()
                ((grid.firstDownbeatMs + line * step - inPositionMs) / speed)
                    .takeIf { it >= minOf(beatMs, wishMs) && it <= maxOf(durationMs * LATEST_SWAP_AT, wishMs + beatMs / 2) }
            } ?: wishMs
    }
    val outBpm = outgoing?.grid?.takeIf { it.confidence >= SURE_BEAT }?.bpm
    val outOfStep = grid != null && outBpm != null && beatmatchSpeed(outBpm, grid.bpm * speed, SAME_TEMPO) == null
    val longestBeats = if (outOfStep) DJ_BEATS_PER_BAR else Int.MAX_VALUE
    val layerBeats = (swapMs / beatMs).roundToInt().coerceIn(1, longestBeats)
    return DjTimedMix(
        mode = DjMixMode.BLEND,
        outDropMs = outPositionMs + swapMs,
        inDropMs = inPositionMs + swapMs * speed,
        speed = speed,
        beatMs = beatMs,
        layerBeats = layerBeats,
        buildBeats = (layerBeats / 2).coerceAtLeast(1),
        tailBeats = ((durationMs - swapMs) / beatMs).toInt().coerceIn(1, longestBeats),
        onBeat = grid != null,
    )
}

private fun placeMix(
    mode: DjMixMode,
    layerBeats: Int,
    outgoing: DjTrackAnalysis,
    incoming: DjTrackAnalysis,
    out: DjBeatGrid,
    inc: DjBeatGrid,
    speed: Float,
    earliestStartMs: Double,
): DjTimedMix? {
    val mashup = mode == DjMixMode.MASHUP
    val buildBeats = if (mashup) MASHUP_BUILD_BEATS else DROP_BUILD_BEATS
    val tailBeats = if (mashup) MASHUP_TAIL_BEATS else DROP_TAIL_BEATS
    val leadMs = maxOf(layerBeats, buildBeats) * out.beatMs
    val outDrop = outgoingDrop(outgoing, out, earliestStartMs + leadMs, tailBeats * out.beatMs) ?: return null
    // Only the overlap needs the incoming track to have played for a while; a drop just needs its muted run-up.
    val heardBeforeDropMs = layerBeats * out.beatMs
    val inDrop = incomingDrop(incoming, inc, (DJ_PREROLL_MS + heardBeforeDropMs) * speed) ?: return null
    return DjTimedMix(mode, outDrop, inDrop, speed, out.beatMs, layerBeats, buildBeats, tailBeats)
}

/**
 * The bar of the outgoing track to leave on: a late one, where the music is still at full level and a phrase ends,
 * which shows as a change of harmony or a fall in level right after it.
 */
private fun outgoingDrop(
    track: DjTrackAnalysis,
    grid: DjBeatGrid,
    fromMs: Double,
    tailMs: Double,
): Double? {
    val music = track.harmony
    val lengthMs = track.endMs - track.startMs
    val untilMs = minOf(track.musicEndMs() + grid.beatMs, track.endMs - tailMs)
    val span = 2 * grid.barMs
    return bars(grid, maxOf(fromMs, track.startMs + grid.barMs), untilMs).maxByOrNull { bar ->
        val at = bar - track.startMs
        val before = music.levelBetween(at - span, at) / music.peakLevel.coerceAtLeast(1e-4f)
        val fall = decibels(music.levelBetween(at - span, at), music.levelBetween(at, at + span)).coerceIn(0.0, 12.0) / 12.0
        val late = (bar - track.startMs) / lengthMs
        1.5 * music.changeAt(at, span) + 0.6 * fall + before.coerceAtMost(1f) + 0.8 * late
    }
}

/** Where the track falls quiet for good within the analysed part, or the end of that part. */
private fun DjTrackAnalysis.musicEndMs(): Double {
    var end = endMs - startMs
    while (end > 1_000 && harmony.levelBetween(end - 1_000, end) < 0.4f * harmony.peakLevel) end -= 250
    return startMs + end
}

/** The bar of the incoming track to land on: an early one where it opens up, so the drop has something to drop. */
private fun incomingDrop(
    track: DjTrackAnalysis,
    grid: DjBeatGrid,
    fromMs: Double,
    untilMs: Double = Double.POSITIVE_INFINITY,
    bonus: (Double) -> Double = { 0.0 },
): Double? {
    val music = track.harmony
    val span = 2 * grid.barMs
    return bars(grid, maxOf(fromMs, track.startMs), minOf(track.endMs - span, untilMs)).maxByOrNull { bar ->
        val at = bar - track.startMs
        val after = music.levelBetween(at, at + span)
        val rise = decibels(after, music.levelBetween(at - span, at)).coerceIn(0.0, 12.0) / 12.0
        val wait = (bar - fromMs) / 20_000.0
        1.2 * after / music.peakLevel.coerceAtLeast(1e-4f) + rise + 0.8 * music.changeAt(at, span) - wait + bonus(bar)
    }
}

private fun bars(
    grid: DjBeatGrid,
    fromMs: Double,
    untilMs: Double,
): List<Double> = generateSequence(grid.downbeatAtOrAfter(fromMs)) { it + grid.barMs }.takeWhile { it <= untilMs }.toList()

private fun decibels(
    level: Float,
    reference: Float,
): Double = 20.0 * log10(level.coerceAtLeast(0.001f) / reference.coerceAtLeast(0.001f)).toDouble()

/** A short change of speed that moves a track by a few milliseconds without a seek. */
data class DjNudge(
    val speedFactor: Float,
    val durationMs: Long,
)

/**
 * How to bring the still muted incoming track into step when it runs [errorMs] behind. Null when it is already close
 * enough that the ear hears one beat. Being muted, it can change speed far more than an audible track could.
 */
fun djSyncNudge(errorMs: Double): DjNudge? {
    if (abs(errorMs) < DJ_IN_STEP_MS) return null
    // Long enough that a late timer barely changes the result, unless the error needs all the speed there is.
    val amount = (abs(errorMs) / 250.0).coerceAtMost(0.3)
    return DjNudge(
        speedFactor = (if (errorMs > 0) 1.0 + amount else 1.0 - amount).toFloat(),
        durationMs = (abs(errorMs) / amount).toLong(),
    )
}

const val DJ_IN_STEP_MS = 7.0

private fun Float.percent(): String = "${(this * 100).roundToInt()}%"

private fun Float.oneDecimal(): String = "${(this * 10).roundToInt() / 10f}"

internal const val DROP_BUILD_BEATS = 4
internal const val DROP_TAIL_BEATS = 4
internal const val MASHUP_BUILD_BEATS = 8
private const val MASHUP_TAIL_BEATS = 8
private val INTRO_BEATS = listOf(8, 4)
private const val ACAPELLA_BUILD_BEATS = 2
private const val ACAPELLA_TAIL_BEATS = 4
private const val VOICE_FADE_BEATS = 4
private val ACAPELLA_LAYER_BEATS = listOf(32, 16)
private const val MAX_ACAPELLA_MS = 24_000.0
private const val MIN_SUNG = 0.4

// Twice as far as one track is moved, half for the voice and half for the music.
private const val FARTHEST_VOICE = 0.12f
private const val MIN_FINISHED = 0.3
private const val SINGS_UNDER = 0.03
private const val WISH_MS = 4_000.0

// Shares of the loudest passages of the own track. A stretch as loud as the whole track on average is at about 0.7.
private const val VOICE_SHARE = 0.5f
private const val MUSIC_SHARE = 0.68f
private const val MAX_VOICE_GAIN = 1.7f
private const val MAX_MUSIC_GAIN = 1.6f
private val MASHUP_LAYER_BEATS = listOf(32, 16)

// Where in a blend the kick and the bass change hands.
private const val SWAP_AT = 0.55
private const val EARLIEST_SWAP_AT = 0.2
private const val LATEST_SWAP_AT = 0.8
private const val UNKNOWN_BEAT_MS = 500.0
private const val SAME_TEMPO = 0.01f
private const val MAX_LAYER_MS = 21_000.0
private const val SURE_BEAT = 0.6f

/** From this confidence on, one measurement is enough to know where the bars start. */
const val DJ_SURE_DOWNBEAT = 0.2f
private const val VERY_SURE_BEAT = 0.8f
private const val VERY_SURE_DOWNBEAT = 0.4f
private const val CLASHING_NOTES = 0.8
private const val COMPATIBLE_NOTES = 0.88
private const val MATCHING_NOTES = 0.95
