package com.ridelink.intercom.audio.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/**
 * Dynamic de-harsh / horn tamer for the 2.5–4.5 kHz band.
 *
 * A constant-peak band-pass biquad (default centre 3.4 kHz, Q = 0.9) isolates
 * the harsh band. Its envelope drives a soft-knee gain reduction (up to
 * [DspConfig.hornTamerMaxReductionDb]) that is applied only to that band:
 *
 *   output = input - band * (1 - gain)
 *
 * A sharp car horn or BT SCO sibilance burst in the band is turned down while
 * low fundamentals and the rest of the voice stay untouched.
 */
class HarshnessTamer {
    // Band-pass biquad.
    private var b0 = 0.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var z1 = 0.0
    private var z2 = 0.0

    private var enabled = false
    private var thresholdDb = -32.0
    private var maxReductionDb = 0.0
    private var envAttackCoef = 0.0
    private var envReleaseCoef = 0.0
    private var envelope = 0.0

    /** Current band gain reduction in dB (0 or negative). */
    var reductionDb: Float = 0f
        private set

    fun configure(config: DspConfig, sampleRate: Float) {
        enabled = config.hornTamerEnabled && config.hornTamerMaxReductionDb > 0.01f
        thresholdDb = config.hornTamerThresholdDb.coerceIn(-60f, -6f).toDouble()
        maxReductionDb = config.hornTamerMaxReductionDb.coerceIn(0f, 18f).toDouble()
        envAttackCoef = timeCoefficient(ATTACK_MS, sampleRate)
        envReleaseCoef = timeCoefficient(RELEASE_MS, sampleRate)

        val fc = config.hornTamerFrequencyHz.coerceIn(2500f, 4500f).toDouble()
        val w0 = 2.0 * PI * fc / sampleRate.toDouble()
        val cosW0 = cos(w0)
        val alpha = sin(w0) / (2.0 * Q)
        val a0 = 1.0 + alpha
        // Constant 0 dB peak-gain band-pass.
        b0 = alpha / a0
        b1 = 0.0
        b2 = -alpha / a0
        a1 = (-2.0 * cosW0) / a0
        a2 = (1.0 - alpha) / a0
        reset()
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
        envelope = 0.0
        reductionDb = 0f
    }

    fun processSample(input: Float): Float {
        val x = if (input.isFinite()) input.toDouble() else 0.0
        if (!enabled) {
            reductionDb = 0f
            return x.toFloat()
        }

        // Band-pass filter (TDF-II).
        val band = b0 * x + z1
        z1 = b1 * x - a1 * band + z2
        z2 = b2 * x - a2 * band
        if (!band.isFinite()) {
            reset()
            return 0f
        }

        val absBand = abs(band)
        envelope = if (absBand > envelope) {
            envAttackCoef * absBand + (1.0 - envAttackCoef) * envelope
        } else {
            envReleaseCoef * absBand + (1.0 - envReleaseCoef) * envelope
        }

        val envDb = if (envelope <= 1e-9) -120.0 else 20.0 * ln(envelope) / DspLn10
        val over = envDb - thresholdDb
        val targetReductionDb = if (over > 0.0 && maxReductionDb > 0.0) {
            // Soft knee: reduction rises smoothly from 0 toward maxReductionDb.
            -maxReductionDb * (over / (over + KNEE_DB))
        } else {
            0.0
        }
        reductionDb = if (targetReductionDb.isFinite()) targetReductionDb.toFloat().coerceIn(-18f, 0f) else 0f
        val gain = 10.0.pow(targetReductionDb / 20.0)
        val y = x - band * (1.0 - gain)
        if (!y.isFinite()) {
            reset()
            return 0f
        }
        return y.toFloat()
    }

    private companion object {
        const val Q = 0.9
        const val ATTACK_MS = 1.0f
        const val RELEASE_MS = 80f
        const val KNEE_DB = 6.0
    }
}
