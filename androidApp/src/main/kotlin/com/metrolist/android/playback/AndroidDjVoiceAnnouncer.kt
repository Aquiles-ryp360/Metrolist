package com.metrolist.android.playback

import android.content.Context
import com.metrolist.shared.api.voice.DjVoice
import com.metrolist.shared.api.voice.DjVoiceAnnouncer
import com.metrolist.shared.api.voice.DjVoiceClient
import com.metrolist.shared.api.voice.DjVoiceTestResult
import com.metrolist.shared.playback.DjDiagnostics
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * DJ mode (Phase Voz): Android announcer. Fetches the account's voices and synthesizes lines through
 * [DjVoiceClient], writes the MP3 to the app cache, and plays it through the music player ([DjVoiceover]) with
 * the music ducked under it. Mirrors the desktop announcer; the ElevenLabs key lives in plain settings so it
 * loads even when the OS keystore does not.
 */
class AndroidDjVoiceAnnouncer(
    private val context: Context,
    private val voiceClient: DjVoiceClient = DjVoiceClient(),
) : DjVoiceAnnouncer {
    override suspend fun availableVoices(): List<DjVoice> = voiceClient.listVoices(Settings.shared.djVoiceApiKey)

    override suspend fun announce(
        text: String,
        voiceId: String,
    ): Boolean {
        val key = Settings.shared.djVoiceApiKey
        if (key.isBlank()) return false
        val bytes = voiceClient.synthesize(key, voiceId, text)
        if (bytes == null || bytes.isEmpty()) return false
        return playBytes(bytes)
    }

    override suspend fun test(sampleText: String): DjVoiceTestResult {
        val key = Settings.shared.djVoiceApiKey
        if (key.isBlank()) return DjVoiceTestResult.MISSING_KEY
        // An explicit test may follow a recharge on the same key, so it gets one fresh try.
        voiceClient.clearBlock()
        val voices = voiceClient.listVoices(key)
        if (voices.isEmpty()) return DjVoiceTestResult.NO_VOICES
        val bytes = voiceClient.synthesize(key, voices.first().id, sampleText) ?: return DjVoiceTestResult.SYNTH_FAILED
        return if (playBytes(bytes)) DjVoiceTestResult.OK else DjVoiceTestResult.PLAYBACK_FAILED
    }

    override fun unavailableReason(): String? = voiceClient.blockedReason(Settings.shared.djVoiceApiKey)

    private suspend fun playBytes(bytes: ByteArray): Boolean {
        val player =
            DjVoiceover.player ?: run {
                DjDiagnostics.log { "voice playback skipped: no voiceover player" }
                return false
            }
        val file =
            withContext(Dispatchers.IO) {
                runCatching {
                    File.createTempFile("dj-voice-", ".mp3", context.cacheDir).apply { writeBytes(bytes) }
                }.getOrNull()
            } ?: return false
        return try {
            player.speakVoiceover(file.absolutePath).also { played -> DjDiagnostics.log { "voice playback played=$played" } }
        } finally {
            withContext(Dispatchers.IO) { runCatching { file.delete() } }
        }
    }
}
