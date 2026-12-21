package com.ridelink.intercom.audio.dsp

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.tanh

/**
 * Brickwall limiter with a soft knee.
 *
 * Samples below the knee pass through untouched (unity slope). Above the knee,
 * a tanh curve asymptotically approaches [ceilingAmplitude] and is C1
 * continuous at the knee, so there is no hard clipping corner. A final clamp
 * guarantees that floating-point rounding can never push a sample over the
 * ceiling (default -1.0 dBFS).
 */
class Limiter {
    private var ceilingLinear = 0.8912509
    private var kneeStart = 0.6309573
    private var span = 0.2602936

    private var frameReductionDb = 0f

    /** Worst gain reduction observed in the current frame (0 or negative dB). */
    val currentFrameReductionDb: Float get() = frameReductionDb

    val ceilingAmplitude: Float get() = ceilingLinear.toFloat()

    fun configure(ceilingDb: Float, kneeDb: Float) {
        ceilingLinear = 10.0.pow(ceilingDb.coerceIn(-24f, -0.01f) / 20.0)
        kneeStart = ceilingLinear * 10.0.pow(-kneeDb.coerceIn(0.1f, 18f) / 20.0)
        span = (ceilingLinear - kneeStart).coerceAtLeast(1e-6)
        frameReductionDb = 0f
    }

    fun reset() {
        frameReductionDb = 0f
    }

    fun beginFrame() {
        frameReductionDb = 0f
    }

    fun processSample(input: Float): Float {
        if (!input.isFinite()) return 0f
        val ax = abs(input.toDouble())
        if (ax <= kneeStart) return input

        val over = (ax - kneeStart) / span
        val mapped = kneeStart + span * tanh(over)
        val limited = min(mapped, ceilingLinear).coerceAtLeast(0.0)
        val output = (if (input < 0f) -limited else limited).toFloat()

        // Track the strongest reduction of the frame for the UI meter.
        if (ax > 1e-9) {
            val reductionDb = (20.0 * ln((limited / ax).coerceIn(1e-9, 1.0)) / LN_10).toFloat()
            if (reductionDb < frameReductionDb) frameReductionDb = reductionDb
        }
        return if (output.isFinite()) output else 0f
    }

    private companion object {
        const val LN_10 = 2.302585092994046
    }
}
