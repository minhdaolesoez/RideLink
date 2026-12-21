package com.ridelink.intercom.audio.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * RBJ cookbook peaking EQ biquad (transposed direct form II).
 * Used as the presence lift around 2.2–2.4 kHz for speech intelligibility.
 */
class PeakingEq {
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var z1 = 0.0
    private var z2 = 0.0
    private var enabled = false

    fun configure(frequencyHz: Float, gainDb: Float, q: Float, sampleRate: Float) {
        val fc = frequencyHz.coerceIn(40f, sampleRate * 0.45f).toDouble()
        val gain = gainDb.coerceIn(-18f, 18f).toDouble()
        val safeQ = q.coerceIn(0.1f, 10f).toDouble()
        enabled = kotlin.math.abs(gain) > 0.01
        if (!enabled) {
            b0 = 1.0; b1 = 0.0; b2 = 0.0; a1 = 0.0; a2 = 0.0
            reset()
            return
        }
        val a = 10.0.pow(gain / 40.0)
        val w0 = 2.0 * PI * fc / sampleRate.toDouble()
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * safeQ)
        val a0 = 1.0 + alpha / a
        b0 = (1.0 + alpha * a) / a0
        b1 = (-2.0 * cosW0) / a0
        b2 = (1.0 - alpha * a) / a0
        a1 = (-2.0 * cosW0) / a0
        a2 = (1.0 - alpha / a) / a0
        reset()
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    fun processSample(input: Float): Float {
        val x = if (input.isFinite()) input.toDouble() else 0.0
        if (!enabled) return x.toFloat()
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        if (!y.isFinite()) {
            reset()
            return 0f
        }
        return y.toFloat()
    }
}
