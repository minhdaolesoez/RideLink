package com.ridelink.intercom.audio.dsp

import com.ridelink.intercom.audio.AudioSpec
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Streaming 48 kHz / 480-sample (10 ms) frame adapter for RNNoise.
 *
 * The intercom transport runs 20 ms PCM16 frames at 16 kHz (320 samples), while
 * RNNoise only accepts 480 samples at 48 kHz. This adapter:
 *  - converts normalized float frames from 16/24/48 kHz to 48 kHz using a
 *    stateful cubic-Hermite upsampler,
 *  - feeds a whole number of 480-sample chunks to the RNNoise backend,
 *  - low-pass filters and decimates the wet signal back to the transport rate,
 *  - blends wet/dry according to [mix] and returns the VAD probability from
 *    the backend so the VAD hangover/gate can hold final consonants.
 *
 * All buffers and resampler state are preallocated; [process] never allocates.
 * Frame sizes must produce a whole number of 480-sample RNNoise chunks
 * (e.g. 160/320/480 samples at 16 kHz, 240/480 at 24 kHz, 480/960 at 48 kHz).
 * Unsupported rates or boundary-crossing frame sizes copy dry audio unchanged
 * and return -1, which keeps test harnesses and future codecs safe.
 */
class Rnnoise48kAdapter(
    private val backend: RnnoiseBackend?,
    val sampleRate: Int = AudioSpec.SAMPLE_RATE,
    initialMix: Float = 1f,
) {
    var mix: Float = initialMix.coerceIn(0f, 1f)

    private val factor: Int = when (sampleRate) {
        48_000 -> 1
        24_000 -> 2
        16_000 -> 3
        else -> 0
    }

    private var backendFailed = false

    /** True when this adapter can actually denoise (supported rate + backend). */
    val isAvailable: Boolean get() = backend != null && !backendFailed && factor > 0

    val backendPresent: Boolean get() = backend != null

    // Preallocated max-size buffers. 16 kHz 20 ms = 320 samples; support up to
    // 960 input samples (e.g. 48 kHz 20 ms) to cover all supported rates.
    private val dry = FloatArray(MAX_INPUT_SAMPLES)
    private val up48 = FloatArray(MAX_INPUT_SAMPLES * 3)
    private val wet48 = FloatArray(MAX_INPUT_SAMPLES * 3)
    private val wetOut = FloatArray(MAX_INPUT_SAMPLES)
    private val frameIn = FloatArray(RNNOISE_FRAME)
    private val frameOut = FloatArray(RNNOISE_FRAME)

    // Cubic Hermite history: [x[n-3], x[n-2], x[n-1], x[n]].
    private val hist = DoubleArray(4)
    private val firCoef = DoubleArray(FIR_TAPS)
    private val firHist = DoubleArray(FIR_TAPS)
    private var firPos = 0
    private var decimPhase = 0

    init {
        if (factor > 1) designLowpass(factor)
    }

    /** Clears resampler/filter/RNNoise state, e.g. on a new session or tuning change. */
    fun reset() {
        hist.fill(0.0)
        firHist.fill(0.0)
        firPos = 0
        decimPhase = 0
        if (!backendFailed) runCatching { backend?.reset() }
    }

    /** Releases the native backend; safe to call more than once. */
    fun release() {
        runCatching { backend?.destroy() }
    }

    /**
     * Processes [count] normalized samples from [input] at `offset` into
     * [output] at the same index. [input] and [output] must not alias.
     *
     * @return averaged VAD probability in [0, 1], or -1 when RNNoise was
     * skipped (no backend, unsupported size, or backend failure). On skip,
     * [output] receives a sanitized copy of the dry input.
     */
    fun process(input: FloatArray, output: FloatArray, offset: Int, count: Int): Float {
        if (count <= 0 || offset < 0 || offset + count > input.size || offset + count > output.size) {
            return -1f
        }
        if (!isAvailable || count > MAX_INPUT_SAMPLES) {
            copyDry(input, output, offset, count)
            return -1f
        }
        val f = factor
        val upLen = count * f
        if (upLen % RNNOISE_FRAME != 0) {
            copyDry(input, output, offset, count)
            return -1f
        }

        for (i in 0 until count) {
            val v = input[offset + i]
            dry[i] = if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
        }

        if (f == 1) {
            System.arraycopy(dry, 0, up48, 0, count)
        } else {
            upsample(dry, count, f, up48)
        }

        val chunks = upLen / RNNOISE_FRAME
        var vadSum = 0f
        val b = backend ?: run {
            copyDry(input, output, offset, count)
            return -1f
        }
        try {
            for (c in 0 until chunks) {
                val base = c * RNNOISE_FRAME
                System.arraycopy(up48, base, frameIn, 0, RNNOISE_FRAME)
                val vad = b.processFrame(frameIn, frameOut)
                if (vad.isFinite()) vadSum += vad.coerceIn(0f, 1f)
                for (i in 0 until RNNOISE_FRAME) {
                    val w = frameOut[i]
                    wet48[base + i] = if (w.isFinite()) w.coerceIn(-1f, 1f) else 0f
                }
            }
        } catch (_: Throwable) {
            // A broken native/fake backend degrades to the Kotlin chain.
            backendFailed = true
            copyDry(input, output, offset, count)
            return -1f
        }

        if (f == 1) {
            System.arraycopy(wet48, 0, wetOut, 0, count)
        } else {
            downsample(wet48, upLen, count, f)
        }

        val wetMix = mix.coerceIn(0f, 1f)
        val dryMix = 1f - wetMix
        for (i in 0 until count) {
            val d = dry[i]
            val w = wetOut[i]
            val y = if (w.isFinite()) d * dryMix + w * wetMix else d
            output[offset + i] = if (y.isFinite()) y.coerceIn(-1f, 1f) else 0f
        }
        return if (chunks > 0 && vadSum.isFinite()) (vadSum / chunks).coerceIn(0f, 1f) else 0f
    }

    private fun copyDry(input: FloatArray, output: FloatArray, offset: Int, count: Int) {
        for (i in 0 until count) {
            val v = input[offset + i]
            output[offset + i] = if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
        }
    }

    private fun upsample(input: FloatArray, count: Int, factor: Int, out: FloatArray) {
        var o = 0
        for (i in 0 until count) {
            val x = input[i].toDouble()
            hist[0] = hist[1]
            hist[1] = hist[2]
            hist[2] = hist[3]
            hist[3] = x
            // Emit the interval between hist[1] and hist[2]; the two-sample
            // look-ahead needs no future samples and stays continuous across
            // frame boundaries via hist[].
            for (p in 0 until factor) {
                val t = p.toDouble() / factor
                val y = hermite(hist[0], hist[1], hist[2], hist[3], t)
                out[o++] = if (y.isFinite()) y.toFloat() else 0f
            }
        }
    }

    private fun downsample(wet: FloatArray, wetLen: Int, count: Int, factor: Int) {
        var o = 0
        for (k in 0 until wetLen) {
            firHist[firPos] = wet[k].toDouble()
            firPos = (firPos + 1) % FIR_TAPS
            if (decimPhase == 0) {
                var acc = 0.0
                var idx = firPos // oldest sample in the circular history
                for (j in 0 until FIR_TAPS) {
                    acc += firHist[idx] * firCoef[j]
                    idx = (idx + 1) % FIR_TAPS
                }
                if (o < count) {
                    wetOut[o++] = if (acc.isFinite()) acc.toFloat() else 0f
                }
            }
            decimPhase++
            if (decimPhase == factor) decimPhase = 0
        }
        while (o < count) wetOut[o++] = 0f
    }

    private fun designLowpass(factor: Int) {
        val cutoff = 0.45 / factor.toDouble()
        var sum = 0.0
        val mid = FIR_TAPS / 2
        for (n in 0 until FIR_TAPS) {
            val m = n - mid
            val sinc = if (m == 0) {
                2.0 * cutoff
            } else {
                sin(2.0 * PI * cutoff * m) / (PI * m)
            }
            val window = 0.42 - 0.5 * cos(2.0 * PI * n / (FIR_TAPS - 1)) +
                0.08 * cos(4.0 * PI * n / (FIR_TAPS - 1))
            val c = sinc * window
            firCoef[n] = c
            sum += c
        }
        if (sum != 0.0) {
            for (n in 0 until FIR_TAPS) firCoef[n] /= sum
        }
    }

    private fun hermite(y0: Double, y1: Double, y2: Double, y3: Double, t: Double): Double {
        val c0 = y1
        val c1 = 0.5 * (y2 - y0)
        val c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3
        val c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2)
        return ((c3 * t + c2) * t + c1) * t + c0
    }

    companion object {
        const val RNNOISE_FRAME = RnnoiseProcessor.FRAME_SIZE
        const val MAX_INPUT_SAMPLES = 960
        private const val FIR_TAPS = 13
    }
}
