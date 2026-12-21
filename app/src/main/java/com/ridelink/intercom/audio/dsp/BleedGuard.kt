package com.ridelink.intercom.audio.dsp

/**
 * Same-bike bleed / cross-talk guard.
 *
 * Both helmets sit less than a metre apart, so whenever the partner's voice
 * arrives over the intercom it also leaks directly into the local microphone.
 * Without protection the partner hears their own voice again, delayed by the
 * network + DSP latency.
 *
 * Policy (per 20 ms frame):
 *  - If the guard is disabled, nobody is talking remotely, or the local rider
 *    is in manual PTT/Latch mode, do nothing.
 *  - Otherwise, if the local raw mic level is below
 *    `gateThresholdDb + priorityMarginDb`, the local channel is considered
 *    bleed: the gate is forced closed and the residual path is ducked by
 *    `bleedDuckDb` (default -8 dB).
 *  - A local rider who speaks above that near-field priority threshold (or
 *    holds PTT) immediately overrides the guard, so either rider can still
 *    interrupt in an emergency.
 *
 * [decide] is pure; [nextGain] applies click-free attack/release smoothing
 * per sample.
 */
class BleedGuard {
    private var duckLinear: Double = dbToLinearDouble(-8f)
    private var attackCoef: Double = 0.0
    private var releaseCoef: Double = 0.0
    private var gain: Double = 1.0
    private var targetDucking: Boolean = false

    /** True when the guard currently wants the local mic ducked. */
    val isDucking: Boolean get() = targetDucking

    /** Current smoothed linear gain in [duckLinear, 1]. */
    val currentGain: Float get() = gain.toFloat()

    /** Current smoothed gain reduction in dB (0 or negative). */
    val reductionDb: Float
        get() = if (gain <= 1e-9) -120f else (20.0 * kotlin.math.log10(gain)).toFloat().coerceIn(-60f, 0f)

    fun configure(config: DspConfig, sampleRate: Float) {
        duckLinear = dbToLinearDouble(config.bleedDuckDb.coerceIn(-12f, -3f))
        // 12 ms attack closes quickly against partner bleed; 140 ms release
        // avoids pumping when the partner's syllables pause.
        attackCoef = timeCoefficient(ATTACK_MS, sampleRate)
        releaseCoef = timeCoefficient(RELEASE_MS, sampleRate)
        reset()
    }

    fun reset() {
        gain = 1.0
        targetDucking = false
    }

    /** Pure policy decision for one frame. */
    fun decide(
        remoteActive: Boolean,
        localLevelDb: Float,
        gateThresholdDb: Float,
        priorityMarginDb: Float,
        manualOverride: Boolean,
        enabled: Boolean,
    ): Boolean {
        if (!enabled || !remoteActive || manualOverride) return false
        val level = if (localLevelDb.isFinite()) localLevelDb else -120f
        val priorityThreshold = gateThresholdDb + priorityMarginDb.coerceIn(0f, 18f)
        return level < priorityThreshold
    }

    fun setTarget(ducking: Boolean) {
        targetDucking = ducking
    }

    /** Advances the smoothed gain by one sample and returns the linear gain. */
    fun nextGain(): Float {
        val target = if (targetDucking) duckLinear else 1.0
        val coef = if (target < gain) attackCoef else releaseCoef
        gain += (target - gain) * coef
        if (kotlin.math.abs(target - gain) < 1e-9) gain = target
        return gain.toFloat()
    }

    private companion object {
        const val ATTACK_MS = 12f
        const val RELEASE_MS = 140f
    }
}
