package com.ridelink.intercom.audio.dsp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * JVM tests for RNNoise 48 kHz / 480-sample framing, 16/24/48 kHz resampling
 * boundaries, wet/dry mixing, numerical guards and graceful fallback. No
 * native library is required: a deterministic [FakeBackend] stands in for JNI.
 */
class RnnoiseAdapterTest {

    private class FakeBackend(
        var scale: Float = 1f,
        var vad: Float = 0.8f,
        var throwAfter: Int = Int.MAX_VALUE,
        var corruptOutput: Boolean = false,
    ) : RnnoiseBackend {
        var calls: Int = 0
        var resets: Int = 0
        var destroys: Int = 0
        val callSizes = mutableListOf<Int>()
        val firstInputs = mutableListOf<Float>()

        override fun reset() {
            resets++
        }

        override fun destroy() {
            destroys++
        }

        override fun processFrame(in48k: FloatArray, out48k: FloatArray): Float {
            calls++
            if (calls > throwAfter) throw IllegalStateException("simulated JNI failure")
            callSizes.add(in48k.size)
            firstInputs.add(in48k[0])
            for (i in out48k.indices) {
                out48k[i] = when {
                    corruptOutput && i == 0 -> Float.NaN
                    corruptOutput && i == 1 -> Float.POSITIVE_INFINITY
                    corruptOutput && i == 2 -> Float.NEGATIVE_INFINITY
                    else -> in48k[i] * scale
                }
            }
            return vad
        }
    }

    private fun constant(value: Float, size: Int): FloatArray = FloatArray(size) { value }

    // ------------------------------------------------------------- fallback

    @Test
    fun missingBackendFallsBackToDryCopyWithNoCrash() {
        val adapter = Rnnoise48kAdapter(backend = null, sampleRate = 16_000, initialMix = 0.9f)
        assertFalse(adapter.isAvailable)
        assertFalse(adapter.backendPresent)

        val input = FloatArray(320) { sin(2.0 * PI * 440.0 * it / 16_000.0).toFloat() * 0.4f }
        val output = FloatArray(320) { 99f }
        val vad = adapter.process(input, output, 0, 320)

        assertEquals(-1f, vad, 0f)
        assertArrayEquals(input, output, 0f)
    }

    @Test
    fun jniAbsentChainStillRunsSaigonPresetWithoutRnnoise() {
        // Local JVM tests have no Android .so, so create() must fail gracefully.
        val native = RnnoiseProcessor.create()
        assertTrue("JVM tests must exercise the no-JNI fallback", native == null)
        assertFalse(RnnoiseProcessor.isNativeAvailable)

        val chain = AudioProcessorChain(
            DspPreset.SAIGON_PILLION.config,
            rnnoiseBackend = null,
        )
        assertFalse(chain.rnnoiseAvailable)
        val input = ShortArray(320) { (sin(2.0 * PI * 1_000.0 * it / 16_000.0) * 12_000.0).toInt().toShort() }
        repeat(20) {
            val frame = input.copyOf()
            chain.processTx(frame, mode = NoiseGate.Mode.FORCE_OPEN)
            assertFalse(chain.rnnoiseActive)
            assertEquals(0f, chain.vadScore, 0f)
            for (s in frame) assertTrue(s.toInt() in -32768..32767)
        }
    }

    // ------------------------------------------------- framing / resampling

    @Test
    fun frame16k320FeedsExactlyTwo480SampleRnnoiseFramesPer20ms() {
        val backend = FakeBackend(scale = 0.5f, vad = 0.75f)
        val adapter = Rnnoise48kAdapter(backend, sampleRate = 16_000, initialMix = 1f)
        assertTrue(adapter.isAvailable)

        val input = constant(0.25f, 320)
        val output = FloatArray(320)
        val vads = mutableListOf<Float>()
        repeat(4) { vads += adapter.process(input, output, 0, 320) }

        assertEquals("4 x 20 ms frames = 8 RNNoise 10 ms chunks", 8, backend.calls)
        assertTrue(backend.callSizes.all { it == 480 })
        assertTrue(vads.all { abs(it - 0.75f) < 1e-6f })
        // 16 kHz -> 48 kHz x3 -> 960 samples -> 2 chunks per call.
        assertEquals(listOf(480, 480), backend.callSizes.take(2))
    }

    @Test
    fun constantSignalPassesThroughCubicAndFirResamplerAtUnityWetGain() {
        val backend = FakeBackend(scale = 1f, vad = 0.3f)
        val adapter = Rnnoise48kAdapter(backend, sampleRate = 16_000, initialMix = 1f)
        val input = constant(0.25f, 320)
        val output = FloatArray(320)

        // Let the 2-sample Hermite history and 13-tap FIR settle.
        repeat(5) { adapter.process(input, output, 0, 320) }
        val settled = adapter.process(input, output, 0, 320)

        assertTrue(settled >= 0f)
        for (y in output) {
            assertTrue("non-finite resampler output", y.isFinite())
            assertEquals("steady constant should survive x3 up / FIR / x3 down", 0.25f, y, 0.01f)
        }
    }

