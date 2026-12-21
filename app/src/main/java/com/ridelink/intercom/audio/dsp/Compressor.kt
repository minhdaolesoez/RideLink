package com.ridelink.intercom.audio.dsp

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Feed-forward dynamic range compressor with make-up gain.
 *
 * Signal flow per sample:
 *   1. Peak detector with instant attack and smooth release.
 *   2. Static curve: gain reduction dB = -(level above threshold) * (1 - 1/ratio).
 *   3. Attack/release smoothing of the gain-reduction value.
 *   4. Make-up gain and linear conversion.
 *
 * A 1:1 ratio or disabled stage yields unity gain; gain reduction is always
 * reported as a negative dB number (0 when not compressing).
 */
class Compressor {
    private var sampleRate = 16_000f
    private var enabled = true
    private var thresholdDb = -22.0
    private var thresholdLinear = 0.07943282
    private var ratio = 3.5
    private var slope = 1.0 - 1.0 / 3.5
    private var makeupLinear = 1.7782794
    private var attackCoef = 0.1
    private var releaseCoef = 0.01
    private var detectorReleaseCoef = 0.01

    private var peakEnvelope = 0.0
    private var smoothedGainReductionDb = 0.0

    /** Smoothed gain reduction in dB; 0 or negative. */
    val gainReductionDb: Float get() = smoothedGainReductionDb.toFloat()

    /** Instantaneous output gain (including make-up) in dB. */
    val currentGainDb: Float
        get() = (smoothedGainReductionDb + if (enabled) 20.0 * ln(makeupLinear) / LN_10 else 0.0).toFloat()

    fun configure(config: DspConfig, rate: Float) {
        sampleRate = rate
        enabled = config.compEnabled
        thresholdDb = config.compThresholdDb.toDouble()
        thresholdLinear = 10.0.pow(thresholdDb / 20.0)
        ratio = config.compRatio.toDouble().coerceIn(1.0, 20.0)
        slope = 1.0 - 1.0 / ratio
        makeupLinear = 10.0.pow(config.compMakeupDb / 20.0)
        attackCoef = timeCoef(config.compAttackMs, rate)
        releaseCoef = timeCoef(config.compReleaseMs, rate)
        detectorReleaseCoef = timeCoef(config.compReleaseMs, rate)
        reset()
    }

    fun reset() {
        peakEnvelope = 0.0
        smoothedGainReductionDb = 0.0
    }

    fun processSample(input: Float): Float {
        if (!enabled) {
            peakEnvelope = 0.0
            smoothedGainReductionDb = 0.0
            return input
        }
        if (!input.isFinite()) return 0f

        val absX = abs(input.toDouble())
        peakEnvelope = if (absX > peakEnvelope) {
            absX
        } else {
            detectorReleaseCoef * absX + (1.0 - detectorReleaseCoef) * peakEnvelope
        }

        // Static curve in dB domain via natural log (only when above threshold).
        val targetGrDb = if (peakEnvelope > thresholdLinear && slope > 0.0) {
            -slope * 20.0 * ln(peakEnvelope / thresholdLinear) / LN_10
        } else {
            0.0
        }

        val coef = if (targetGrDb < smoothedGainReductionDb) attackCoef else releaseCoef
        smoothedGainReductionDb += (targetGrDb - smoothedGainReductionDb) * coef
        if (abs(targetGrDb - smoothedGainReductionDb) < 1e-7) smoothedGainReductionDb = targetGrDb

        val gainDb = smoothedGainReductionDb + 20.0 * ln(makeupLinear) / LN_10
        val y = input.toDouble() * exp(gainDb * LN_10 / 20.0)
        if (!y.isFinite()) return 0f
        return y.toFloat()
    }

    private fun timeCoef(timeMs: Float, rate: Float): Double {
        val samples = (timeMs / 1000f * rate).coerceAtLeast(0.01f).toDouble()
        return 1.0 - exp(-1.0 / samples)
    }

    private companion object {
        const val LN_10 = 2.302585092994046
    }
}
