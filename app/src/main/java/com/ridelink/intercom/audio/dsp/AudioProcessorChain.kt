package com.ridelink.intercom.audio.dsp

import com.ridelink.intercom.audio.AudioSpec
import com.ridelink.intercom.audio.NoiseSuppressorPlugin
import com.ridelink.intercom.audio.PassThroughNoiseSuppressor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Real-time voice DSP chain shared by TX and RX paths.
 *
 * TX (microphone, PCM16 in):
 *   [legacy software NS hook] -> Wind/Exhaust HPF (2nd/4th order) ->
 *   RNNoise wet/dry (48 kHz / 480-sample, frame-adapted) -> VAD hangover +
 *   Noise gate / VAD with Bleed guard -> Compressor (tighter on BT SCO) ->
 *   Presence EQ -> Horn/harshness tamer -> Leveler -> Brickwall limiter
 *
 * RX (post-mix playback, PCM16 in place):
 *   Brickwall limiter only (the mix bus can sum several peers).
 *
 * All stages run with preallocated state, so a frame does not allocate.
 * Public methods are synchronized: the audio thread calls processTx once per
 * 20 ms frame while the UI thread may update the tuning at any moment.
 * When the RNNoise backend is unavailable (JVM tests, unsupported ABI, or a
 * failed native load), the chain transparently skips RNNoise/VAD hangover and
 * falls back to the Kotlin HPF + energy gate + dynamics chain.
 */
