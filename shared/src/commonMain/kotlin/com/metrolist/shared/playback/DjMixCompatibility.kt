/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:Suppress("ktlint:standard:filename")

package com.metrolist.shared.playback

/**
 * DJ mode: how well one track mixes into another, combining the offline "hands" (tempo and key).
 *
 * [tempoSpeed] is the beatmatch factor when the tempos are close enough to blend (null otherwise),
 * [keyCompatible] whether the keys sit together on the Camelot wheel, and [score] a single 0..1
 * rating that weights both and scales them by how confident the underlying detections were, so a
 * guess built on weak estimates never reads as a great match. [summary] is a short human line for
 * diagnostics. This is the signal the AI "brain" (Phase Cola) will read to order a set; the DSP only
 * measures the pairing, it does not decide the queue here.
 */
data class MixCompatibility(
    val tempoSpeed: Float?,
    val tempoCompatible: Boolean,
    val keyCompatible: Boolean,
    val score: Float,
    val summary: String,
)

fun mixCompatibility(
    outgoing: TempoEstimate?,
    outgoingKey: KeyEstimate?,
    incoming: TempoEstimate?,
    incomingKey: KeyEstimate?,
): MixCompatibility {
    val tempoSpeed =
        if (outgoing != null && incoming != null) beatmatchSpeed(outgoing.bpm, incoming.bpm) else null
    val tempoCompatible = tempoSpeed != null
    val keyKnown = outgoingKey != null && incomingKey != null
    val keyCompatible = keyKnown && camelotCompatible(outgoingKey!!, incomingKey!!)

    val tempoScore = if (tempoCompatible) 1f else 0f
    val keyScore = if (keyCompatible) 1f else 0f
    // Tempo carries a DJ transition more than key; an unknown key neither helps nor fully sinks it.
    val base = if (keyKnown) 0.6f * tempoScore + 0.4f * keyScore else 0.7f * tempoScore
    val confidences =
        listOfNotNull(
            outgoing?.confidence,
            incoming?.confidence,
            outgoingKey?.confidence,
            incomingKey?.confidence,
        )
    val reliability = if (confidences.isEmpty()) 0f else confidences.sum() / confidences.size
    val score = (base * reliability).coerceIn(0f, 1f)

    val tempoText =
        when {
            outgoing == null || incoming == null -> "tempo ?"
            tempoCompatible -> "tempo ✓ ${formatSpeed(tempoSpeed!!)}x"
            else -> "tempo ✗ (${outgoing.bpm.toInt()} vs ${incoming.bpm.toInt()})"
        }
    val keyText =
        when {
            !keyKnown -> "key ?"
            keyCompatible -> "key ✓ ${outgoingKey!!.camelot}→${incomingKey!!.camelot}"
            else -> "key ✗ (${outgoingKey!!.camelot} vs ${incomingKey!!.camelot})"
        }
    val summary = "score ${(score * 100).toInt()}% | $tempoText | $keyText"

    return MixCompatibility(tempoSpeed, tempoCompatible, keyCompatible, score, summary)
}

private fun formatSpeed(speed: Float): String {
    val scaled = (speed * 100).toInt()
    return "${scaled / 100}.${(scaled % 100).toString().padStart(2, '0')}"
}
