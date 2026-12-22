/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

enum class DjMixMode(
    /** The name the AI brain and the settings know it by. */
    val id: String,
) {
    /** The plain equal-power blend with bass swap. */
    BLEND("blend"),

    /** The outgoing track is cut short with an echo and the incoming one lands at full power on beat 1. */
    DROP("drop"),

    /** Both tracks play together, the outgoing with the rhythm and the incoming with the melody, and then a [DROP]. */
    MASHUP("mashup"),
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
    /** How long the echo of the outgoing track rings over the incoming one. */
    val tailBeats: Int,
) {
    /** When the mix first changes what is heard. */
    val startMs: Double get() = -maxOf(layerBeats, buildBeats) * beatMs
    val endMs: Double get() = tailBeats * beatMs
    val outStartMs: Double get() = outDropMs + startMs
    val outEndMs: Double get() = outDropMs + endMs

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
    fun withoutLayer(): DjTimedMix = copy(mode = DjMixMode.DROP, layerBeats = 0, buildBeats = DROP_BUILD_BEATS, tailBeats = DROP_TAIL_BEATS)
}

/**
 * The timed mixes a pair of tracks allows, at most one per mode, and the measurements that decided it for the
 * diagnostics. [sure] is set when the beat and the bars leave no doubt, enough to surprise with one unasked.
 */
class DjMixOptions(
    val mixes: List<DjTimedMix>,
    val sure: Boolean,
    val reason: String,
)

/** How long the incoming track plays muted before it is first heard, so that its start delay can be measured and corrected. */
const val DJ_PREROLL_MS = 3_500.0

/**
 * Finds how [incoming] (analysed from its start) could be mixed into [outgoing] (analysed around where the mix may
 * happen) in time. A timed mix needs both beats, both bar starts and the tempo to be certain; the overlap of a mashup
 * also needs keys that share their notes, while a drop only has an echo over the new track and just avoids a plain clash.
 *
 * [earliestStartMs] is the first position of the outgoing track that can still be prepared for. [unchecked] skips the
 * certainty checks, for listening tests.
 */
fun djMixOptions(
    outgoing: DjTrackAnalysis?,
    incoming: DjTrackAnalysis?,
    earliestStartMs: Double,
    unchecked: Boolean = false,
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
                bar < SURE_DOWNBEAT -> "bar start not certain"
                matchedSpeed == null -> "tempos too far apart"
                notes < CLASHING_NOTES -> "keys clash"
                else -> null
            }
        if (doubt != null) return none("$doubt ($measured)")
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
    return DjMixOptions(mixes, sure = beat >= VERY_SURE_BEAT && bar >= VERY_SURE_DOWNBEAT, "$verdict ($measured)")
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
    var musicEndMs = lengthMs
    while (musicEndMs > 1_000 && music.levelBetween(musicEndMs - 1_000, musicEndMs) < 0.4f * music.peakLevel) musicEndMs -= 250
    val untilMs = minOf(track.startMs + musicEndMs + grid.beatMs, track.endMs - tailMs)
    val span = 2 * grid.barMs
    return bars(grid, maxOf(fromMs, track.startMs + grid.barMs), untilMs).maxByOrNull { bar ->
        val at = bar - track.startMs
        val before = music.levelBetween(at - span, at) / music.peakLevel.coerceAtLeast(1e-4f)
        val fall = decibels(music.levelBetween(at - span, at), music.levelBetween(at, at + span)).coerceIn(0.0, 12.0) / 12.0
        val late = (bar - track.startMs) / lengthMs
        1.5 * music.changeAt(at, span) + 0.6 * fall + before.coerceAtMost(1f) + 0.8 * late
    }
}

/** The bar of the incoming track to land on: an early one where it opens up, so the drop has something to drop. */
private fun incomingDrop(
    track: DjTrackAnalysis,
    grid: DjBeatGrid,
    fromMs: Double,
): Double? {
    val music = track.harmony
    val span = 2 * grid.barMs
    return bars(grid, maxOf(fromMs, track.startMs), track.endMs - span).maxByOrNull { bar ->
        val at = bar - track.startMs
        val after = music.levelBetween(at, at + span)
        val rise = decibels(after, music.levelBetween(at - span, at)).coerceIn(0.0, 12.0) / 12.0
        val wait = (bar - fromMs) / 20_000.0
        1.2 * after / music.peakLevel.coerceAtLeast(1e-4f) + rise + 0.8 * music.changeAt(at, span) - wait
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
private val MASHUP_LAYER_BEATS = listOf(32, 16)
private const val MAX_LAYER_MS = 21_000.0
private const val SURE_BEAT = 0.6f
private const val SURE_DOWNBEAT = 0.2f
private const val VERY_SURE_BEAT = 0.8f
private const val VERY_SURE_DOWNBEAT = 0.4f
private const val CLASHING_NOTES = 0.8
private const val COMPATIBLE_NOTES = 0.88
private const val MATCHING_NOTES = 0.95
