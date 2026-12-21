package com.ridelink.intercom.audio

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper

/**
 * Subtle, non-jarring feedback cues played on the voice-call stream so they
 * follow the active headset route. Low volume; never blocks callers.
 */
class AudioCuePlayer {
    enum class Cue { PEER_CONNECTED, PEER_DISCONNECTED, PTT_DOWN, PTT_UP }

    private val handler = Handler(Looper.getMainLooper())
    private var toneGenerator: ToneGenerator? = null
    private var failed = false

    @Volatile
    var enabled: Boolean = true

    fun play(cue: Cue) {
        if (!enabled || failed) return
        val generator = obtainGenerator() ?: return
        try {
            when (cue) {
                Cue.PEER_CONNECTED -> {
                    generator.startTone(ToneGenerator.TONE_PROP_BEEP, 60)
                    handler.postDelayed({
                        runCatching { toneGenerator?.startTone(ToneGenerator.TONE_PROP_PROMPT, 80) }
                    }, 90L)
                }

                Cue.PEER_DISCONNECTED -> generator.startTone(ToneGenerator.TONE_PROP_NACK, 140)
                Cue.PTT_DOWN -> generator.startTone(ToneGenerator.TONE_PROP_BEEP, 35)
                Cue.PTT_UP -> generator.startTone(ToneGenerator.TONE_PROP_BEEP2, 35)
            }
        } catch (_: RuntimeException) {
            failed = true
            release()
        }
    }

    fun release() {
        handler.removeCallbacksAndMessages(null)
        runCatching { toneGenerator?.release() }
        toneGenerator = null
    }

    private fun obtainGenerator(): ToneGenerator? {
        toneGenerator?.let { return it }
        return try {
            // 25/100 volume on the call stream keeps cues quiet under a helmet.
            ToneGenerator(AudioManager.STREAM_VOICE_CALL, 25).also { toneGenerator = it }
        } catch (_: RuntimeException) {
            failed = true
            null
        }
    }
}