    @Test
    fun supportedInputRatesMapToWhole480SampleChunks() {
        // 24 kHz, 480-sample (20 ms) frame -> x2 -> 960 -> 2 RNNoise chunks.
        val b24 = FakeBackend()
        val a24 = Rnnoise48kAdapter(b24, sampleRate = 24_000, initialMix = 1f)
        val out480 = FloatArray(480)
        assertTrue(a24.process(FloatArray(480) { 0.1f }, out480, 0, 480) >= 0f)
        assertEquals(2, b24.calls)
        assertTrue(b24.callSizes.all { it == 480 })

        // 48 kHz, 480-sample (10 ms) frame -> 1 chunk; 960-sample (20 ms) -> 2 chunks.
        val b48 = FakeBackend()
        val a48 = Rnnoise48kAdapter(b48, sampleRate = 48_000, initialMix = 1f)
        val out960 = FloatArray(960)
        assertTrue(a48.process(FloatArray(480) { 0.2f }, out480, 0, 480) >= 0f)
        assertEquals(1, b48.calls)
        assertTrue(a48.process(FloatArray(960) { 0.2f }, out960, 0, 960) >= 0f)
        assertEquals(3, b48.calls)
    }

    @Test
    fun frameSizeThatCannotFillA480ChunkFallsBackToDryCopy() {
        val backend = FakeBackend()
        val adapter = Rnnoise48kAdapter(backend, sampleRate = 16_000, initialMix = 1f)
        val input = FloatArray(100) { 0.123f }
        val output = FloatArray(100) { -1f }

        val vad = adapter.process(input, output, 0, 100)

        assertEquals(-1f, vad, 0f)
        assertEquals(0, backend.calls)
        assertArrayEquals(input, output, 0f)
    }

    @Test
    fun unsupportedSampleRateFallsBackWithoutCallingBackend() {
        val backend = FakeBackend()
        val adapter = Rnnoise48kAdapter(backend, sampleRate = 44_100, initialMix = 1f)
        assertFalse(adapter.isAvailable)
        val input = constant(0.3f, 441)
        val output = FloatArray(441)
        assertEquals(-1f, adapter.process(input, output, 0, 441), 0f)
        assertEquals(0, backend.calls)
        assertArrayEquals(input, output, 0f)
    }

    // ---------------------------------------------------------- wet/dry mix

    @Test
    fun wetDryBlendRespectsStrengthControl() {
        // 48 kHz avoids resampler transients so the blend is exact.
        fun render(mix: Float): FloatArray {
            val backend = FakeBackend(scale = 0.25f, vad = 0.6f)
            val adapter = Rnnoise48kAdapter(backend, sampleRate = 48_000, initialMix = mix)
            val input = constant(0.2f, 480)
            val output = FloatArray(480)
            adapter.process(input, output, 0, 480)
            return output
        }

        val fullWet = render(1f)
        val half = render(0.5f)
        val dry = render(0f)

        assertEquals(0.05f, fullWet[0], 1e-5f)
        assertEquals(0.125f, half[0], 1e-5f)
        assertEquals(0.2f, dry[0], 1e-5f)
    }

    // ----------------------------------------------------- numerical guards

    @Test
    fun nanInfInputsAndBackendOutputsNeverEscapeTheAdapter() {
        val input = FloatArray(480) { i ->
            when (i) {
                0 -> Float.NaN
                1 -> Float.POSITIVE_INFINITY
                2 -> Float.NEGATIVE_INFINITY
                else -> 0.1f
            }
        }
        // Corrupt output (NaN, +Inf, -Inf) must be replaced by finite samples.
        val corruptBackend = FakeBackend(corruptOutput = true, vad = Float.NaN)
        val adapter = Rnnoise48kAdapter(corruptBackend, sampleRate = 48_000, initialMix = 1f)
        val output = FloatArray(480)
        val vad = adapter.process(input, output, 0, 480)

        assertTrue("VAD must be finite", vad.isFinite())
        assertEquals(0f, vad, 0f)
        for (y in output) {
            assertTrue("adapter leaked non-finite output", y.isFinite())
            assertTrue(y in -1f..1f)
        }
        assertArrayEquals(FloatArray(3), output.copyOfRange(0, 3), 0f)
    }

    @Test
    fun vadProbabilityIsClampedToUnitRange() {
        fun vadFor(raw: Float): Float {
            val backend = FakeBackend(vad = raw)
            val adapter = Rnnoise48kAdapter(backend, sampleRate = 48_000, initialMix = 1f)
            return adapter.process(constant(0.01f, 480), FloatArray(480), 0, 480)
        }
        assertEquals(1f, vadFor(2.5f), 0f)
        assertEquals(0f, vadFor(-3f), 0f)
        assertEquals(0.42f, vadFor(0.42f), 1e-6f)
    }

    // ------------------------------------------------------- runtime failure

    @Test
    fun backendExceptionDegradesToDryCopyAndMarksAdapterUnavailable() {
        val backend = FakeBackend(scale = 0.5f, throwAfter = 1)
        val adapter = Rnnoise48kAdapter(backend, sampleRate = 48_000, initialMix = 1f)
        val input = constant(0.3f, 480)
        val output = FloatArray(480)

        assertTrue(adapter.process(input, output, 0, 480) >= 0f) // first frame OK
        assertEquals(1, backend.calls)

        output.fill(-5f)
        assertEquals(-1f, adapter.process(input, output, 0, 480), 0f) // backend throws
        assertFalse(adapter.isAvailable)
        assertArrayEquals(input, output, 0f)

        output.fill(-5f)
        assertEquals(-1f, adapter.process(input, output, 0, 480), 0f) // no further calls
        assertEquals(2, backend.calls)
        assertArrayEquals(input, output, 0f)
    }

    @Test
    fun resetAndReleaseDelegateToBackend() {
        val backend = FakeBackend()
        val adapter = Rnnoise48kAdapter(backend, sampleRate = 48_000, initialMix = 1f)
        adapter.reset()
        adapter.release()
        assertEquals(1, backend.resets)
        assertEquals(1, backend.destroys)
    }
}
