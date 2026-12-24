/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import com.metrolist.shared.api.voice.DjVoice
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/** DJ mode (Phase Cola): one track as the AI brain sees it — the offline "hands" measurements. */
data class DjTrackHands(
    val title: String,
    val artist: String?,
    val bpm: Float?,
    val bpmConfidence: Float?,
    val camelot: String?,
    val keyConfidence: Float?,
    val durationMs: Long? = null,
    val introEndMs: Long? = null,
)

/**
 * DJ mode (Phase Cola): the brain's plan for one transition — the commands it hands to the DSP.
 *
 * [blendSeconds] is the crossfade length, [beatmatch]/[matchKey] ask the engine to lock tempo and
 * respect the Camelot wheel, [effects] names the transition effects to apply (a subset of
 * [DjEffect]), and [cutEarly]/[cutAtSeconds] let the brain end the outgoing track before its natural
 * end, like a real DJ. [mode] is the way of mixing it picked among the ones offered to it, null when none were or it
 * named none of them. [reason] is a short human line for diagnostics.
 */
data class DjMixPlan(
    val blendSeconds: Int,
    val beatmatch: Boolean,
    val matchKey: Boolean,
    val effects: Set<String>,
    val cutEarly: Boolean,
    val cutAtSeconds: Int,
    val reason: String,
    val mode: DjMixMode? = null,
)

/** DJ mode (Phase Cola): one upcoming track the brain may pick as the next to play, by metadata only. */
data class DjCandidate(
    val id: String,
    val title: String,
    val artist: String?,
)

/** DJ mode (Phase Voz): a spoken announcement the brain wrote plus the voice it chose to say it with. */
data class DjNarration(
    val text: String,
    val voiceId: String,
    val volume: DjLineVolume = DjLineVolume.NORMAL,
)

/** Transition effects the DJ brain may request; kept as the stable vocabulary shared with the prompt. */
object DjEffect {
    const val BASS_SWAP = "bass_swap"
    const val FILTER_OUT = "filter_out"
    const val ECHO = "echo"

    val all = listOf(BASS_SWAP, FILTER_OUT, ECHO)
}

/**
 * DJ mode (Phase Cola): the AI "brain". Where [DjAiBpmOracle] corroborates one number, this reasons
 * over all the hands (tempo, key, ending shape, their compatibility) and decides how to mix one track
 * into the next — blend length, beatmatch, harmonic mixing, transition effects, and whether to cut the
 * outgoing track early, like a real DJ. It reuses the app's AI engine ([LyricsTranslationClient])
 * through its structured path — plain JSON, no web grounding — so it never touches the rate-limited
 * search the BPM lookup needs.
 *
 * [planTransition] is read-first: it returns a plan the caller logs and (later) executes, so the
 * brain's judgement can be confirmed before it is handed control of the audio.
 */
