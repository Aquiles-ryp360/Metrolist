package com.metrolist.shared.playback

import com.metrolist.shared.api.lyrics.LyricsTranslationClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.time.TimeSource

/**
 * The AI credentials the DJ uses to corroborate the
 * offline BPM, resolved from settings. Either a dedicated key or the shared lyrics-translation AI.
 */
data class DjAiCredentials(
    val provider: String,
    val apiKey: String,
    val baseUrl: String,
    val model: String,
)

/**
 * Asks the configured AI for a song's tempo so the
 * offline DSP estimate can be corroborated (see [corroboratedConfidence]). It reuses the app's
 * existing AI engine ([LyricsTranslationClient]) and never decides the BPM on its own: a wrong or
 * missing answer only leaves the offline confidence untouched.
 *
 * Answers are cached per track so the rate-limited AI is queried at most once per song. A model
 * that answers HTTP 429 is paused and, on Gemini, the lookup moves to the provider's lighter
 * default model (see [DjAiQuota]). Failed lookups are not cached, so a song can still be corroborated once the quota recovers.
 */
class DjAiBpmOracle(
    private val client: LyricsTranslationClient,
) {
    private val cache = mutableMapOf<String, Float?>()
    private val mutex = Mutex()

    suspend fun bpmFor(
        videoId: String,
        title: String,
        artist: String?,
        credentials: DjAiCredentials,
    ): Float? {
        if (title.isBlank()) return null
        mutex.withLock { if (cache.containsKey(videoId)) return cache[videoId] }
        val answer = query(title, artist, credentials) ?: return null
        val bpm = parseBpm(answer)
        DjDiagnostics.log { "ai bpm answer for $videoId: ${bpm ?: "unparsed"}" }
        mutex.withLock { cache[videoId] = bpm }
        return bpm
    }

    private suspend fun query(
        title: String,
        artist: String?,
        credentials: DjAiCredentials,
    ): String? {
        val song = if (artist.isNullOrBlank()) "\"$title\"" else "\"$title\" by $artist"
        val systemPrompt =
            "You are a music tempo reference with web search. Look up the song's tempo and reply " +
                "with only its integer BPM, nothing else. If you cannot find it, reply 0."
        val userPrompt = "What is the tempo in BPM of the song $song?"
        val schema =
            buildJsonObject {
                put("type", JsonPrimitive("object"))
                put(
                    "properties",
                    buildJsonObject {
                        put("bpm", buildJsonObject { put("type", JsonPrimitive("integer")) })
                    },
                )
                put("required", JsonArray(listOf(JsonPrimitive("bpm"))))
                put("additionalProperties", JsonPrimitive(false))
            }
        for (model in DjAiQuota.modelsFor(credentials)) {
            var attempt = 0
            while (attempt < MAX_ATTEMPTS) {
                val started = TimeSource.Monotonic.markNow()
                val result =
                    client.askGrounded(
                        provider = credentials.provider,
                        apiKey = credentials.apiKey,
                        baseUrl = credentials.baseUrl,
                        model = model,
                        systemPrompt = systemPrompt,
                        userPrompt = userPrompt,
                        schemaName = "song_tempo",
                        schema = schema,
                        maxTokens = MAX_TOKENS,
                        temperature = 0.0,
                    )
                DjDiagnostics.log {
                    val outcome =
                        result.fold(
                            { "ok ${it.length} chars" },
                            { "error ${DjDiagnostics.describeError(it, credentials.apiKey)}" },
                        )
                    "ai bpm provider=${credentials.provider} model=$model attempt=${attempt + 1} " +
                        "${started.elapsedNow().inWholeMilliseconds}ms $outcome"
                }
                result.getOrNull()?.let { return it }
                val pausedSeconds = DjAiQuota.pauseIfExhausted(credentials, model, result.exceptionOrNull())
                if (pausedSeconds != null) {
                    DjDiagnostics.log { "ai bpm model=$model rate limited, paused ${pausedSeconds}s" }
                    break
                }
                attempt++
                if (attempt < MAX_ATTEMPTS) delay(BACKOFF_MS * attempt)
            }
        }
        return null
    }

    private fun parseBpm(content: String): Float? {
        runCatching {
            Json
                .parseToJsonElement(content)
                .jsonObject["bpm"]
                ?.jsonPrimitive
                ?.int
        }.getOrNull()
            ?.let { return if (it in VALID_BPM) it.toFloat() else null }
        // Grounded answers come back as plain text (optionally with prose or citations): take the
        // first standalone 2-3 digit number in a plausible tempo range, so a stray year or count
        // (e.g. a release date) is not mistaken for the BPM.
        return BPM_TOKEN
            .findAll(content)
            .mapNotNull { it.value.toIntOrNull() }
            .firstOrNull { it in VALID_BPM }
            ?.toFloat()
    }

    companion object {
        private const val MAX_ATTEMPTS = 3
        private const val BACKOFF_MS = 4_000L

        // Thinking models (Gemini 2.5) spend output tokens reasoning before the answer.
        private const val MAX_TOKENS = 1_024
        private val VALID_BPM = 30..300
        private val BPM_TOKEN = Regex("\\b\\d{2,3}\\b")
    }
}
