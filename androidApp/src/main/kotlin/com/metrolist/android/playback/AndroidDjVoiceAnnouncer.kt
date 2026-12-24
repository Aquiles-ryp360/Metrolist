package com.metrolist.android.playback

import android.content.Context
import com.metrolist.shared.api.voice.DjVoice
import com.metrolist.shared.api.voice.DjVoiceAnnouncer
import com.metrolist.shared.api.voice.DjVoiceClient
import com.metrolist.shared.api.voice.DjVoiceTestResult
import com.metrolist.shared.playback.DjDiagnostics
import com.metrolist.shared.playback.DjLineVolume
import com.metrolist.shared.playback.DjSpeechMeter
import com.metrolist.shared.playback.voiceoverGainDb
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
        volume: DjLineVolume,
    ): Boolean {
        val key = Settings.shared.djVoiceApiKey
        if (key.isBlank()) return false
        val bytes = voiceClient.synthesize(key, voiceId, text)
        if (bytes == null || bytes.isEmpty()) return false
        return playBytes(bytes, volume)
    }

    override suspend fun test(sampleText: String): DjVoiceTestResult {
        val key = Settings.shared.djVoiceApiKey
        if (key.isBlank()) return DjVoiceTestResult.MISSING_KEY
        val voices = voiceClient.listVoices(key)
        if (voices.isEmpty()) return DjVoiceTestResult.NO_VOICES
        val bytes = voiceClient.synthesize(key, voices.first().id, sampleText, reuse = false) ?: return DjVoiceTestResult.SYNTH_FAILED
        return if (playBytes(bytes, DjLineVolume.NORMAL)) DjVoiceTestResult.OK else DjVoiceTestResult.PLAYBACK_FAILED
    }

    private suspend fun playBytes(
        bytes: ByteArray,
        volume: DjLineVolume,
    ): Boolean {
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
            player.speakVoiceover(file.absolutePath) { gainDb(file, volume) }.also { played ->
                DjDiagnostics.log { "voice playback played=$played" }
            }
        } finally {
            withContext(Dispatchers.IO) { runCatching { file.delete() } }
        }
    }

    // ElevenLabs voices are not equally loud, some much quieter than others.
    private suspend fun gainDb(
        file: File,
        volume: DjLineVolume,
    ): Float {
        val levelDb = withContext(Dispatchers.IO) { runCatching { speechLevelDb(file) }.getOrNull() }
        val gainDb = voiceoverGainDb(levelDb, volume)
        DjDiagnostics.log { "voice level ${levelDb ?: "unknown"} dB, ${volume.id}, gain $gainDb dB" }
        return gainDb
    }

    private fun speechLevelDb(file: File): Float? {
        val probe = MediaCodecPcmProbe.open(file) ?: return null
        try {
            val meter = DjSpeechMeter(probe.sampleRate, probe.channels)
            while (true) {
                val frame = probe.readPcmFrame() ?: break
                val samples = ShortArray(frame.size / 2)
                ByteBuffer
                    .wrap(frame)
                    .order(ByteOrder.nativeOrder())
                    .asShortBuffer()
                    .get(samples)
                meter.add(samples)
            }
            return meter.levelDb()
        } finally {
            probe.close()
        }
    }
}