class DjAiSetOracle(
    private val client: LyricsTranslationClient,
) {
    suspend fun planTransition(
        outgoing: DjTrackHands,
        incoming: DjTrackHands,
        compatibilitySummary: String,
        maxBlendSeconds: Int,
        credentials: DjAiCredentials,
        bold: Boolean = false,
        specialModes: List<DjMixMode> = emptyList(),
        recentModes: List<DjMixMode> = emptyList(),
    ): DjMixPlan? {
        val modes = if (specialModes.isEmpty()) emptyList() else listOf(DjMixMode.BLEND) + specialModes
        val systemPrompt =
            "You are the brain of an AI DJ inside a music player, mixing one continuous set like a real club " +
                "DJ. You never touch the audio; you direct the DSP engine — your hands — and it executes your " +
                "plan.\n\n" +
                "For each track you are given measured values you can trust: tempo (BPM with a 0-1 confidence), " +
                "musical key (Camelot, e.g. 8A, with a confidence), track length, and a summary of how the " +
                "outgoing track mixes into the incoming one.\n\n" +
                "Decide these fields for this one transition:\n" +
                "- beatmatch: your default move and the heart of DJing. Set it true when the two tempos are " +
                "within about 6% (fold octaves first, so 85≈88 and 125≈128) and both beats are at least " +
                "moderately steady — moderate confidence is enough, and a key clash never blocks a beatmatch.\n" +
                "- blendSeconds: equal-power crossfade length, 0 to $maxBlendSeconds. On a beatmatch use a long " +
                "blend spread across a phrase (dance tracks run in 16/32/64-beat phrases) so the mix is clearly " +
                "audible; when the incoming reports an intro length, set it close to that intro so the intro " +
                "plays under the outgoing and the drop lands as the outgoing leaves. Use a short blend or 0 (a " +
                "hard cut) only when the tempos are genuinely too far apart or a beat is too weak to match.\n" +
                "- matchKey: true only for a harmonically compatible Camelot move — the same key, its relative " +
                "(same number, swap A/B, 8A<->8B), or one step (+/-1, 8A->7A or 8A->9A). For any other pair set " +
                "it false and lean on bass_swap, not a cut.\n" +
                "- effects: any of ${DjEffect.all.joinToString(", ")}. Never let two basslines play at once, so " +
                "include bass_swap on every real blend; filter_out high-passes the outgoing late in the blend; " +
                "echo adds a tail.\n" +
                (
                    if (bold) {
                        "- cutEarly + cutAtSeconds (TEST MODE, be aggressive): cut the outgoing track before it " +
                            "finishes on MOST transitions, even when it mixes smoothly, so the mid-song cut is clearly " +
                            "audible. Set cutEarly true and cutAtSeconds to about 60-75% of the outgoing track's length " +
                            "(later than now, before its end). Only skip the cut with a strong musical reason.\n\n"
                    } else {
                        "- cutEarly + cutAtSeconds: a real DJ need not play every track to its end — optionally cut the " +
                            "outgoing before its natural end when the energy calls for it, giving the second to cut at.\n\n"
                    }
                ) +
                (if (modes.isEmpty()) "" else modeInstructions(specialModes)) +
                "Keep the energy flowing: prefer mixing tracks of similar energy, read a small tempo rise as a " +
                "lift and a drop as an ease-off, and avoid jarring jumps. Answer only with the structured fields " +
                "plus a short reason."
        val userPrompt =
            "Outgoing track: ${describe(outgoing)}.\n" +
                "Incoming track: ${describe(incoming)}.\n" +
                "Engine compatibility: $compatibilitySummary.\n" +
                (
                    if (modes.isEmpty()) {
                        ""
                    } else {
                        "How the last transitions were mixed, oldest first: " +
                            "${recentModes.joinToString(", ") { it.id }.ifEmpty { "none yet" }}.\n"
                    }
                ) +
                "\n" +
                "Give the transition plan."
        val content =
            ask("plan", credentials) {
                client.askStructured(
                    provider = credentials.provider,
                    apiKey = credentials.apiKey,
                    baseUrl = credentials.baseUrl,
                    model = credentials.model,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    schemaName = "dj_mix_plan",
                    schema = planSchema(modes),
                    maxTokens = MAX_TOKENS,
                )
            } ?: return null
        return parse(content, maxBlendSeconds)?.let { plan -> plan.copy(mode = plan.mode?.takeIf { it in modes }) }
    }

    private fun modeInstructions(specialModes: List<DjMixMode>): String =
        "- mode: how this transition is mixed. \"${DjMixMode.BLEND.id}\" is the usual one and uses the fields above. The " +
            "engine has checked that this pair also allows:\n" +
            specialModes.joinToString("") { mode ->
                when (mode) {
                    DjMixMode.DROP -> {
                        "  \"${mode.id}\": the outgoing track is filtered, cut one beat short with an echo, and the " +
                            "incoming one lands at full power on beat 1. For energy and surprise.\n"
                    }

                    DjMixMode.MASHUP -> {
                        "  \"${mode.id}\": both tracks play together for several bars, the rhythm of the outgoing under " +
                            "the melody of the incoming, then a build-up and a drop. For two songs that would be fun " +
                            "to hear at once.\n"
                    }

                    // Acapellas are planned songs ahead, by their lyrics.
                    DjMixMode.ACAPELLA, DjMixMode.BLEND -> {
                        ""
                    }
                }
            } +
            "Those are spontaneous moments, not a habit: pick one about one time in three that it is offered, when these " +
            "two songs in particular call for it, and prefer the one you used longer ago.\n\n"

    /**
     * DJ mode (Phase Cola, C1): order the set. Given the current track's measured hands and the upcoming
     * candidates (title + artist only), the brain picks which should play next for the smoothest DJ flow —
     * similar energy and genre, mixable tempo and key, judged from what it knows of each song. Returns the
     * chosen id, or null if it cannot decide; the caller then moves that track to the next slot so the DSP
     * actually gets a mixable pairing instead of a random one.
     */
    suspend fun chooseNextTrack(
        current: DjTrackHands,
        candidates: List<DjCandidate>,
        credentials: DjAiCredentials,
    ): String? {
        if (candidates.size < 2) return candidates.firstOrNull()?.id
        val systemPrompt =
            "You are the brain of an AI DJ building one continuous set. Choose which upcoming candidate " +
                "should play NEXT after the current track so the two can actually be beat-matched and blended. " +
                "The single most important factor is TEMPO: strongly prefer a candidate whose typical BPM is " +
                "close to the current track's measured BPM (within roughly 6%, counting half/double time), and " +
                "avoid large tempo jumps (for example, do NOT follow an ~88 BPM track with a ~130 BPM one). " +
                "After tempo, keep the energy and genre coherent. You know each candidate's usual tempo, style " +
                "and era from its title and artist. Answer only with the chosen id and a short reason."
        val list =
            candidates.joinToString("\n") { candidate ->
                val name = if (candidate.artist.isNullOrBlank()) candidate.title else "${candidate.title} by ${candidate.artist}"
                "- id ${candidate.id}: $name"
            }
        val userPrompt =
            "Current track: ${describe(current)}.\n" +
                "Upcoming candidates:\n$list\n\n" +
                "Choose the id that should play next."
        val schema =
            buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("id", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("reason", buildJsonObject { put("type", JsonPrimitive("string")) })
                    },
                )
                put("required", JsonArray(listOf("id", "reason").map(::JsonPrimitive)))
                put("additionalProperties", JsonPrimitive(false))
            }
        val content =
            ask("next_track", credentials) {
                client.askStructured(
                    provider = credentials.provider,
                    apiKey = credentials.apiKey,
                    baseUrl = credentials.baseUrl,
                    model = credentials.model,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    schemaName = "dj_next_track",
                    schema = schema,
                    maxTokens = MAX_TOKENS,
                )
            } ?: return null
        val chosen =
            runCatching {
                Json
                    .parseToJsonElement(content)
                    .jsonObject["id"]
                    ?.jsonPrimitive
                    ?.contentOrNull
            }.getOrNull()
        return chosen?.takeIf { id -> candidates.any { it.id == id } }
    }

    /**
     * Acapella mixes: read the lyrics of the upcoming [tracks] and choose which phrase of one to sing over which other,
     * among the pairs in [fits] that can be mixed at all. Null when the AI did not answer.
     */
    suspend fun chooseAcapellas(
        tracks: List<DjSungTrack>,
        fits: List<DjAcapellaFit>,
        credentials: DjAiCredentials,
    ): List<DjAcapellaIdea>? {
        val userPrompt = djAcapellaUserPrompt(tracks, fits)
        val content =
            ask("acapella (${userPrompt.length} chars)", credentials) {
                client.askStructured(
                    provider = credentials.provider,
                    apiKey = credentials.apiKey,
                    baseUrl = credentials.baseUrl,
                    model = credentials.model,
                    systemPrompt = DJ_ACAPELLA_SYSTEM_PROMPT,
                    userPrompt = userPrompt,
                    schemaName = "dj_acapella_mixes",
                    schema = djAcapellaSchema(),
                    maxTokens = ACAPELLA_MAX_TOKENS,
                )
            } ?: return null
        return parseDjAcapellaIdeas(content, tracks, fits)
    }

    /**
     * DJ mode (Phase Voz): optionally write a spoken line for the announcer to say over the incoming
     * track's intro, and pick a voice for it. [timeContext] is the human moment the caller derived from the
     * clock (e.g. "Saturday afternoon in summer"); [recentTitles] give the playlist's vibe; [voices] are the
     * account's voices to choose from. Returns null when the DJ should stay silent this time — about half the
     * transitions; [mustSpeak] forces a line after the caller's run of silent transitions.
     */
    suspend fun narrateTransition(
        incoming: DjTrackHands,
        recentTitles: List<String>,
        timeContext: String,
        language: String,
        voices: List<DjVoice>,
        credentials: DjAiCredentials,
        bold: Boolean = false,
        lastVoiceId: String? = null,
        recentLines: List<String> = emptyList(),
        lyricsExcerpt: String? = null,
        mustSpeak: Boolean = false,
    ): DjNarration? {
        if (voices.isEmpty()) return null
        val voiceList =
            voices.joinToString("\n") { voice ->
                val labels = voice.labels.entries.joinToString(", ") { (k, v) -> "$k: $v" }
                "- id ${voice.id}: ${voice.name}${if (labels.isBlank()) "" else " ($labels)"}"
            }
        val recent =
            recentTitles
                .filter { it.isNotBlank() }
                .takeIf { it.isNotEmpty() }
                ?.joinToString("; ")
                .orEmpty()
        val systemPrompt =
            "You are the voice of an AI radio DJ. Occasionally you say a spoken line over the intro of " +
                "the track coming up, like a real radio or club DJ hosting the set. Rules:\n" +
                "- Speak in $language. Write the line in that language only, whatever language the track names are in.\n" +
                "- Vary the length from line to line, the way a radio host does: often a quick hand-off of a few " +
                "words that just names the artist or the track; sometimes one natural sentence; and now and then a " +
                "longer, atmospheric comment of two or three sentences (at most about 40 words) that sets the scene " +
                "with the moment, the mood of the set or the song coming up. Pick the length that fits this song and " +
                "moment, and do not repeat the length of your recent lines.\n" +
                "- Sound natural: no robotic reading of metadata, no track durations or BPM, no emojis or stage " +
                "directions.\n" +
                "- The line is read aloud by text-to-speech, so write exactly how it should sound. Spell out " +
                "stylized titles and names the way they are pronounced: expand 'x' to 'por' (\"solo x ti\" → " +
                "\"solo por ti\"), read '&' as 'and'/'y', turn leetspeak or odd casing into normal words, and " +
                "drop symbols that would be read literally. Keep the name recognizable but speakable.\n" +
                "- Fit the moment and the vibe, and vary what you draw on from line to line: the set so far (the " +
                "run of tracks and artists already played and where the energy or genre is heading), the track or " +
                "artist coming up, or now and then the time of day or season. Do not open every line the same way — " +
                "leaning on the day or time each time gets stale.\n" +
                "- When an excerpt of the upcoming song's lyrics is given, you may let its theme or mood inspire the " +
                "line — but treat it as just one option alongside the set so far, the artist and the moment, and keep " +
                "varying which you lean on so it never becomes lyric-commentary every time. Never quote the lyrics " +
                "verbatim.\n" +
                "- Do not reuse the wording, opening or angle of your recent lines; each one should feel fresh.\n" +
                "- Choose a voice from the list whose labels (gender, age, accent, mood) fit the vibe, and vary it " +
                "across the set: alternate between male and female voices rather than always using the same one" +
                (lastVoiceId?.let { ", and avoid repeating the last voice ($it)" } ?: "") +
                ".\n" +
                "- volume is how loud the line is heard. It is \"normal\" for most lines. Only now and then, when the moment " +
                "asks for it, use \"softer\" for an intimate line or \"louder\" for an excited one.\n" +
                (
                    when {
                        mustSpeak -> {
                            "- The set has been quiet for a while: you must speak this time (speak=true).\n"
                        }

                        bold -> {
                            "- Speak on most transitions (speak=true) so the set feels hosted; stay silent only when a " +
                                "line would clearly intrude.\n"
                        }

                        else -> {
                            "- Speak on roughly every other transition (speak=true about half the time) so the set " +
                                "feels hosted; stay silent when a line would intrude or you just spoke.\n"
                        }
                    }
                ) +
                "Answer only with the structured fields."
        val recentLineList =
            recentLines
                .filter { it.isNotBlank() }
                .takeIf { it.isNotEmpty() }
                ?.joinToString("; ")
                .orEmpty()
        val lyrics = lyricsExcerpt?.trim().orEmpty()
        val userPrompt =
            "Track coming up: ${describe(incoming)}.\n" +
                (if (recent.isBlank()) "" else "Set so far (most recent last): $recent.\n") +
                (if (recentLineList.isBlank()) "" else "Your recent lines, do not echo them: $recentLineList.\n") +
                (if (lyrics.isBlank()) "" else "A few lines of the upcoming song's lyrics, for theme only: $lyrics\n") +
                "The moment: $timeContext.\n" +
                "Available voices:\n$voiceList\n\n" +
                "Decide whether to speak, and if so the line and the voice id."
        val schema =
            buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("speak", buildJsonObject { put("type", JsonPrimitive("boolean")) })
                        put("text", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put("voiceId", buildJsonObject { put("type", JsonPrimitive("string")) })
                        put(
                            "volume",
                            buildJsonObject {
                                put("type", JsonPrimitive("string"))
                                put("enum", JsonArray(DjLineVolume.entries.map { JsonPrimitive(it.id) }))
                            },
                        )
                    },
                )
                put("required", JsonArray(listOf("speak", "text", "voiceId", "volume").map(::JsonPrimitive)))
                put("additionalProperties", JsonPrimitive(false))
            }
        val content =
            ask("narration", credentials) {
                client.askStructured(
                    provider = credentials.provider,
                    apiKey = credentials.apiKey,
                    baseUrl = credentials.baseUrl,
                    model = credentials.model,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    schemaName = "dj_narration",
                    schema = schema,
                    maxTokens = NARRATION_MAX_TOKENS,
                )
            } ?: return null
        val parsed = runCatching { Json.parseToJsonElement(content).jsonObject }.getOrNull() ?: return null
        // When a line is forced, take any text the model wrote even if it still answered speak=false.
        if (!mustSpeak && parsed["speak"]?.jsonPrimitive?.booleanOrNull != true) return null
        val text =
            parsed["text"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.trim()
                .orEmpty()
        if (text.isBlank()) return null
        val requestedVoice = parsed["voiceId"]?.jsonPrimitive?.contentOrNull
        val voiceId = voices.firstOrNull { it.id == requestedVoice }?.id ?: voices.first().id
        // A model that leaves it out, or makes one up, gets the usual volume.
        val requestedVolume = (parsed["volume"] as? JsonPrimitive)?.contentOrNull
        val volume = DjLineVolume.entries.firstOrNull { it.id == requestedVolume } ?: DjLineVolume.NORMAL
        return DjNarration(text, voiceId, volume)
    }

    private suspend fun ask(
        label: String,
        credentials: DjAiCredentials,
        request: suspend () -> Result<String>,
    ): String? {
        val started = TimeSource.Monotonic.markNow()
        val result = request()
        DjDiagnostics.log {
            val outcome =
                result.fold(
                    { "ok ${it.length} chars" },
                    { "error ${DjDiagnostics.describeError(it, credentials.apiKey)}" },
                )
            "ai $label provider=${credentials.provider} model=${credentials.model} " +
                "${started.elapsedNow().inWholeMilliseconds}ms $outcome"
        }
        return result.getOrNull()
    }

    private fun describe(hands: DjTrackHands): String {
        val name = if (hands.artist.isNullOrBlank()) hands.title else "${hands.title} by ${hands.artist}"
        val tempo =
            hands.bpm?.let { "${it.roundToInt()} BPM (confidence ${percent(hands.bpmConfidence)})" } ?: "unknown tempo"
        val key =
            hands.camelot?.let { "Camelot $it (confidence ${percent(hands.keyConfidence)})" } ?: "unknown key"
        val length = hands.durationMs?.let { ", length ${it / 1000}s" }.orEmpty()
        val intro = hands.introEndMs?.let { ", intro about ${it / 1000}s long" }.orEmpty()
        return "\"$name\" ($tempo, $key$length$intro)"
    }

    private fun percent(value: Float?): String = value?.let { "${(it * 100).roundToInt()}%" } ?: "n/a"

    private fun planSchema(modes: List<DjMixMode>): JsonObject =
        buildJsonObject {
            put("type", JsonPrimitive("object"))
            put(
                "properties",
                buildJsonObject {
                    put("blendSeconds", intField())
                    put("beatmatch", boolField())
                    put("matchKey", boolField())
                    put(
                        "effects",
                        buildJsonObject {
                            put("type", JsonPrimitive("array"))
                            put(
                                "items",
                                buildJsonObject {
                                    put("type", JsonPrimitive("string"))
                                    put("enum", JsonArray(DjEffect.all.map(::JsonPrimitive)))
                                },
                            )
                        },
                    )
                    put("cutEarly", boolField())
                    put("cutAtSeconds", intField())
                    if (modes.isNotEmpty()) {
                        put(
                            "mode",
                            buildJsonObject {
                                put("type", JsonPrimitive("string"))
                                put("enum", JsonArray(modes.map { JsonPrimitive(it.id) }))
                            },
                        )
                    }
                    put("reason", buildJsonObject { put("type", JsonPrimitive("string")) })
                },
            )
            put(
                "required",
                JsonArray(
                    (
                        listOf("blendSeconds", "beatmatch", "matchKey", "effects", "cutEarly", "cutAtSeconds") +
                            listOfNotNull("mode".takeIf { modes.isNotEmpty() }) + "reason"
                    ).map(::JsonPrimitive),
                ),
            )
            put("additionalProperties", JsonPrimitive(false))
        }

    private fun intField(): JsonObject = buildJsonObject { put("type", JsonPrimitive("integer")) }

    private fun boolField(): JsonObject = buildJsonObject { put("type", JsonPrimitive("boolean")) }

    private fun parse(
        content: String,
        maxBlendSeconds: Int,
    ): DjMixPlan? =
        runCatching {
            val obj = Json.parseToJsonElement(content).jsonObject
            val effects =
                (obj["effects"] as? JsonArray)
                    .orEmptyArray()
                    .mapNotNull { it.jsonPrimitive.contentOrNull }
                    .filter { it in DjEffect.all }
                    .toSet()
            DjMixPlan(
                blendSeconds = obj.int("blendSeconds").coerceIn(0, maxBlendSeconds),
                beatmatch = obj.bool("beatmatch"),
                matchKey = obj.bool("matchKey"),
                effects = effects,
                cutEarly = obj.bool("cutEarly"),
                cutAtSeconds = obj.int("cutAtSeconds").coerceAtLeast(0),
                reason = obj["reason"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                mode = obj["mode"]?.jsonPrimitive?.contentOrNull?.let { id -> DjMixMode.entries.firstOrNull { it.id == id } },
            )
        }.getOrNull()

    private fun JsonObject.int(key: String): Int = this[key]?.jsonPrimitive?.intOrNull ?: 0

    private fun JsonObject.bool(key: String): Boolean = this[key]?.jsonPrimitive?.booleanOrNull ?: false

    private fun JsonArray?.orEmptyArray(): JsonArray = this ?: JsonArray(emptyList())

    private companion object {
        // A short structured plan plus headroom for thinking models (Claude, Gemini 2.5).
        private const val MAX_TOKENS = 700

        // A spoken line of up to about 40 words plus the voice choice, with headroom for thinking models.
        private const val NARRATION_MAX_TOKENS = 400

        // Up to three short mixes, with headroom for thinking models.
        private const val ACAPELLA_MAX_TOKENS = 4_000
    }
}
