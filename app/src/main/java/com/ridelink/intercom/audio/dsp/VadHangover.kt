package com.ridelink.intercom.audio.dsp

/**
 * Frame-rate VAD hangover timer for RNNoise speech probability.
 *
 * Once the VAD probability reaches [threshold], the hangover is armed for
 * [hangoverMs] (clamped to 180–400 ms by the config sanitizer when used from
 * Saigon presets). While armed, [isOpen] stays true so the gate keeps passing
 * the final consonants of Vietnamese words and does not chatter between
 * syllables. When the probability falls below threshold, the timer counts
 * down by the frame duration and closes cleanly.
 *
 * The trigger frame itself is always active, even when hangover is zero.
 */
class VadHangover {
    var hangoverMs: Float = 0f
        private set
    var threshold: Float = 0.5f
        private set

    private var remainingMs: Float = 0f

    val isOpen: Boolean get() = remainingMs > 0f
    val remaining: Float get() = remainingMs

    fun configure(hangoverMs: Float, threshold: Float) {
        this.hangoverMs = hangoverMs.coerceIn(0f, 400f)
        this.threshold = threshold.coerceIn(0.05f, 0.95f)
        reset()
    }

    fun reset() {
        remainingMs = 0f
    }

    /**
     * Feeds one VAD probability and frame duration.
     * @return true while speech (or its hangover tail) should keep the gate open.
     */
    fun update(vad: Float, frameMs: Float): Boolean {
        val safeVad = if (vad.isFinite()) vad.coerceIn(0f, 1f) else 0f
        val safeFrame = if (frameMs.isFinite()) frameMs.coerceAtLeast(0f) else 0f
        if (safeVad >= threshold) {
            remainingMs = maxOf(hangoverMs, safeFrame)
            return true
        }
        remainingMs = (remainingMs - safeFrame).coerceAtLeast(0f)
        return remainingMs > 0f
    }
}
