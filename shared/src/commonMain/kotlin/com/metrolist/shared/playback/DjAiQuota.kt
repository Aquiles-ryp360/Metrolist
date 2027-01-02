/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import com.metrolist.shared.api.lyrics.AiProtocol
import com.metrolist.shared.api.lyrics.AiProviderPresets
import com.metrolist.shared.api.lyrics.LyricsTranslationHttpException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Remembers which models have run out of requests, because asking an exhausted one again only burns more of its quota.
 * Providers count per key and model, whatever the DJ asked for, so everything that the DJ asks shares it.
 */
internal object DjAiQuota {
    private val pausedUntil = mutableMapOf<Pair<String, String>, Long>()
    private val mutex = Mutex()

    /**
     * The models that may be asked now: the configured one and, on Gemini, the provider's lighter default, which has a
     * free-tier quota of its own. Empty while all of them are paused.
     */
    suspend fun modelsFor(credentials: DjAiCredentials): List<String> {
        val isGemini = AiProviderPresets.protocolFor(credentials.provider, credentials.baseUrl, credentials.model) == AiProtocol.GEMINI
        val lighter = AiProviderPresets.find("Gemini")?.defaultModel?.takeIf { isGemini }
        val now = now()
        return mutex.withLock {
            listOfNotNull(credentials.model, lighter)
                .filter { it.isNotBlank() && (pausedUntil[credentials.apiKey to it] ?: 0L) <= now }
                .distinct()
        }
    }

    /** Pauses [model] when [error] says that its quota is used up, and returns for how many seconds. Null for other errors. */
    suspend fun pauseIfExhausted(
        credentials: DjAiCredentials,
        model: String,
        error: Throwable?,
    ): Long? {
        if (error !is LyricsTranslationHttpException || error.statusCode != 429) return null
        val now = now()
        val until = retryAt(error, now)
        mutex.withLock { pausedUntil[credentials.apiKey to model] = until }
        return (until - now) / 1_000
    }

    /**
     * A daily quota waits an hour between attempts, whatever shorter wait the answer names. Otherwise Gemini puts the wait
     * in the body as `"retryDelay": "37s"` and other providers use the standard headers.
     */
    private fun retryAt(
        error: LyricsTranslationHttpException,
        now: Long,
    ): Long {
        if ("PerDay" in error.responseBody) return now + DAILY_PAUSE_MS
        RETRY_DELAY
            .find(error.responseBody)
            ?.groupValues
            ?.get(1)
            ?.toDoubleOrNull()
            ?.let { return now + (it * 1_000).toLong() }
        return error.retryAtMillis(now) ?: (now + DEFAULT_PAUSE_MS)
    }

    private fun now() = Clock.System.now().toEpochMilliseconds()

    private const val DEFAULT_PAUSE_MS = 60_000L
    private const val DAILY_PAUSE_MS = 3_600_000L
    private val RETRY_DELAY = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+(?:\\.\\d+)?)s\"")
}
