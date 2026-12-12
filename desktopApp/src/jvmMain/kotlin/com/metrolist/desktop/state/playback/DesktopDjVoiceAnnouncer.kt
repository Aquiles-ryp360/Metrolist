package com.metrolist.desktop.state.playback

import com.metrolist.shared.api.voice.DjVoice
import com.metrolist.shared.api.voice.DjVoiceAnnouncer
import com.metrolist.shared.api.voice.DjVoiceClient
import com.metrolist.shared.api.voice.DjVoiceTestResult
import com.metrolist.shared.settings.Settings
import java.io.File

/**
 * DJ mode (Phase Voz): desktop announcer. Fetches the account's voices and synthesizes lines through
 * [DjVoiceClient], writes the MP3 to a temporary file, and plays it through the audio engine with the music
 * ducked under it. The ElevenLabs key lives in plain settings so it loads even when the OS keyring does not.
 */
class DesktopDjVoiceAnnouncer(
    private val voiceClient: DjVoiceClient = DjVoiceClient(),
) : DjVoiceAnnouncer {
    override suspend fun availableVoices(): List<DjVoice> = voiceClient.listVoices(Settings.shared.djVoiceApiKey)

    override suspend fun announce(
        text: String,
        voiceId: String,
    ): Boolean {
        val key = Settings.shared.djVoiceApiKey
        if (key.isBlank()) {
            println("[DJ-VOICE] skipped: no ElevenLabs key")
            return false
        }
        val bytes = voiceClient.synthesize(key, voiceId, text)
        if (bytes == null || bytes.isEmpty()) {
            println("[DJ-VOICE] synth failed (null/empty) for voice $voiceId")
            return false
        }
        val played = playBytes(bytes)
        println("[DJ-VOICE] synth ${bytes.size} bytes, voice $voiceId -> played=$played")
        return played
    }

    override suspend fun test(sampleText: String): DjVoiceTestResult {
        val key = Settings.shared.djVoiceApiKey
        if (key.isBlank()) return DjVoiceTestResult.MISSING_KEY
        val voices = voiceClient.listVoices(key)
        if (voices.isEmpty()) return DjVoiceTestResult.NO_VOICES
        val bytes = voiceClient.synthesize(key, voices.first().id, sampleText) ?: return DjVoiceTestResult.SYNTH_FAILED
        return if (playBytes(bytes)) DjVoiceTestResult.OK else DjVoiceTestResult.PLAYBACK_FAILED
    }

    private suspend fun playBytes(bytes: ByteArray): Boolean {
        val file = runCatching { File.createTempFile("dj-voice-", ".mp3").apply { writeBytes(bytes) } }.getOrNull() ?: return false
        return try {
            PlayerState.player.speakVoiceover(file.absolutePath)
        } finally {
            runCatching { file.delete() }
        }
    }
}
