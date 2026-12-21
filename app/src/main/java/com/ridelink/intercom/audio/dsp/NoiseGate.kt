package com.ridelink.intercom.audio.dsp

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Sample-accurate noise gate / voice activity detector.
 *
 * The gate works per sample instead of per frame so speech onsets are not
 * delayed until the next 20 ms boundary. A fast detector envelope (1 ms
 * attack) opens the gate, a hold counter bridges short pauses between words,
 * hysteresis stops chatter around the threshold, and a one-pole gain smoother
 * ramps between the closed floor and unity.
 *
 * Forced modes implement manual PTT: FORCE_OPEN bypasses the VAD, FORCE_CLOSED
 * releases the gate smoothly and keeps it shut even if ambient noise is loud.
 */
class NoiseGate {
    enum class Mode { AUTO, FORCE_OPEN, FORCE_CLOSED }

    // Detector envelope time constants.
    private var detectorAttackCoef = 0.0
    private var detectorReleaseCoef = 0.0

    // Gain ramp time constants.
    private var gainAttackCoef = 0.0
    private var gainReleaseCoef = 0.0

    private var openThreshold = 0.0
    private var closeThreshold = 0.0
    private var floorGain = 0.0001
    private var holdSamples = 0
    private var sampleRate = 16_000f

    private var envelope = 0.0
    private var gain = 0.0001
    private var holdRemaining = 0
    private var open = false
    private var gateActive = true

    /** True while the gate is passing audio (includes hold and forced-open). */
    val isOpen: Boolean get() = open

    /** Current linear gate gain in [floorGain, 1]. */
    val currentGain: Float get() = gain.toFloat()

    /** Current gain reduction in dB (never positive). */
    val currentGainReductionDb: Float
        get() = if (gain <= 1e-12) -120f else (20.0 * ln(gain) / LN_10).toFloat().coerceIn(-120f, 0f)

    /** Detector envelope in dBFS, useful for meters and tests. */
    val envelopeDb: Float
        get() = if (envelope <= 1e-9) -120f else (20.0 * ln(envelope) / LN_10).toFloat()

    fun configure(config: DspConfig, rate: Float) {
        sampleRate = rate
        gateActive = config.gateEnabled
        detectorAttackCoef = timeCoef(DETECTOR_ATTACK_MS, rate)
        detectorReleaseCoef = timeCoef(DETECTOR_RELEASE_MS, rate)
        gainAttackCoef = timeCoef(config.gateAttackMs, rate)
        gainReleaseCoef = timeCoef(config.gateReleaseMs, rate)

        val thresholdDb = config.gateThresholdDb.toDouble()
        openThreshold = 10.0.pow(thresholdDb / 20.0)
        closeThreshold = 10.0.pow((thresholdDb - config.gateHysteresisDb) / 20.0)
        floorGain = 10.0.pow(config.gateFloorDb / 20.0)
        holdSamples = ((config.gateHoldMs / 1000f) * rate).toInt().coerceAtLeast(0)
        reset()
    }

    /** Clears runtime state, e.g. when starting a new session. */
    fun reset() {
        envelope = 0.0
        gain = floorGain
        holdRemaining = 0
        open = false
    }

    fun processSample(input: Float, mode: Mode): Float {
        // Defensive: a non-finite sample must never poison the detector envelope.
        val safeInput = if (input.isFinite()) input else 0f
        val absX = abs(safeInput.toDouble())

        // Fast detector envelope: catches word onsets within ~1 ms.
        envelope = if (absX > envelope) {
            detectorAttackCoef * absX + (1.0 - detectorAttackCoef) * envelope
        } else {
            detectorReleaseCoef * absX + (1.0 - detectorReleaseCoef) * envelope
        }

        val targetGain: Double
        when (mode) {
            Mode.FORCE_OPEN -> {
                open = true
                holdRemaining = holdSamples
                targetGain = 1.0
            }

            Mode.FORCE_CLOSED -> {
                open = false
                holdRemaining = 0
                targetGain = floorGain
            }

            Mode.AUTO -> {
                if (!gateActive) {
                    open = true
                    holdRemaining = holdSamples
                    targetGain = 1.0
                } else {
                    if (open) {
                        if (envelope >= closeThreshold) {
                            holdRemaining = holdSamples
                        } else if (holdRemaining > 0) {
                            holdRemaining--
                        } else {
                            open = false
                        }
                    } else if (envelope >= openThreshold) {
                        open = true
                        holdRemaining = holdSamples
                    }
                    targetGain = if (open) 1.0 else floorGain
                }
            }
        }

        val coef = if (targetGain > gain) gainAttackCoef else gainReleaseCoef
        gain += (targetGain - gain) * coef
        // Snap once we are within a hair of the target to avoid denormal tails.
        if (abs(targetGain - gain) < 1e-9) gain = targetGain

        val y = safeInput.toDouble() * gain
        if (!y.isFinite()) return 0f
        return y.toFloat()
    }

    private fun timeCoef(timeMs: Float, rate: Float): Double {
        val samples = (timeMs / 1000f * rate).coerceAtLeast(0.01f).toDouble()
        return 1.0 - exp(-1.0 / samples)
    }

    private companion object {
        const val DETECTOR_ATTACK_MS = 1.0f
        const val DETECTOR_RELEASE_MS = 15.0f
        const val LN_10 = 2.302585092994046
    }
}
