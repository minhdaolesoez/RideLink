package com.ridelink.intercom.audio.dsp

import com.ridelink.intercom.audio.AudioSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * JVM unit tests for the real-time DSP math: HPF attenuation, gate/VAD
 * behaviour, compressor curve, brickwall limiter ceiling, and numerical
 * robustness. No Android framework classes are touched here.
 */
class DspChainTest {

    // ------------------------------------------------------------- helpers

    private class Tone(private val freqHz: Double, private val peakAmplitude: Double) {
        private var n: Long = 0

        fun nextFrame(): ShortArray = ShortArray(AudioSpec.FRAME_SAMPLES) {
            val sample = peakAmplitude * sin(2.0 * PI * freqHz * n++ / AudioSpec.SAMPLE_RATE)
            (sample * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun amp(dbFs: Double): Double = 10.0.pow(dbFs / 20.0)

    private fun rmsDb(frame: ShortArray): Double {
        var sum = 0.0
        for (sample in frame) {
            val v = sample / 32767.0
            sum += v * v
        }
        return 10.0 * log10(sum / frame.size + 1e-18)
    }

    private fun rmsDb(frames: List<ShortArray>): Double {
        var sum = 0.0
        var count = 0
        for (frame in frames) {
            for (sample in frame) {
                val v = sample / 32767.0
                sum += v * v
                count++
            }
        }
        return 10.0 * log10(sum / count + 1e-18)
    }

    private fun processAndCollect(
        chain: AudioProcessorChain,
        tone: Tone,
        frames: Int,
        mode: NoiseGate.Mode,
    ): List<ShortArray> = List(frames) {
        val frame = tone.nextFrame()
        chain.processTx(frame, mode = mode)
        frame
    }

    // ---------------------------------------------------------------- HPF

    @Test
    fun highPassFilterCutsRumbleAndPassesSpeechBand() {
        val config = DspConfig(
            hpfCutoffHz = 120f,
            gateEnabled = false,
            compEnabled = false,
            compMakeupDb = 0f,
            ceilingDb = -0.1f,
            limiterKneeDb = 0.5f,
        )

        val lowChain = AudioProcessorChain(config)
        val lowTone = Tone(40.0, 0.25)
        processAndCollect(lowChain, lowTone, 60, NoiseGate.Mode.FORCE_OPEN) // settle transient
        val lowOut = rmsDb(processAndCollect(lowChain, lowTone, 20, NoiseGate.Mode.FORCE_OPEN))

        val highChain = AudioProcessorChain(config)
        val highTone = Tone(1_000.0, 0.25)
        processAndCollect(highChain, highTone, 20, NoiseGate.Mode.FORCE_OPEN)
        val highOut = rmsDb(processAndCollect(highChain, highTone, 20, NoiseGate.Mode.FORCE_OPEN))

        // 1 kHz passes nearly untouched (peak 0.25 => RMS about -15 dBFS).
        assertTrue("speech band should pass: $highOut", highOut > -16.5 && highOut < -13.5)
        // 40 Hz is at least 15 dB below the 1 kHz reference (theory: ~19 dB).
        assertTrue("rumble should be attenuated: low=$lowOut high=$highOut", highOut - lowOut > 15.0)
    }

    // --------------------------------------------------------------- gate

    @Test
    fun noiseGateSuppressesHissOpensOnSpeechWithoutClippingOnset() {
        val config = DspConfig(
            hpfCutoffHz = 80f,
            gateEnabled = true,
            gateThresholdDb = -40f,
            gateHysteresisDb = 6f,
            gateAttackMs = 2f,
            gateHoldMs = 80f,
            gateReleaseMs = 80f,
            gateFloorDb = -80f,
            compEnabled = false,
            compMakeupDb = 0f,
            ceilingDb = -0.5f,
            limiterKneeDb = 1f,
        )
        val chain = AudioProcessorChain(config)

        // Quiet 1 kHz hiss at -70 dBFS peak must stay gated.
        val hiss = Tone(1_000.0, amp(-70.0))
        val quietFrames = processAndCollect(chain, hiss, 12, NoiseGate.Mode.AUTO)
        assertFalse("gate should remain closed on -70 dBFS hiss", chain.gateOpen)
        val settledHissDb = rmsDb(quietFrames.takeLast(4))
        assertTrue("hiss should be suppressed, got $settledHissDb dBFS", settledHissDb < -80.0)

        // Loud speech at -12 dBFS peak opens the gate immediately.
        val voice = Tone(1_000.0, amp(-12.0))
        val onset = voice.nextFrame()
        chain.processTx(onset, mode = NoiseGate.Mode.AUTO)
        assertTrue("gate should open on speech onset", chain.gateOpen)
        val onsetFirstHalfDb = rmsDb(onset.copyOfRange(0, AudioSpec.FRAME_SAMPLES / 2))
        val steadyFrames = processAndCollect(chain, voice, 10, NoiseGate.Mode.AUTO)
        val steadyDb = rmsDb(steadyFrames.takeLast(5))
        assertTrue("steady voice should be near -15 dBFS, got $steadyDb", steadyDb > -17.0 && steadyDb < -13.0)
        // Word beginnings: the first 10 ms must not be clipped to silence.
        assertTrue(
            "speech onset was clipped: firstHalf=$onsetFirstHalfDb steady=$steadyDb",
            onsetFirstHalfDb > steadyDb - 12.0,
        )

        // Returning to hiss: hold bridges short pauses, then the gate closes.
        processAndCollect(chain, hiss, 16, NoiseGate.Mode.AUTO) // 320 ms: hold 80 ms + release 80 ms + margin
        assertFalse("gate should close after hold + release", chain.gateOpen)
        val afterClose = hiss.nextFrame()
        chain.processTx(afterClose, mode = NoiseGate.Mode.AUTO)
        assertTrue("closed gate should mute hiss, got ${rmsDb(afterClose)}", rmsDb(afterClose) < -90.0)
    }

    @Test
    fun forcedGateModesOverrideTheVad() {
        val config = DspConfig(
            hpfCutoffHz = 80f,
            gateEnabled = true,
            gateThresholdDb = -40f,
            gateFloorDb = -80f,
            gateAttackMs = 2f,
            gateHoldMs = 50f,
            gateReleaseMs = 50f,
            compEnabled = false,
            compMakeupDb = 0f,
            ceilingDb = -0.5f,
            limiterKneeDb = 1f,
        )
        val chain = AudioProcessorChain(config)

        // FORCE_OPEN lets quiet audio through for manual PTT / latch.
        // Peak = -67 dBFS => RMS = -70 dBFS.
        val quiet = Tone(1_000.0, amp(-70.0) * sqrt(2.0))
        processAndCollect(chain, quiet, 10, NoiseGate.Mode.FORCE_OPEN)
        val openFrame = quiet.nextFrame()
        chain.processTx(openFrame, mode = NoiseGate.Mode.FORCE_OPEN)
        assertTrue(chain.gateOpen)
        assertEquals(-70.0, rmsDb(openFrame), 1.5)

        // FORCE_CLOSED keeps the gate shut even when ambient noise is loud.
        val loud = Tone(1_000.0, amp(-12.0))
        processAndCollect(chain, loud, 30, NoiseGate.Mode.FORCE_CLOSED) // 600 ms release to floor
        val closedFrame = loud.nextFrame()
        chain.processTx(closedFrame, mode = NoiseGate.Mode.FORCE_CLOSED)
        assertFalse(chain.gateOpen)
        assertTrue("forced-closed output should be strongly attenuated: ${rmsDb(closedFrame)}", rmsDb(closedFrame) < -55.0)
    }

    // --------------------------------------------------------- compressor

    @Test
    fun compressorFollowsStaticCurveWithConfiguredRatio() {
        val config = DspConfig(
            hpfCutoffHz = 60f,
            gateEnabled = false,
            compEnabled = true,
            compThresholdDb = -20f,
            compRatio = 4f,
            compAttackMs = 5f,
            compReleaseMs = 80f,
            compMakeupDb = 0f,
            ceilingDb = -0.1f,
            limiterKneeDb = 0.5f,
        )
        val chain = AudioProcessorChain(config)

        // The detector is a peak envelope: a sine with -6 dBFS peak (RMS -9.03 dBFS)
        // sits 14 dB above the -20 dBFS threshold. At 4:1 the static curve gives
        // -10.5 dB gain reduction, a -16.5 dBFS peak (-19.53 dBFS RMS) output.
        val voice = Tone(1_000.0, amp(-6.0))
        processAndCollect(chain, voice, 100, NoiseGate.Mode.AUTO) // 2 s: fully settled
        val steady = processAndCollect(chain, voice, 25, NoiseGate.Mode.AUTO)

        assertEquals(-19.53, rmsDb(steady), 0.8)
        assertEquals(-10.5, chain.compressorReductionDb.toDouble(), 0.8)
        assertTrue("compressor output should not hit the limiter", chain.txLimiterReductionDb > -0.05f)
        assertTrue(chain.compressorReductionDb <= 0f)
    }

    @Test
    fun compressorLeavesQuietSignalAndUnityRatioUntouched() {
        // Signal below threshold: no gain reduction.
        val quietChain = AudioProcessorChain(
            DspConfig(
                hpfCutoffHz = 60f,
                gateEnabled = false,
                compEnabled = true,
                compThresholdDb = -20f,
                compRatio = 4f,
                compAttackMs = 5f,
                compReleaseMs = 80f,
                compMakeupDb = 0f,
                ceilingDb = -0.1f,
                limiterKneeDb = 0.5f,
            ),
        )
        val quietTone = Tone(1_000.0, amp(-30.0) * sqrt(2.0)) // peak -27 dBFS, below threshold
        processAndCollect(quietChain, quietTone, 40, NoiseGate.Mode.AUTO)
        val quietOut = processAndCollect(quietChain, quietTone, 15, NoiseGate.Mode.AUTO)
        assertEquals(-30.0, rmsDb(quietOut), 0.6)
        assertEquals(0.0, quietChain.compressorReductionDb.toDouble(), 0.05)

        // 1:1 ratio is mathematically transparent.
        val unityChain = AudioProcessorChain(
            DspConfig(
                hpfCutoffHz = 60f,
                gateEnabled = false,
                compEnabled = true,
                compThresholdDb = -20f,
                compRatio = 1f,
                compMakeupDb = 0f,
                ceilingDb = -0.1f,
                limiterKneeDb = 0.5f,
            ),
        )
        val loudTone = Tone(1_000.0, 0.5) // peak -6 dBFS
        processAndCollect(unityChain, loudTone, 60, NoiseGate.Mode.AUTO)
        val unityOut = processAndCollect(unityChain, loudTone, 15, NoiseGate.Mode.AUTO)
        assertEquals(-9.03, rmsDb(unityOut), 0.8) // 0.5/sqrt(2) RMS
        assertEquals(0.0, unityChain.compressorReductionDb.toDouble(), 0.01)
        assertTrue("make-up gain must be zero in this test", unityChain.txLimiterReductionDb > -0.05f)
    }

    // ------------------------------------------------------------ limiter

    @Test
    fun txLimiterNeverExceedsCeilingForFullScaleInput() {
        val config = DspConfig(
            hpfCutoffHz = 60f,
            gateEnabled = false,
            compEnabled = false,
            compMakeupDb = 0f,
            ceilingDb = -1f,
            limiterKneeDb = 3f,
        )
        val chain = AudioProcessorChain(config)
        val hot = Tone(1_000.0, 1.0) // 0 dBFS peak, above the -4 dBFS knee
        val frames = processAndCollect(chain, hot, 40, NoiseGate.Mode.AUTO)

        val ceilingLinear = 10.0.pow(-1.0 / 20.0)
        val maxAllowedPcm = ceilingLinear * 32767.0 + 2.0
        var maxAbs = 0
        for (frame in frames) {
            for (sample in frame) maxAbs = maxOf(maxAbs, abs(sample.toInt()))
        }
        assertTrue("output peaked at $maxAbs > $maxAllowedPcm", maxAbs <= maxAllowedPcm)
        assertTrue("limiter should report reduction, got ${chain.txLimiterReductionDb}", chain.txLimiterReductionDb < -0.3f)
        // Limiting is not muting: output RMS should still be strong.
        assertTrue("limited output too quiet: ${rmsDb(frames.takeLast(10))}", rmsDb(frames.takeLast(10)) > -6.0)
    }

    @Test
    fun limiterSoftKneeSaturatesExtremeFloatsAtTheCeiling() {
        val limiter = Limiter().apply { configure(-1f, 3f) }
        val ceiling = 10.0.pow(-1.0 / 20.0).toFloat()

        limiter.beginFrame()
        val positive = limiter.processSample(3.981f) // +12 dBFS
        val negative = limiter.processSample(-3.981f)
        assertTrue("positive sample exceeded ceiling: $positive", positive <= ceiling && positive > 0f)
        assertEquals(ceiling, positive, 1e-4f)
        assertEquals(-ceiling, negative, 1e-4f)
        assertTrue("expected strong reduction, got ${limiter.currentFrameReductionDb}", limiter.currentFrameReductionDb < -10f)

        // Below the knee the limiter is exactly transparent.
        limiter.beginFrame()
        assertEquals(0.25f, limiter.processSample(0.25f), 0f)
        assertEquals(0f, limiter.currentFrameReductionDb, 0f)
    }

    @Test
    fun rxLimiterProtectsMixBusWhenSeveralPeersSum() {
        val config = DspConfig(
            hpfCutoffHz = 80f,
            gateEnabled = false,
            compEnabled = false,
            compMakeupDb = 0f,
            ceilingDb = -1f,
            limiterKneeDb = 3f,
            rxLimiterEnabled = true,
        )
        val chain = AudioProcessorChain(config)
        val mix = IntArray(AudioSpec.FRAME_SAMPLES) { 3 * 32768 } // three full-scale peers in phase
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)
        chain.processRxMix(mix, out, 0, AudioSpec.FRAME_SAMPLES)

        val ceilingLinear = 10.0.pow(-1.0 / 20.0)
        val maxAllowedPcm = ceilingLinear * 32767.0 + 2.0
        var maxAbs = 0
        var minSample = Int.MAX_VALUE
        for (sample in out) {
            maxAbs = maxOf(maxAbs, abs(sample.toInt()))
            minSample = minOf(minSample, sample.toInt())
        }
        assertTrue("RX mix peaked at $maxAbs > $maxAllowedPcm", maxAbs <= maxAllowedPcm)
        assertTrue("RX limiter should clamp positive overs to the ceiling", minSample > 29000)
        assertTrue("RX limiter should report reduction, got ${chain.rxLimiterReductionDb}", chain.rxLimiterReductionDb < -8.0f)

        // Disabling the RX limiter falls back to plain hard clamping of the mix.
        chain.updateConfig(config.copy(rxLimiterEnabled = false))
        chain.processRxMix(mix, out, 0, AudioSpec.FRAME_SAMPLES)
        assertEquals(32767, out[0].toInt())
        assertEquals(0f, chain.rxLimiterReductionDb, 0f)
    }

    // ----------------------------------------------------- robustness/config

    @Test
    fun sanitizerClampsUnsafeParametersAndPresetsStayDiscoverable() {
        val raw = DspConfig(
            hpfCutoffHz = 10f,
            gateThresholdDb = 0f,
            gateHysteresisDb = -5f,
            gateAttackMs = 0f,
            gateHoldMs = -10f,
            gateReleaseMs = 1f,
            gateFloorDb = 0f,
            compThresholdDb = 10f,
            compRatio = 0f,
            compAttackMs = 0f,
            compReleaseMs = 1f,
            compMakeupDb = 99f,
            ceilingDb = 5f,
            limiterKneeDb = 99f,
        )
        val clean = raw.sanitized()
        assertEquals(60f, clean.hpfCutoffHz)
        assertEquals(-15f, clean.gateThresholdDb)
        assertEquals(0f, clean.gateHysteresisDb)
        assertEquals(0.5f, clean.gateAttackMs)
        assertEquals(0f, clean.gateHoldMs)
        assertEquals(20f, clean.gateReleaseMs)
        assertEquals(-20f, clean.gateFloorDb)
        assertEquals(0f, clean.compThresholdDb)
        assertEquals(1f, clean.compRatio)
        assertEquals(0.5f, clean.compAttackMs)
        assertEquals(20f, clean.compReleaseMs)
        assertEquals(24f, clean.compMakeupDb)
        assertEquals(-0.1f, clean.ceilingDb)
        assertEquals(12f, clean.limiterKneeDb)

        // Preset matching ignores the hardware NS / RX limiter toggles.
        DspPreset.entries.forEach { preset ->
            val withFlags = preset.config.copy(hardwareNoiseSuppression = !preset.config.hardwareNoiseSuppression, rxLimiterEnabled = false)
            assertEquals(preset, DspPreset.matching(withFlags))
        }
        assertTrue(DspPreset.matching(DspConfig.DEFAULT) == null)
    }

    @Test
    fun chainStaysFiniteForSilenceFullScaleAlternatingAndExtremeConfig() {
        val extreme = DspConfig(
            hpfCutoffHz = 240f,
            gateEnabled = true,
            gateThresholdDb = -15f,
            gateHysteresisDb = 15f,
            gateAttackMs = 0.5f,
            gateHoldMs = 500f,
            gateReleaseMs = 20f,
            gateFloorDb = -20f,
            compEnabled = true,
            compThresholdDb = -60f,
            compRatio = 20f,
            compAttackMs = 0.5f,
            compReleaseMs = 20f,
            compMakeupDb = 24f,
            ceilingDb = -12f,
            limiterKneeDb = 12f,
        )
        val chain = AudioProcessorChain(extreme)
        val inputs = listOf(
            ShortArray(AudioSpec.FRAME_SAMPLES) { 0 },
            ShortArray(AudioSpec.FRAME_SAMPLES) { 32767 },
            ShortArray(AudioSpec.FRAME_SAMPLES) { -32768 },
            ShortArray(AudioSpec.FRAME_SAMPLES) { if (it % 2 == 0) 32767 else -32768 },
            Tone(50.0, 1.0).nextFrame(),
            Tone(1_000.0, 0.8).nextFrame(),
        )
        for (input in inputs) {
            repeat(10) {
                val frame = input.copyOf()
                chain.processTx(frame, mode = NoiseGate.Mode.AUTO)
                assertTrue("input level not finite", chain.inputLevelDb.isFinite())
                assertTrue("output level not finite", chain.outputLevelDb.isFinite())
                assertTrue("compressor reduction not finite", chain.compressorReductionDb.isFinite())
                assertTrue("compressor reduction positive", chain.compressorReductionDb <= 0.001f)
                assertTrue("limiter reduction not finite", chain.txLimiterReductionDb.isFinite())
                assertTrue("limiter reduction positive", chain.txLimiterReductionDb <= 0.001f)
            }
        }
    }

    @Test
    fun individualStagesRecoverFromNonFiniteSamples() {
        val hpf = HighPassFilter().apply { configure(100f, 16_000f) }
        assertTrue(hpf.processSample(Float.NaN).isFinite())
        assertTrue(hpf.processSample(Float.POSITIVE_INFINITY).isFinite())
        assertEquals(0f, hpf.processSample(0f), 0f)

        val gate = NoiseGate().apply { configure(DspConfig.DEFAULT, 16_000f) }
        assertTrue(gate.processSample(Float.NaN, NoiseGate.Mode.AUTO).isFinite())
        // After garbage input the detector must still be able to open on real speech.
        repeat(400) { gate.processSample(0.25f, NoiseGate.Mode.AUTO) }
        assertTrue("gate envelope was poisoned by NaN", gate.isOpen)

        val comp = Compressor().apply {
            configure(
                DspConfig.DEFAULT.copy(compThresholdDb = -20f, compRatio = 4f, compMakeupDb = 0f),
                16_000f,
            )
        }
        assertTrue(comp.processSample(Float.NaN).isFinite())
        repeat(400) { comp.processSample(0.5f) }
        assertTrue("compressor stopped responding after NaN: ${comp.gainReductionDb}", comp.gainReductionDb < -1f)

        val limiter = Limiter().apply { configure(-1f, 3f) }
        assertTrue(limiter.processSample(Float.NaN).isFinite())
        assertTrue(limiter.processSample(Float.NEGATIVE_INFINITY).isFinite())
        assertTrue(limiter.processSample(Float.POSITIVE_INFINITY).isFinite())
    }
}
