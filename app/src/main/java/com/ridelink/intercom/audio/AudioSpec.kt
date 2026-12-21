package com.ridelink.intercom.audio

/**
 * Single source of truth for the wire format and the audio engine.
 *
 * 16 kHz mono PCM16 in 20 ms frames keeps bandwidth at 128 kbit/s per talker,
 * which is friendly to congested 2.4 GHz hotspot links while keeping the
 * framing overhead small (30-byte header per 640-byte frame).
 */
object AudioSpec {
    const val SAMPLE_RATE = 16_000
    const val FRAME_MS = 20
    const val FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000
    const val BYTES_PER_SAMPLE = 2
    const val FRAME_BYTES = FRAME_SAMPLES * BYTES_PER_SAMPLE
    const val CHANNEL_COUNT = 1
}
