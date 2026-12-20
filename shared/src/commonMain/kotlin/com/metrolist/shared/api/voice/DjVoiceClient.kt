package com.metrolist.shared.api.voice

import com.metrolist.shared.network.createHttpClient
import com.metrolist.shared.playback.DjDiagnostics
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readBytes
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/** DJ mode (Phase Voz): one voice the ElevenLabs account can speak with. */
data class DjVoice(
    val id: String,
    val name: String,
    val labels: Map<String, String> = emptyMap(),
)

/**
 * DJ mode (Phase Voz): the announcer's link to ElevenLabs. It lists the account's voices (so the AI brain
 * can pick one by context) and turns a written line into speech (MP3 bytes). Network only; it never plays
 * audio or stores a key — the caller supplies the key and plays the result. Failures return null/empty so
 * the DJ simply stays silent rather than interrupting playback with an error.
 */
class DjVoiceClient(
    private val httpClient: HttpClient = createHttpClient(),
) {
    private val synthesisLock = Mutex()
    private val audioCache = LinkedHashMap<String, ByteArray>()

    @Volatile
    private var blocked: Pair<String, String>? = null

    /** Lists the voices the [apiKey]'s account can use. Empty when the key is missing or the call fails. */
    suspend fun listVoices(apiKey: String): List<DjVoice> {
        if (apiKey.isBlank()) return emptyList()
        return runCatching {
            val response =
                httpClient.get("$BASE_URL/voices") {
                    header(API_KEY_HEADER, apiKey)
                }
            if (!response.status.isSuccess()) {
                if (response.status.value == 401) blockIfAccountRefused(apiKey, 401, "")
                DjDiagnostics.log { "voice list failed: HTTP ${response.status.value}" }
                return emptyList()
            }
            Json
                .parseToJsonElement(response.bodyAsText())
                .jsonObject["voices"]
                ?.jsonArray
                ?.mapNotNull { element ->
                    val voice = element.jsonObject
                    val id = voice["voice_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val name = voice["name"]?.jsonPrimitive?.contentOrNull ?: id
                    val labels =
                        voice["labels"]
                            ?.jsonObject
                            ?.mapValues { (_, value) -> value.jsonPrimitive.contentOrNull.orEmpty() }
                            ?.filterValues(String::isNotBlank)
                            .orEmpty()
                    DjVoice(id, name, labels)
                }.orEmpty()
                .also { voices -> DjDiagnostics.log { "voice list: ${voices.size} voices" } }
        }.onFailure { error ->
            DjDiagnostics.log { "voice list error ${DjDiagnostics.describeError(error, apiKey)}" }
        }.getOrDefault(emptyList())
    }

    /**
     * Synthesizes [text] with [voiceId] and returns the spoken MP3 bytes, or null on any failure. Defaults
     * to a multilingual model so Spanish lines sound natural. Each line is billed once: the audio is kept for
     * reuse, and an account without credits or with a rejected key gets no further requests (see [blockedReason]).
     */
    suspend fun synthesize(
        apiKey: String,
        voiceId: String,
        text: String,
        modelId: String = DEFAULT_MODEL,
    ): ByteArray? {
        if (apiKey.isBlank() || voiceId.isBlank() || text.isBlank()) return null
        // One request at a time, so a second ask for the same line waits for the first and reuses its audio.
        return synthesisLock.withLock {
            blockedReason(apiKey)?.let { reason ->
                DjDiagnostics.log { "voice synth skipped: $reason" }
                return@withLock null
            }
            val cacheKey = "$modelId|$voiceId|$text"
            audioCache.remove(cacheKey)?.let { cached ->
                audioCache[cacheKey] = cached
                DjDiagnostics.log { "voice synth reused cached audio: ${cached.size} bytes" }
                return@withLock cached
            }
            requestSpeech(apiKey, voiceId, text, modelId)?.also { bytes ->
                audioCache[cacheKey] = bytes
                while (audioCache.size > AUDIO_CACHE_MAX) audioCache.remove(audioCache.keys.first())
            }
        }
    }

    /**
     * Why ElevenLabs is not being called for [apiKey], or null when it is. Set after the account answered
     * that it has no credits or rejected the key, and cleared by a different key or [clearBlock].
     */
    fun blockedReason(apiKey: String): String? = blocked?.takeIf { it.first == apiKey }?.second

    /** Lets an explicit voice test try again, for example after credits were added to the same key. */
    fun clearBlock() {
        blocked = null
    }

    private suspend fun requestSpeech(
        apiKey: String,
        voiceId: String,
        text: String,
        modelId: String,
    ): ByteArray? {
        val started = TimeSource.Monotonic.markNow()
        return runCatching {
            val body: JsonObject =
                buildJsonObject {
                    put("text", JsonPrimitive(text))
                    put("model_id", JsonPrimitive(modelId))
                }
            val response =
                httpClient.post("$BASE_URL/text-to-speech/$voiceId") {
                    header(API_KEY_HEADER, apiKey)
                    header("Accept", AUDIO_MIME)
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                }
            if (!response.status.isSuccess()) {
                val status = response.status.value
                val errorBody = runCatching { response.bodyAsText() }.getOrDefault("")
                blockIfAccountRefused(apiKey, status, errorBody)
                DjDiagnostics.log {
                    "voice synth failed: HTTP $status model=$modelId voice=$voiceId " +
                        "${started.elapsedNow().inWholeMilliseconds}ms"
                }
                return null
            }
            response.readBytes().takeIf { it.isNotEmpty() }.also { bytes ->
                DjDiagnostics.log {
                    "voice synth ok: ${bytes?.size ?: 0} bytes, ${text.length} chars, model=$modelId voice=$voiceId " +
                        "${started.elapsedNow().inWholeMilliseconds}ms"
                }
            }
        }.onFailure { error ->
            DjDiagnostics.log { "voice synth error ${DjDiagnostics.describeError(error, apiKey)}" }
        }.getOrNull()
    }

    // Retrying these only repeats the refusal: 402 is an account out of credits, 401 a rejected key or used-up
    // quota, and a 429 that names the quota will not clear within the session.
    private fun blockIfAccountRefused(
        apiKey: String,
        status: Int,
        errorBody: String,
    ) {
        val reason =
            when {
                status == 402 -> "ElevenLabs reported no credits left (HTTP 402)"
                status == 401 -> "ElevenLabs rejected the key or its quota (HTTP 401)"
                status == 429 && errorBody.contains("quota", ignoreCase = true) -> "ElevenLabs quota exceeded (HTTP 429)"
                else -> return
            }
        blocked = apiKey to reason
        DjDiagnostics.log { "voice disabled for this key until it changes or the voice test runs: $reason" }
    }

    private companion object {
        const val BASE_URL = "https://api.elevenlabs.io/v1"
        const val API_KEY_HEADER = "xi-api-key"
        const val AUDIO_MIME = "audio/mpeg"
        const val DEFAULT_MODEL = "eleven_multilingual_v2"

        // Enough for the line just spoken and a few recent ones; MP3 lines are tens of kilobytes.
        const val AUDIO_CACHE_MAX = 6
    }
}
