package com.metrolist.shared.api.voice

/** DJ mode (Phase Voz): the outcome of a voice self-test, so the UI can report exactly what happened. */
enum class DjVoiceTestResult {
    OK,
    MISSING_KEY,
    NO_VOICES,
    SYNTH_FAILED,
    PLAYBACK_FAILED,
}

/**
 * DJ mode (Phase Voz): plays the announcer's speech over the music. Platform-provided (desktop speaks through
 * the audio engine with ducking); resolved from DI, and absent on platforms that do not support it yet.
 */
interface DjVoiceAnnouncer {
    /** The voices the configured ElevenLabs key can use, for the brain to choose from. Empty when unavailable. */
    suspend fun availableVoices(): List<DjVoice>

    /** Synthesizes [text] with [voiceId] and plays it over the music with ducking. Returns true when it played. */
    suspend fun announce(
        text: String,
        voiceId: String,
    ): Boolean

    /** End-to-end self-test: lists voices, speaks [sampleText] with the first one, and plays it. */
    suspend fun test(sampleText: String): DjVoiceTestResult

    /** Why the announcer will not speak now (for example the voice account ran out of credits), or null. */
    fun unavailableReason(): String? = null
}
