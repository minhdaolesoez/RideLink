package com.ridelink.intercom.audio.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Butterworth high-pass filter (transposed direct form II biquad stages).
 *
 * [configure] supports 2nd order (12 dB/oct) and 4th order (24 dB/oct). The
 * 4th-order mode cascades two biquads with the standard Butterworth pole Qs
 * (0.5412 and 1.3066) for a steeper helmet wind / exhaust rumble cut.
 * Double-precision state avoids the low-frequency limit cycles that Float
 * state can produce at 16 kHz.
 */
class HighPassFilter {
    private val stage1 = Biquad()
    private val stage2 = Biquad()
    private var fourthOrder = false

    fun configure(cutoffHz: Float, sampleRate: Float, order: Int = 2) {
        val fc = cutoffHz.coerceIn(10f, sampleRate * 0.45f)
        fourthOrder = order >= 4
        if (fourthOrder) {
            stage1.configure(fc, sampleRate, Q_LOW)
            stage2.configure(fc, sampleRate, Q_HIGH)
        } else {
            stage1.configure(fc, sampleRate, BUTTERWORTH_Q)
            stage2.reset()
        }
        reset()
    }

    fun reset() {
        stage1.reset()
        stage2.reset()
    }

    fun processSample(input: Float): Float {
        var y = stage1.processSample(input)
        if (fourthOrder) y = stage2.processSample(y)
        return if (y.isFinite()) y else {
            reset()
            0f
        }
    }

    private class Biquad {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var z1 = 0.0
        private var z2 = 0.0

        fun configure(cutoffHz: Float, sampleRate: Float, q: Double) {
            val fs = sampleRate.toDouble()
            val w0 = 2.0 * PI * cutoffHz.toDouble() / fs
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = ((1.0 + cosW0) / 2.0) / a0
            b1 = (-(1.0 + cosW0)) / a0
            b2 = ((1.0 + cosW0) / 2.0) / a0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha) / a0
            reset()
        }

        fun reset() {
            z1 = 0.0
            z2 = 0.0
        }

        fun processSample(input: Float): Float {
            val x = if (input.isFinite()) input.toDouble() else 0.0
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

    private companion object {
        const val BUTTERWORTH_Q = 0.7071067811865476
        // 4th-order Butterworth pole Qs: 1 / (2 cos(pi/8)) and 1 / (2 cos(3pi/8)).
        const val Q_LOW = 0.541196100146197
        const val Q_HIGH = 1.3065629648763766
    }
}
