package com.metrolist.shared.playback

/**
 * A minimal pull-based source of decoded PCM16 for the DJ detection probes. Each platform backs it with
 * its own decoder (FFmpeg on desktop, MediaCodec on Android) so the analysis loops below stay shared.
 * Frames are interleaved signed 16-bit little-endian samples, as the common analyzers expect.
 */
interface DjPcmProbe {
    val sampleRate: Int
    val channels: Int

    /** Total length in milliseconds, or a non-positive value when unknown. */
    val durationMs: Long

    /** Presentation timestamp of the last frame returned by [readPcmFrame], or null before the first. */
    val lastDecodedPtsMs: Long?

    fun seekTo(positionMs: Long)

    /** The next decoded frame of PCM16 bytes, or null at end of stream. */
    fun readPcmFrame(): ByteArray?
}

private const val TEMPO_MAX_FRAMES = 8_000
private const val KEY_MAX_FRAMES = 12_000
private const val ENVELOPE_MAX_FRAMES = 6_000
private const val ENVELOPE_BLOCK_MS = 100

/**
 * DJ mode (Phase 2a): reads a [windowMs] window of [probe] starting near [startMs] and estimates its
 * tempo. Detection only. Returns null on failure or when no steady beat is found.
 */
fun estimateTempo(
    probe: DjPcmProbe,
    startMs: Long,
    windowMs: Long,
): TempoEstimate? {
    val durationMs = probe.durationMs.takeIf { it > 0L } ?: return null
    val start = startMs.coerceIn(0L, (durationMs - 2_000L).coerceAtLeast(0L))
    probe.seekTo(start)
    val endAt = (start + windowMs).coerceAtMost(durationMs)
    val blocks = ArrayList<ByteArray>()
    var frames = 0
    while (frames < TEMPO_MAX_FRAMES && (probe.lastDecodedPtsMs ?: start) < endAt) {
        val pcm = probe.readPcmFrame() ?: break
        blocks.add(pcm)
        frames++
    }
    val onset = onsetEnvelopePcm16(blocks, probe.channels, probe.sampleRate) ?: return null
    return detectTempo(onset, hopMs = 10)
}

/**
 * DJ mode (Phase 3): reads a [windowMs] window of [probe] starting near [startMs] and estimates its
 * musical key from the chromagram. Detection only. Returns null on failure or when no clear key is found.
 */
fun estimateKey(
    probe: DjPcmProbe,
    startMs: Long,
    windowMs: Long,
): KeyEstimate? {
    val durationMs = probe.durationMs.takeIf { it > 0L } ?: return null
    val start = startMs.coerceIn(0L, (durationMs - 2_000L).coerceAtLeast(0L))
    probe.seekTo(start)
    val endAt = (start + windowMs).coerceAtMost(durationMs)
    val blocks = ArrayList<ByteArray>()
    var frames = 0
    while (frames < KEY_MAX_FRAMES && (probe.lastDecodedPtsMs ?: start) < endAt) {
        val pcm = probe.readPcmFrame() ?: break
        blocks.add(pcm)
        frames++
    }
    val chroma = chromagramPcm16(blocks, probe.channels, probe.sampleRate) ?: return null
    return detectKey(chroma)
}

/**
 * DJ mode: reads the final [windowMs] of [probe] and classifies how it ends so the blend can be short on
 * an abrupt stop and long over a fade-out. Detection only. Returns null when the track is too short or
 * the envelope cannot be measured.
 */
fun estimateEnding(
    probe: DjPcmProbe,
    windowMs: Long,
    maxBlendMs: Long,
): DjEndingSuggestion? {
    val durationMs = probe.durationMs.takeIf { it > 0L } ?: return null
    if (durationMs < windowMs + 5_000L) return null
    probe.seekTo((durationMs - windowMs).coerceAtLeast(0L))
    val blocks = ArrayList<ByteArray>()
    var frames = 0
    while (frames < ENVELOPE_MAX_FRAMES) {
        val pcm = probe.readPcmFrame() ?: break
        blocks.add(pcm)
        frames++
    }
    val levels = pcm16RmsEnvelope(blocks, probe.channels, probe.sampleRate, ENVELOPE_BLOCK_MS) ?: return null
    return suggestDjBlend(levels, ENVELOPE_BLOCK_MS, maxBlendMs = maxBlendMs)
}

/**
 * DJ mode (Phase Fraseo): estimates how long the intro of [probe] is by reading an RMS envelope of its
 * opening [windowMs]. Returns the intro-end position in ms, or null when the track opens straight into
 * its body. Detection only.
 */
fun estimateIntroEnd(
    probe: DjPcmProbe,
    windowMs: Long,
): Long? {
    val durationMs = probe.durationMs.takeIf { it > 0L } ?: return null
    if (durationMs < 20_000L) return null
    probe.seekTo(0L)
    val blocks = ArrayList<ByteArray>()
    var frames = 0
    while (frames < ENVELOPE_MAX_FRAMES && (probe.lastDecodedPtsMs ?: 0L) < windowMs) {
        val pcm = probe.readPcmFrame() ?: break
        blocks.add(pcm)
        frames++
    }
    val levels = pcm16RmsEnvelope(blocks, probe.channels, probe.sampleRate, ENVELOPE_BLOCK_MS) ?: return null
    return detectIntroEndMs(levels, ENVELOPE_BLOCK_MS)
}
