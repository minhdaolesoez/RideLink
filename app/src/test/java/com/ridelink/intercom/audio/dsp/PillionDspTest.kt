package com.ridelink.intercom.audio.dsp

import com.ridelink.intercom.audio.AudioSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Unit tests for the Pillion / Saigon additions: VAD hangover, bleed guard,
 * steep wind HPF, presence EQ, horn tamer, leveler, BT SCO dynamics, the full
 * Saigon chain ceiling and RNNoise VAD-hangover integration.
 */
class PillionDspTest {

    // ------------------------------------------------------------- helpers

    private class Tone(private val freqHz: Double, private val peakAmplitude: Double) {
        private var n: Long = 0

        fun nextFrame(samples: Int = AudioSpec.FRAME_SAMPLES): ShortArray = ShortArray(samples) {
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

    private fun processTone(
        chain: AudioProcessorChain,
        tone: Tone,
        frames: Int,
        mode: NoiseGate.Mode,
        remoteActive: Boolean = false,
    ): List<ShortArray> = List(frames) {
        val frame = tone.nextFrame()
        chain.processTx(frame, mode = mode, remoteActive = remoteActive)
        frame
    }

    private fun assertFinite(name: String, value: Float) {
        assertTrue("$name must be finite, was $value", value.isFinite())
    }

    // -------------------------------------------------------- VAD hangover

    private fun activeFrameCount(hangoverMs: Float, threshold: Float = 0.5f): Int {
        val hangover = VadHangover()
        hangover.configure(hangoverMs, threshold)
        var active = 0
        if (hangover.update(0.9f, 20f)) active++
        // Feed low VAD until the timer closes; hard cap prevents infinite loops.
        var guard = 0
        while (guard++ < 100 && hangover.update(0.0f, 20f)) active++
        return active
    }

    @Test
    fun vadHangoverHoldsForConfiguredBandIncludingTriggerFrame() {
        assertEquals(9, activeFrameCount(180f))
        assertEquals(11, activeFrameCount(220f))
        assertEquals(14, activeFrameCount(280f))
    }

    @Test
    fun vadHangoverRetriggerResetsTimerAndRejectsNonFiniteInputs() {
        val hangover = VadHangover()
        hangover.configure(200f, 0.5f)
        assertTrue(hangover.update(0.8f, 20f))
        assertTrue(hangover.update(0.0f, 20f)) // 180 left
        assertTrue(hangover.update(0.8f, 20f)) // re-arm to 200
        assertEquals(200f, hangover.remaining, 1e-4f)
        repeat(9) { assertTrue("still holding frame $it", hangover.update(0f, 20f)) }
        assertFalse("closed after 200 ms", hangover.update(0f, 20f))

        // NaN/Inf VAD and frame durations must not arm or poison the timer.
        hangover.reset()
        assertFalse(hangover.update(Float.NaN, 20f))
        assertFalse(hangover.update(Float.POSITIVE_INFINITY, 20f))
        assertTrue(hangover.update(1f, Float.NaN)) // NaN duration treated as zero
        assertTrue("zero-length frame does not advance the timer", hangover.update(0f, 0f))
        repeat(9) { assertTrue("still within 200 ms", hangover.update(0f, 20f)) }
        assertFalse("closed after 200 ms", hangover.update(0f, 20f))
    }

    @Test
    fun vadHangoverClampsConfigurationRange() {
        val hangover = VadHangover()
        hangover.configure(999f, 5f)
        assertEquals(400f, hangover.hangoverMs, 0f)
        assertEquals(0.95f, hangover.threshold, 0f)
        hangover.configure(-50f, -2f)
        assertEquals(0f, hangover.hangoverMs, 0f)
        assertEquals(0.05f, hangover.threshold, 0f)
    }

    // --------------------------------------------------------- bleed guard

    @Test
    fun bleedGuardPolicyClosesQuietLocalMicOnlyWhilePartnerIsActive() {
        val guard = BleedGuard()
        val config = DspConfig(bleedGuardEnabled = true, bleedDuckDb = -8f, bleedPriorityMarginDb = 6f)
        guard.configure(config, 16_000f)

        // remote active, local quiet (-56 < -44 + 6) -> duck
        assertTrue(guard.decide(true, -56f, -44f, 6f, manualOverride = false, enabled = true))
        // local near field (-30 >= -38) overrides
        assertFalse(guard.decide(true, -30f, -44f, 6f, manualOverride = false, enabled = true))
        // boundary: just below threshold ducks
        assertTrue(guard.decide(true, -38.1f, -44f, 6f, manualOverride = false, enabled = true))
        assertFalse(guard.decide(true, -38f, -44f, 6f, manualOverride = false, enabled = true))
        // manual PTT/latch override always wins
        assertFalse(guard.decide(true, -70f, -44f, 6f, manualOverride = true, enabled = true))
        // partner silent or guard disabled -> never ducks
        assertFalse(guard.decide(false, -70f, -44f, 6f, manualOverride = false, enabled = true))
        assertFalse(guard.decide(true, -70f, -44f, 6f, manualOverride = false, enabled = false))
        // non-finite level is treated as silence (bleed)
        assertTrue(guard.decide(true, Float.NaN, -44f, 6f, manualOverride = false, enabled = true))
        // margin is sanitized to 0..18 dB
        assertFalse(guard.decide(true, -20f, -44f, 40f, manualOverride = false, enabled = true))
    }

    @Test
    fun bleedGuardGainSmoothesWithFastAttackAndSlowRelease() {
        val guard = BleedGuard()
        guard.configure(DspConfig(bleedGuardEnabled = true, bleedDuckDb = -8f), 16_000f)
        assertEquals(1f, guard.currentGain, 0f)

        guard.setTarget(true)
        assertTrue(guard.isDucking)
        // 12 ms attack: after one time constant gain should have covered ~63% of the way.
        repeat(192) { guard.nextGain() }
        assertTrue("attack should be well underway: ${guard.currentGain}", guard.currentGain < 0.75f)
        repeat(16_000) { guard.nextGain() }
        val ducked = 10.0.pow(-8.0 / 20.0)
        assertEquals("gain settles at -8 dB", ducked.toFloat(), guard.currentGain, 0.002f)
        assertEquals(-8f, guard.reductionDb, 0.3f)

        guard.setTarget(false)
        assertFalse(guard.isDucking)
        // Release is slower (140 ms) than attack.
        val afterAttackWindow = guard.currentGain
        repeat(192) { guard.nextGain() }
        assertTrue("release should be slower than attack", guard.currentGain > afterAttackWindow)
        assertTrue("still releasing after 12 ms", guard.currentGain < 0.95f)
        repeat(32_000) { guard.nextGain() }
        assertTrue("gain returns to unity", guard.currentGain > 0.999f)

        guard.reset()
        assertEquals(1f, guard.currentGain, 0f)
        assertFalse(guard.isDucking)
    }

    // --------------------------------------------------- HPF order / stages

    private fun hpfRmsDb(order: Int, cutoffHz: Float, toneHz: Double): Double {
        val hpf = HighPassFilter()
        val rate = 16_000f
        hpf.configure(cutoffHz, rate, order)
        var sum = 0.0
        var count = 0
        // 1.5 s total; skip first 0.5 s for filter settle.
        for (i in 0 until 24_000) {
            val x = (0.25 * sin(2.0 * PI * toneHz * i / rate)).toFloat()
            val y = hpf.processSample(x)
            if (i >= 8_000) {
                sum += y * y
                count++
            }
        }
        return 10.0 * log10(sum / count + 1e-18)
    }

    @Test
    fun fourthOrderWindHpfCutsAboveCutoffHarderThanSecondOrder() {
        // Below the 160 Hz corner (80 Hz = 0.5 fc), 24 dB/oct should beat
        // 12 dB/oct by roughly 12 dB (theoretical -24 dB vs -12 dB).
        val second = hpfRmsDb(order = 2, cutoffHz = 160f, toneHz = 80.0)
        val fourth = hpfRmsDb(order = 4, cutoffHz = 160f, toneHz = 80.0)
        assertTrue("4th order should cut more: 2nd=$second 4th=$fourth", second - fourth > 10.0)
        assertTrue("4th order should be deeply attenuated: $fourth", fourth < -30.0)

        // Both orders let 1 kHz speech through nearly untouched (input RMS -15.05 dBFS).
        val speechSecond = hpfRmsDb(order = 2, cutoffHz = 160f, toneHz = 1_000.0)
        val speechFourth = hpfRmsDb(order = 4, cutoffHz = 160f, toneHz = 1_000.0)
        assertTrue("2nd order speech passband: $speechSecond", speechSecond > -16.0)
        assertTrue("4th order speech passband: $speechFourth", speechFourth > -16.0)
    }

    // ------------------------------------------------- presence EQ / tamer

    @Test
    fun peakingEqBoostsPresenceBandAndLeavesSpeechFundamentalsAlone() {
        val rate = 16_000f
        fun responseDb(toneHz: Double): Double {
            val eq = PeakingEq()
            eq.configure(frequencyHz = 2400f, gainDb = 3f, q = 0.9f, sampleRate = rate)
            var inSum = 0.0
            var outSum = 0.0
            var count = 0
            for (i in 0 until 16_000) {
                val x = (0.1 * sin(2.0 * PI * toneHz * i / rate)).toFloat()
                val y = eq.processSample(x)
                if (i >= 4_000) {
                    inSum += x * x
                    outSum += y * y
                    count++
                }
            }
            return 10.0 * log10((outSum / count + 1e-18) / (inSum / count + 1e-18))
        }

        val boost = responseDb(2400.0)
        assertEquals("presence peak gain", 3.0, boost, 0.8)
        val low = responseDb(300.0)
        assertEquals("low voice fundamentals untouched", 0.0, low, 0.5)
    }

    private fun tamerRun(toneHz: Double): Pair<Float, Double> {
        val tamer = HarshnessTamer()
        tamer.configure(
            DspConfig(
                hornTamerEnabled = true,
                hornTamerThresholdDb = -32f,
                hornTamerMaxReductionDb = 9f,
                hornTamerFrequencyHz = 3400f,
            ),
            sampleRate = 16_000f,
        )
        var inSum = 0.0
        var outSum = 0.0
        var count = 0
        var lastReduction = 0f
        for (i in 0 until 16_000) {
            val x = (0.25 * sin(2.0 * PI * toneHz * i / 16_000.0)).toFloat()
            val y = tamer.processSample(x)
            assertTrue("tamer output finite", y.isFinite())
            if (i >= 4_000) {
                inSum += x * x
                outSum += y * y
                count++
                lastReduction = tamer.reductionDb
            }
        }
        val attenuationDb = 10.0 * log10((outSum / count + 1e-18) / (inSum / count + 1e-18))
        return lastReduction to attenuationDb
    }

    @Test
    fun hornTamerAttenuatesHarshBandWithoutDullingLowVoice() {
        val (harshReduction, harshAttenuation) = tamerRun(3400.0)
        assertTrue("3.4 kHz horn band should be reduced: $harshReduction", harshReduction < -2f)
        assertTrue("band output should drop: $harshAttenuation", harshAttenuation < -1.0)

        val (midReduction, midAttenuation) = tamerRun(500.0)
        assertTrue("500 Hz total attenuation stays small: $midAttenuation", midAttenuation > -0.8)
        assertTrue("500 Hz band gain reduction is bounded: $midReduction", midReduction > -4f)

        val (lowReduction, lowAttenuation) = tamerRun(200.0)
        assertTrue("200 Hz voice fundamental must not trigger tamer: $lowReduction", lowReduction > -0.3f)
        assertEquals("low voice should pass untouched", 0.0, lowAttenuation, 0.5)
    }

    // ------------------------------------------------------------ leveler

    @Test
    fun levelerBoundsBoostAndCutAndRelaxesToUnityWhenIdle() {
        val config = DspConfig(
            levelerEnabled = true,
            levelerTargetDb = -20f,
            levelerMaxBoostDb = 8f,
            levelerMaxCutDb = 6f,
        )
        val rate = 16_000f
        fun sineSample(i: Int, amplitude: Double): Float = (amplitude * sin(2.0 * PI * 440.0 * i / rate)).toFloat()

        val quiet = Leveler()
        quiet.configure(config, rate)
        for (i in 0 until 48_000) quiet.processSample(sineSample(i, 0.02), active = true)
        assertTrue("quiet mic boosts toward +8 dB: ${quiet.currentGainDb}", quiet.currentGainDb in 7.5f..8.001f)

        val loud = Leveler()
        loud.configure(config, rate)
        for (i in 0 until 48_000) loud.processSample(sineSample(i, 0.8), active = true)
        assertTrue("loud mic cuts toward -6 dB: ${loud.currentGainDb}", loud.currentGainDb in -6.001f..-5.5f)

        // Idle (gate closed) gain must relax back to 0 dB and stay there.
        for (i in 0 until 64_000) loud.processSample(sineSample(i, 0.8), active = false)
        assertTrue("idle leveler relaxes to 0 dB: ${loud.currentGainDb}", loud.currentGainDb > -0.1f)

        val idle = Leveler()
        idle.configure(config, rate)
        for (i in 0 until 16_000) idle.processSample(0f, active = false)
        assertEquals("silence is never boosted", 0f, idle.currentGainDb, 0.0001f)
    }

    // --------------------------------------------------- BT SCO dynamics

    @Test
    fun btScoRouteTightensCompressorCurve() {
        val config = DspConfig(
            hpfCutoffHz = 60f,
            gateEnabled = false,
            compEnabled = true,
            compThresholdDb = -30f,
            compRatio = 4f,
            compAttackMs = 5f,
            compReleaseMs = 80f,
            compMakeupDb = 2f,
            ceilingDb = -0.5f,
            limiterKneeDb = 1f,
            btScoTighten = true,
            rnnoiseEnabled = false,
            bleedGuardEnabled = false,
            presenceEnabled = false,
            hornTamerEnabled = false,
            levelerEnabled = false,
        )

        val chain = AudioProcessorChain(config, rnnoiseBackend = null)
        assertFalse(chain.btScoTuningActive)

        val toneA = Tone(1_000.0, amp(-14.0))
        processTone(chain, toneA, 60, NoiseGate.Mode.FORCE_OPEN)
        val normalReduction = chain.compressorReductionDb
        assertTrue("compressor should be working: $normalReduction", normalReduction < -2f)

        chain.setBtScoActive(true)
        assertTrue(chain.btScoTuningActive)
        val toneB = Tone(1_000.0, amp(-14.0))
        processTone(chain, toneB, 60, NoiseGate.Mode.FORCE_OPEN)
        val btScoReduction = chain.compressorReductionDb

        assertTrue(
            "BT SCO should compress harder: normal=$normalReduction btSco=$btScoReduction",
            btScoReduction < normalReduction - 1.5f,
        )

        // Turning the preference off restores the normal curve.
        chain.updateConfig(config.copy(btScoTighten = false))
        assertFalse(chain.btScoTuningActive)
    }

    // ------------------------------------------------- bleed in full chain

    @Test
    fun bleedGuardClosesAndDucksQuietLocalMicUnlessNearFieldOrManual() {
        val config = DspConfig(
            hpfCutoffHz = 100f,
            hpfOrder = 2,
            gateEnabled = true,
            gateThresholdDb = -44f,
            gateHysteresisDb = 6f,
            gateAttackMs = 2f,
            gateHoldMs = 0f,
            gateReleaseMs = 20f,
            gateFloorDb = -80f,
            compEnabled = false,
            rnnoiseEnabled = false,
            bleedGuardEnabled = true,
            bleedDuckDb = -8f,
            bleedPriorityMarginDb = 6f,
            presenceEnabled = false,
            hornTamerEnabled = false,
            levelerEnabled = false,
            ceilingDb = -0.5f,
            limiterKneeDb = 1f,
        )
        val chain = AudioProcessorChain(config, rnnoiseBackend = null)

        // Quiet local voice while partner talks -> bleed: gate shut and residual ducked.
        val quiet = Tone(1_000.0, amp(-56.0))
        processTone(chain, quiet, 60, NoiseGate.Mode.AUTO, remoteActive = true)
        assertTrue("quiet mic treated as bleed", chain.bleedDucking)
        assertFalse("bleed forces gate closed", chain.gateOpen)
        assertTrue(
            "bleed duck settles near -8 dB: ${chain.bleedDuckReductionDb}",
            chain.bleedDuckReductionDb in -8.5f..-6.5f,
        )

        // Loud near-field local voice interrupts immediately.
        val loud = Tone(1_000.0, amp(-20.0))
        processTone(chain, loud, 12, NoiseGate.Mode.AUTO, remoteActive = true)
        assertFalse("near-field voice overrides bleed", chain.bleedDucking)
        assertTrue("near-field voice opens gate", chain.gateOpen)

        // Back to quiet -> guard re-engages.
        processTone(chain, quiet, 4, NoiseGate.Mode.AUTO, remoteActive = true)
        assertTrue("guard re-engages on quiet mic", chain.bleedDucking)

        // Manual PTT/FORCE_OPEN always overrides even with a quiet mic.
        processTone(chain, quiet, 4, NoiseGate.Mode.FORCE_OPEN, remoteActive = true)
        assertFalse("manual talk overrides bleed guard", chain.bleedDucking)
        assertTrue("manual talk forces gate open", chain.gateOpen)

        // Partner silent -> no ducking.
        val quiet2 = Tone(1_000.0, amp(-56.0))
        val chain2 = AudioProcessorChain(config, rnnoiseBackend = null)
        processTone(chain2, quiet2, 10, NoiseGate.Mode.AUTO, remoteActive = false)
        assertFalse(chain2.bleedDucking)
        assertFalse(chain2.gateOpen)
    }

    // --------------------------------------- Saigon limiter / robustness

    @Test
    fun saigonChainBrickwallLimitsHotTxAndRxAndKeepsTelemetryFinite() {
        val config = DspPreset.SAIGON_PILLION.config.copy(rnnoiseEnabled = false)
        val chain = AudioProcessorChain(config, rnnoiseBackend = null)
        val ceiling = chain.txCeilingAmplitude
        assertEquals("Saigon preset ceiling -1 dBFS", 10.0.pow(-1.0 / 20.0).toFloat(), ceiling, 1e-3f)
        val maxSample = (ceiling * 32767f).roundToInt() + 2

        // Full-scale 1 kHz tone through the whole Saigon chain (compressor, presence,
        // tamer, leveler, limiter) must never cross -1 dBFS.
        val hot = Tone(1_000.0, 1.0)
        var maxSeen = 0
        repeat(80) {
            val frame = hot.nextFrame()
            chain.processTx(frame, mode = NoiseGate.Mode.FORCE_OPEN)
            for (s in frame) maxSeen = maxOf(maxSeen, kotlin.math.abs(s.toInt()))
        }
        assertTrue("TX exceeded ceiling: $maxSeen > $maxSample", maxSeen <= maxSample)

        assertFinite("inputLevelDb", chain.inputLevelDb)
        assertFinite("outputLevelDb", chain.outputLevelDb)
        assertFinite("gateGainDb", chain.gateGainDb)
        assertFinite("compressorReductionDb", chain.compressorReductionDb)
        assertFinite("txLimiterReductionDb", chain.txLimiterReductionDb)
        assertFinite("rxLimiterReductionDb", chain.rxLimiterReductionDb)
        assertFinite("vadScore", chain.vadScore)
        assertFinite("hornTamerReductionDb", chain.hornTamerReductionDb)
        assertFinite("levelerGainDb", chain.levelerGainDb)
        assertFinite("bleedDuckReductionDb", chain.bleedDuckReductionDb)
        assertTrue("input level within sane range", chain.inputLevelDb in -120f..0f)
        assertTrue("output level within sane range", chain.outputLevelDb in -120f..0f)

        // RX bus: full-scale and mixed multi-peer overshoot must stay under the ceiling.
        val rx = ShortArray(AudioSpec.FRAME_SAMPLES) { if (it % 2 == 0) 32767 else -32768 }
        chain.processRx(rx)
        assertTrue(rx.all { kotlin.math.abs(it.toInt()) <= maxSample })
        assertTrue("RX limiter should engage on full scale", chain.rxLimiterReductionDb < -0.5f)

        // A chain without dynamics must still brickwall at -1.0 dBFS.
        val bareConfig = DspConfig(
            hpfCutoffHz = 60f,
            gateEnabled = false,
            compEnabled = false,
            ceilingDb = -1f,
            limiterKneeDb = 2.5f,
            rnnoiseEnabled = false,
            bleedGuardEnabled = false,
            presenceEnabled = false,
            hornTamerEnabled = false,
            levelerEnabled = false,
        )
        val bare = AudioProcessorChain(bareConfig, rnnoiseBackend = null)
        val hotBare = Tone(1_000.0, 1.0)
        val hotFrame = hotBare.nextFrame()
        bare.processTx(hotFrame, mode = NoiseGate.Mode.FORCE_OPEN)
        assertTrue("TX limiter should engage", bare.txLimiterReductionDb < -0.5f)
        assertTrue(hotFrame.all { kotlin.math.abs(it.toInt()) <= maxSample })

        val mix = IntArray(AudioSpec.FRAME_SAMPLES) {
            when (it % 3) {
                0 -> Int.MAX_VALUE
                1 -> Int.MIN_VALUE
                else -> 4 * 32768
            }
        }
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)
        chain.processRxMix(mix, out)
        assertTrue(out.all { kotlin.math.abs(it.toInt()) <= maxSample })
        assertFinite("rxLimiterReductionDb after mix", chain.rxLimiterReductionDb)
    }