class AudioProcessorChain(
    config: DspConfig = DspConfig.DEFAULT,
    private val sampleRate: Float = AudioSpec.SAMPLE_RATE.toFloat(),
    private val softwareNoiseSuppressor: NoiseSuppressorPlugin = PassThroughNoiseSuppressor,
    rnnoiseBackend: RnnoiseBackend? = RnnoiseProcessor.create(),
) {
    private val highPass = HighPassFilter()
    private val gate = NoiseGate()
    private val compressor = Compressor()
    private val presenceEq = PeakingEq()
    private val harshnessTamer = HarshnessTamer()
    private val leveler = Leveler()
    private val bleedGuard = BleedGuard()
    private val vadHangover = VadHangover()
    private val txLimiter = Limiter()
    private val rxLimiter = Limiter()

    private val rnnoiseAdapter: Rnnoise48kAdapter? = rnnoiseBackend?.let {
        Rnnoise48kAdapter(it, sampleRate.toInt().takeIf { rate -> rate in SUPPORTED_RATES } ?: sampleRate.toInt(), config.rnnoiseMix)
    }

    // Preallocated per-frame scratch buffers (no allocation on the audio thread).
    private val txWork = FloatArray(MAX_FRAME_SAMPLES)
    private val txRnnoiseOut = FloatArray(MAX_FRAME_SAMPLES)

    private var config: DspConfig = config.sanitized()
    private var enabledGate: Boolean = true
    private var enabledComp: Boolean = true
    private var enabledRxLimiter: Boolean = true
    private var presenceConfigured = false
    private var tamerConfigured = false
    private var levelerConfigured = false
    private var rnnoisePathConfigured = false
    private var btScoActive = false

    // Per-frame telemetry, written on the audio thread.
    var inputLevelDb: Float = MIN_LEVEL_DB
        private set
    var outputLevelDb: Float = MIN_LEVEL_DB
        private set
    var gateOpen: Boolean = false
        private set
    var gateGainDb: Float = 0f
        private set
    var compressorReductionDb: Float = 0f
        private set
    var txLimiterReductionDb: Float = 0f
        private set
    var rxLimiterReductionDb: Float = 0f
        private set

    /** RNNoise VAD probability of the last processed frame [0..1] (0 when fallback). */
    var vadScore: Float = 0f
        private set

    /** True when the last TX frame actually ran through RNNoise. */
    var rnnoiseActive: Boolean = false
        private set

    /** True when this chain was constructed with a native/plugin RNNoise backend that still works. */
    val rnnoiseAvailable: Boolean
        get() = rnnoiseAdapter?.isAvailable == true

    /** True when a backend was supplied (native library loaded or a fake in tests). */
    val rnnoiseBackendPresent: Boolean
        get() = rnnoiseAdapter?.backendPresent == true

    /** True when the active route is BT SCO and the tighter compressor curve is in effect. */
    val btScoTuningActive: Boolean
        get() = btScoActive && config.btScoTighten && enabledComp

    /** Smoothed bleed-guard gain reduction in dB (0 when not ducking). */
    val bleedDuckReductionDb: Float
        get() = if (config.bleedGuardEnabled) bleedGuard.reductionDb else 0f

    /** True while the bleed guard is holding the local mic closed/ducked. */
    val bleedDucking: Boolean
        get() = bleedGuard.isDucking

    /** Current dynamic horn/harshness tamer reduction in dB (<= 0). */
    val hornTamerReductionDb: Float
        get() = harshnessTamer.reductionDb

    /** Current leveler gain in dB. */
    val levelerGainDb: Float
        get() = leveler.currentGainDb

    /** Current TX limiter ceiling in linear amplitude (useful for tests/UI). */
    val txCeilingAmplitude: Float
        @Synchronized get() = txLimiter.ceilingAmplitude

    init {
        applyConfig(this.config)
    }

    /** Applies and clamps a new tuning snapshot. Resets filter/dynamics/RNNoise state. */
    @Synchronized
    fun updateConfig(newConfig: DspConfig) {
        applyConfig(newConfig.sanitized())
    }

    /**
     * Switches the effective compressor curve when the active audio route
     * becomes Bluetooth SCO (or leaves it). Resets dynamics/RNNoise state.
     */
    @Synchronized
    fun setBtScoActive(active: Boolean) {
        if (btScoActive == active) return
        btScoActive = active
        applyConfig(config)
    }

    @Synchronized
    fun reset() {
        highPass.reset()
        gate.reset()
        compressor.reset()
        presenceEq.reset()
        harshnessTamer.reset()
        leveler.reset()
        bleedGuard.reset()
        vadHangover.reset()
        txLimiter.reset()
        rxLimiter.reset()
        rnnoiseAdapter?.reset()
        softwareNoiseSuppressor.reset()
        inputLevelDb = MIN_LEVEL_DB
        outputLevelDb = MIN_LEVEL_DB
        gateOpen = false
        gateGainDb = 0f
        compressorReductionDb = 0f
        txLimiterReductionDb = 0f
        rxLimiterReductionDb = 0f
        vadScore = 0f
        rnnoiseActive = false
    }

    /**
     * Runs the TX chain on [frame] (PCM16, normally 20 ms).
     *
     * @param mode AUTO lets the gate/VAD decide, FORCE_OPEN holds the channel
     * open for active PTT/latch talk, FORCE_CLOSED releases it while muted.
     * @param remoteActive true while a remote peer's audio is being played;
     * combined with the local level it drives the same-bike bleed guard.
     */
    @Synchronized
    fun processTx(
        frame: ShortArray,
        offset: Int = 0,
        count: Int = AudioSpec.FRAME_SAMPLES,
        mode: NoiseGate.Mode = NoiseGate.Mode.AUTO,
        remoteActive: Boolean = false,
    ) {
        if (count <= 0 || offset < 0 || offset + count > frame.size || count > txWork.size) return
        softwareNoiseSuppressor.process(frame, offset, count)

        // Raw mic RMS (pre-HPF) feeds the meter and the bleed-guard near-field decision.
        var sumIn = 0.0
        for (i in 0 until count) {
            val input = frame[offset + i] / 32768f
            if (input.isFinite()) sumIn += input * input
            txWork[i] = if (input.isFinite()) input.coerceIn(-1f, 1f) else 0f
        }
        val rawInputDb = rmsToDb(sumIn, count)

        // 1) Wind / exhaust high-pass (2nd or 4th order Butterworth).
        for (i in 0 until count) {
            val y = highPass.processSample(txWork[i])
            txWork[i] = if (y.isFinite()) y else 0f
        }

        // 2) RNNoise wet/dry with 48 kHz / 480-sample adaptation.
        val adapter = rnnoiseAdapter
        val useRnnoise = rnnoisePathConfigured && adapter != null && adapter.isAvailable && config.rnnoiseMix > 0f
        var activeSamples: FloatArray = txWork
        var vad = 0f
        if (useRnnoise && adapter != null) {
            val resultVad = adapter.process(txWork, txRnnoiseOut, 0, count)
            if (resultVad >= 0f) {
                activeSamples = txRnnoiseOut
                vad = resultVad
                rnnoiseActive = true
            } else {
                rnnoiseActive = false
            }
        } else {
            rnnoiseActive = false
        }

        val safeMode = mode
        val baseMode = if (!enabledGate && safeMode == NoiseGate.Mode.AUTO) {
            NoiseGate.Mode.FORCE_OPEN
        } else {
            safeMode
        }

        // 2b) Strict VAD hangover (only when RNNoise actually ran this frame).
        val frameMs = count * 1000f / sampleRate
        val vadHoldOpen = if (rnnoiseActive) {
            vadHangover.update(vad, frameMs)
        } else {
            vadHangover.reset()
            false
        }

        // 3) Same-bike bleed guard: near-field priority while the partner talks.
        val manualOverride = safeMode != NoiseGate.Mode.AUTO
        val bleedTarget = bleedGuard.decide(
            remoteActive = remoteActive,
            localLevelDb = rawInputDb,
            gateThresholdDb = config.gateThresholdDb,
            priorityMarginDb = config.bleedPriorityMarginDb,
            manualOverride = manualOverride,
            enabled = config.bleedGuardEnabled,
        )
        bleedGuard.setTarget(bleedTarget)

        val effectiveMode = when {
            bleedTarget && enabledGate && baseMode == NoiseGate.Mode.AUTO -> NoiseGate.Mode.FORCE_CLOSED
            vadHoldOpen && baseMode == NoiseGate.Mode.AUTO -> NoiseGate.Mode.FORCE_OPEN
            else -> baseMode
        }

        var sumOut = 0.0
        txLimiter.beginFrame()

        for (i in 0 until count) {
            var sample = activeSamples[i]
            if (!sample.isFinite()) sample = 0f

            // 4) Noise gate / VAD (energy + RNNoise hangover + bleed guard).
            sample = gate.processSample(sample, effectiveMode)
            val gateOpenNow = gate.isOpen

            // 5) Compressor (slightly tighter when BT SCO is the active route).
            if (enabledComp) {
                sample = compressor.processSample(sample)
            }

            // 6) Presence lift (~2.2–2.4 kHz).
            if (presenceConfigured) {
                sample = presenceEq.processSample(sample)
            }

            // 7) Dynamic horn / harshness tamer (2.5–4.5 kHz band).
            if (tamerConfigured) {
                sample = harshnessTamer.processSample(sample)
            }

            // 8) Slow leveler matching driver / pillion perceived loudness.
            if (levelerConfigured) {
                sample = leveler.processSample(sample, gateOpenNow)
            }

            // Bleed ducking gain (smoothed).
            sample *= bleedGuard.nextGain()

            // 9) Brickwall limiter at ceilingDb (-1.0 dBFS in riding presets).
            sample = txLimiter.processSample(sample)

            val clamped = if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
            sumOut += clamped * clamped
            frame[offset + i] = (clamped * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
        }

        inputLevelDb = rawInputDb
        outputLevelDb = rmsToDb(sumOut, count)
        gateOpen = gate.isOpen
        gateGainDb = if (gate.currentGain <= 1e-6f) -120f else {
            (20.0 * ln(gate.currentGain.toDouble()) / DspLn10).toFloat()
        }
        compressorReductionDb = if (enabledComp) compressor.gainReductionDb.coerceIn(-60f, 0f) else 0f
        txLimiterReductionDb = txLimiter.currentFrameReductionDb
        vadScore = if (rnnoiseActive) vad.coerceIn(0f, 1f) else 0f
    }

    /**
     * Runs the RX limiter in place on a mixed playback frame (PCM16).
     * A no-op when the RX limiter is disabled.
     */
    @Synchronized
    fun processRx(
        frame: ShortArray,
        offset: Int = 0,
        count: Int = AudioSpec.FRAME_SAMPLES,
    ) {
        if (count <= 0) return
        rxLimiter.beginFrame()
        if (enabledRxLimiter) {
            for (i in offset until offset + count) {
                val input = frame[i] / 32768f
                val limited = rxLimiter.processSample(input)
                val clamped = if (limited.isFinite()) limited.coerceIn(-1f, 1f) else 0f
                frame[i] = (clamped * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            }
            rxLimiterReductionDb = rxLimiter.currentFrameReductionDb
        } else {
            rxLimiterReductionDb = 0f
        }
    }

    /**
     * Limits an integer mix bus and converts it to PCM16 in [out].
     *
     * [mix] uses 32768 units per full-scale sample, so summing several peers
     * can legitimately exceed +/-32768; the limiter sees that overshoot before
     * the final clamp instead of hard clipping it first.
     */
    @Synchronized
    fun processRxMix(
        mix: IntArray,
        out: ShortArray,
        offset: Int = 0,
        count: Int = AudioSpec.FRAME_SAMPLES,
    ) {
        if (count <= 0) return
        rxLimiter.beginFrame()
        if (enabledRxLimiter) {
            for (i in 0 until count) {
                val sample = rxLimiter.processSample(mix[i] / 32768f)
                val clamped = if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
                out[offset + i] = (clamped * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            }
            rxLimiterReductionDb = rxLimiter.currentFrameReductionDb
        } else {
            for (i in 0 until count) {
                out[offset + i] = mix[i].coerceIn(-32768, 32767).toShort()
            }
            rxLimiterReductionDb = 0f
        }
    }

    /** Frees native RNNoise state. Call when the owning engine stops. */
    @Synchronized
    fun release() {
        rnnoiseAdapter?.release()
    }

    private fun applyConfig(sanitized: DspConfig) {
        config = sanitized
        enabledGate = sanitized.gateEnabled
        enabledComp = sanitized.compEnabled
        enabledRxLimiter = sanitized.rxLimiterEnabled

        rnnoiseAdapter?.mix = sanitized.rnnoiseMix
        rnnoiseAdapter?.reset()
        rnnoisePathConfigured = sanitized.rnnoiseEnabled && rnnoiseAdapter?.isAvailable == true && sanitized.rnnoiseMix > 0f
        vadHangover.configure(sanitized.vadHangoverMs, sanitized.rnnoiseVadThreshold)

        highPass.configure(sanitized.hpfCutoffHz, sampleRate, sanitized.hpfOrder)

        // With RNNoise active the strict VAD hangover is the single hold timer;
        // the gate's own hold is only the fallback when RNNoise is unavailable.
        val gateConfig = if (rnnoisePathConfigured) sanitized.copy(gateHoldMs = 0f) else sanitized
        gate.configure(gateConfig, sampleRate)

        compressor.configure(effectiveCompressorConfig(sanitized, btScoActive), sampleRate)

        presenceConfigured = sanitized.presenceEnabled && sanitized.presenceGainDb > 0.01f
        presenceEq.configure(
            frequencyHz = sanitized.presenceFrequencyHz,
            gainDb = if (presenceConfigured) sanitized.presenceGainDb else 0f,
            q = PRESENCE_Q,
            sampleRate = sampleRate,
        )

        tamerConfigured = sanitized.hornTamerEnabled && sanitized.hornTamerMaxReductionDb > 0.01f
        harshnessTamer.configure(sanitized, sampleRate)

        levelerConfigured = sanitized.levelerEnabled
        leveler.configure(sanitized, sampleRate)

        bleedGuard.configure(sanitized, sampleRate)

        txLimiter.configure(sanitized.ceilingDb, sanitized.limiterKneeDb)
        rxLimiter.configure(sanitized.ceilingDb, sanitized.limiterKneeDb)

        inputLevelDb = MIN_LEVEL_DB
        outputLevelDb = MIN_LEVEL_DB
        gateOpen = false
        gateGainDb = 0f
        compressorReductionDb = 0f
        txLimiterReductionDb = 0f
        rxLimiterReductionDb = 0f
        vadScore = 0f
        rnnoiseActive = false
    }

    /**
     * "Slightly tighter dynamics when active route is bt_sco":
     * threshold down 2.5 dB, ratio x1.25, +1 dB make-up. Other stages keep
     * their configured values and the brickwall limiter protects the ceiling.
     */
    private fun effectiveCompressorConfig(c: DspConfig, btSco: Boolean): DspConfig {
        if (!btSco || !c.btScoTighten) return c
        return c.copy(
            compThresholdDb = (c.compThresholdDb - BT_SCO_THRESHOLD_DELTA_DB).coerceIn(-60f, 0f),
            compRatio = (c.compRatio * BT_SCO_RATIO_SCALE).coerceIn(1f, 20f),
            compMakeupDb = (c.compMakeupDb + BT_SCO_MAKEUP_DELTA_DB).coerceIn(0f, 24f),
        )
    }

    private fun rmsToDb(sumSquares: Double, count: Int): Float {
        val rms = sqrt(sumSquares / count)
        if (rms <= 1e-6) return MIN_LEVEL_DB
        return (20.0 * ln(rms) / DspLn10).toFloat().coerceIn(MIN_LEVEL_DB, 0f)
    }

    companion object {
        const val MIN_LEVEL_DB = -120f
        private const val MAX_FRAME_SAMPLES = 2048
        private const val PRESENCE_Q = 0.9f
        private const val BT_SCO_THRESHOLD_DELTA_DB = 2.5f
        private const val BT_SCO_RATIO_SCALE = 1.25f
        private const val BT_SCO_MAKEUP_DELTA_DB = 1.0f
        private val SUPPORTED_RATES = setOf(16_000, 24_000, 48_000)
    }
}
