package com.ridelink.intercom.audio.dsp

import kotlin.math.abs
import kotlin.math.pow

/**
 * Slow automatic leveler for matching the driver (facing wind) and pillion
 * (partially shielded) at a similar perceived loudness.
 *
 * A peak envelope follows the speech level; while speech is active the gain
 * moves slowly toward `targetDb - envelopeDb`, bounded by max boost/cut. When
 * the channel is closed the gain relaxes back to 0 dB so idle noise is never
 * lifted. A slow 140 ms gain smoother avoids pumping.
 */
class Leveler {
    private var enabled = false
    private var targetLinear = 0.1
    private var targetDb = -20.0
    private var maxBoostDb = 8.0
    private var maxCutDb = 6.0
    private var envAttackCoef = 0.0
    private var envReleaseCoef = 0.0
    private var gainAttackCoef = 0.0
    private var gainReleaseCoef = 0.0
    private var envelope = 0.1
    private var gainDb = 0.0

    /** Current smoothed leveler gain in dB (negative = cut, positive = boost). */
    val currentGainDb: Float get() = if (enabled) gainDb.toFloat() else 0f

    fun configure(config: DspConfig, sampleRate: Float) {
        enabled = config.levelerEnabled
        targetDb = config.levelerTargetDb.coerceIn(-36f, -8f).toDouble()
        targetLinear = 10.0.pow(targetDb / 20.0)
        maxBoostDb = config.levelerMaxBoostDb.coerceIn(0f, 18f).toDouble()
        maxCutDb = config.levelerMaxCutDb.coerceIn(0f, 18f).toDouble()
        envAttackCoef = timeCoefficient(ENV_ATTACK_MS, sampleRate)
        envReleaseCoef = timeCoefficient(ENV_RELEASE_MS, sampleRate)
        gainAttackCoef = timeCoefficient(GAIN_ATTACK_MS, sampleRate)
        gainReleaseCoef = timeCoefficient(GAIN_RELEASE_MS, sampleRate)
        reset()
    }

    fun reset() {
        envelope = targetLinear
        gainDb = 0.0
    }

    /**
     * @param active true while the gate is passing speech (AUTO open or forced
     * open); while false the gain relaxes toward 0 dB.
     */
    fun processSample(input: Float, active: Boolean): Float {
        val x = if (input.isFinite()) input else 0f
        if (!enabled) return x

        val ax = abs(x.toDouble())
        envelope = if (ax > envelope) {
            envAttackCoef * ax + (1.0 - envAttackCoef) * envelope
        } else {
            envReleaseCoef * ax + (1.0 - envReleaseCoef) * envelope
        }

        if (active) {
            val envDb = if (envelope <= 1e-9) -120.0 else 20.0 * kotlin.math.ln(envelope) / DspLn10
            val desired = (targetDb - envDb).coerceIn(-maxCutDb, maxBoostDb)
            val coef = if (desired > gainDb) gainAttackCoef else gainReleaseCoef
            gainDb += (desired - gainDb) * coef
        } else {
            gainDb += (0.0 - gainDb) * gainReleaseCoef
        }
        if (!gainDb.isFinite()) {
            reset()
            return 0f
        }
        if (abs(gainDb) < 1e-7) gainDb = 0.0
        val y = x.toDouble() * 10.0.pow(gainDb / 20.0)
        if (!y.isFinite()) return 0f
        return y.toFloat()
    }

    private companion object {
        const val ENV_ATTACK_MS = 8f
        const val ENV_RELEASE_MS = 280f
        const val GAIN_ATTACK_MS = 140f
        const val GAIN_RELEASE_MS = 220f
    }
}