    // ------------------------------- RNNoise VAD hangover in full chain

    private class VadFake : RnnoiseBackend {
        var vad: Float = 0f
        var calls: Int = 0

        override fun reset() {
            calls = 0
        }

        override fun destroy() = Unit

        override fun processFrame(in48k: FloatArray, out48k: FloatArray): Float {
            calls++
            System.arraycopy(in48k, 0, out48k, 0, in48k.size)
            return vad
        }
    }

    private fun hangoverConfig(hangoverMs: Float): DspConfig =
        DspPreset.SAIGON_PILLION.config.copy(
            hpfCutoffHz = 60f,
            hpfOrder = 2,
            rnnoiseEnabled = true,
            rnnoiseMix = 1f,
            rnnoiseVadThreshold = 0.5f,
            vadHangoverMs = hangoverMs,
            gateEnabled = true,
            gateThresholdDb = -44f,
            gateHoldMs = 220f, // must be ignored while RNNoise is active
            gateReleaseMs = 20f,
            compEnabled = false,
            presenceEnabled = false,
            hornTamerEnabled = false,
            levelerEnabled = false,
            bleedGuardEnabled = false,
            ceilingDb = -0.5f,
            limiterKneeDb = 1f,
        )

    private fun chainHangoverOpenFrames(hangoverMs: Float): Pair<Int, AudioProcessorChain> {
        val fake = VadFake()
        val chain = AudioProcessorChain(hangoverConfig(hangoverMs), sampleRate = 16_000f, rnnoiseBackend = fake)

        // Trigger frame: high VAD and strong voice.
        fake.vad = 0.9f
        val speech = Tone(300.0, amp(-18.0))
        val trigger = speech.nextFrame()
        chain.processTx(trigger, mode = NoiseGate.Mode.AUTO)
        assertTrue("RNNoise should be active", chain.rnnoiseActive)
        assertTrue("TV remote backend should be available", chain.rnnoiseAvailable)
        assertEquals(0.9f, chain.vadScore, 1e-4f)
        assertTrue("trigger frame opens the gate", chain.gateOpen)

        // Release: VAD drops to 0 and the mic goes quiet. Only the hangover holds it.
        fake.vad = 0f
        val quiet = Tone(300.0, amp(-70.0))
        var openFrames = 0
        var sawInactiveRnnoise = false
        repeat(30) {
            val frame = quiet.nextFrame()
            // Sanity: 16 kHz / 320-sample frame must drive 2 RNNoise chunks.
            val before = fake.calls
            chain.processTx(frame, mode = NoiseGate.Mode.AUTO)
            assertEquals(2, fake.calls - before)
            if (!chain.rnnoiseActive) sawInactiveRnnoise = true
            if (chain.gateOpen) openFrames++
        }
        assertFalse("RNNoise stays active on quiet frames", sawInactiveRnnoise)
        return openFrames to chain
    }

    @Test
    fun chainVadHangoverHoldsGateForConfiguredWindowWhenRnnoiseActive() {
        val (frames180, chain180) = chainHangoverOpenFrames(180f)
        assertEquals("180 ms hangover = 8 low-VAD frames after trigger", 8, frames180)
        assertFalse("gate closed after hangover", chain180.gateOpen)
        assertEquals(0f, chain180.vadScore, 0f)

        val (frames220, chain220) = chainHangoverOpenFrames(220f)
        assertEquals("220 ms hangover = 10 low-VAD frames after trigger", 10, frames220)
        assertFalse(chain220.gateOpen)

        val (frames280, chain280) = chainHangoverOpenFrames(280f)
        assertEquals("280 ms hangover = 13 low-VAD frames after trigger", 13, frames280)
        assertFalse(chain280.gateOpen)
    }
}
