package com.ridelink.intercom.audio.dsp

/**
 * Pluggable RNNoise engine boundary. Production uses [RnnoiseProcessor]
 * (JNI/NDK); JVM unit tests inject deterministic fakes without loading native
 * code. Implementations operate on exactly [RnnoiseProcessor.FRAME_SIZE]
 * samples at 48 kHz with normalized float samples in [-1, 1] and return the
 * VAD probability in [0, 1].
 */
interface RnnoiseBackend {
    fun reset()
    fun processFrame(in48k: FloatArray, out48k: FloatArray): Float
    fun destroy()
}

/**
 * Minimal JNI wrapper around vendored xiph/rnnoise v0.2.
 *
 * Usage:
 *   val rnnoise = RnnoiseProcessor.create()   // null when the .so cannot load
 *   rnnoise?.processFrame(in480, out480)       // returns VAD [0..1]
 *   rnnoise?.reset()
 *   rnnoise?.destroy()
 *
 * If lib/<abi>/libridelink_rnnoise.so is missing or native init fails, creation
 * logs a clear warning and returns null so the Kotlin DSP chain can fall back
 * to its energy gate / filter chain without crashing.
 */
class RnnoiseProcessor private constructor() : RnnoiseBackend {
    private var handle: Long = 0L
    private var destroyed: Boolean = false

    /** True while the native DenoiseState is allocated and usable. */
    val isActive: Boolean get() = !destroyed && handle != 0L

    override fun reset() {
        if (!destroyed && handle != 0L) nativeReset(handle)
    }

    override fun processFrame(in48k: FloatArray, out48k: FloatArray): Float {
        if (destroyed || handle == 0L) return 0f
        if (in48k.size < FRAME_SIZE || out48k.size < FRAME_SIZE) return 0f
        return nativeProcess(handle, in48k, out48k).let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        val h = handle
        handle = 0L
        if (h != 0L) nativeDestroy(h)
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeReset(handle: Long)
    private external fun nativeProcess(handle: Long, inArray: FloatArray, outArray: FloatArray): Float

    companion object {
        const val FRAME_SIZE = 480
        const val SAMPLE_RATE = 48_000
        private const val LIBRARY_NAME = "ridelink_rnnoise"
        private const val TAG = "RnnoiseProcessor"

        /** Non-null when System.loadLibrary failed (missing ABI or stripped .so). */
        private val loadFailure: Throwable? = try {
            System.loadLibrary(LIBRARY_NAME)
            null
        } catch (t: Throwable) {
            logWarning("RNNoise JNI library '$LIBRARY_NAME' failed to load; using Kotlin DSP fallback", t)
            t
        }

        val isNativeAvailable: Boolean get() = loadFailure == null

        /** Human-readable reason for fallback, or null when native code loaded. */
        val loadFailureDescription: String?
            get() = loadFailure?.let { "${it.javaClass.simpleName}: ${it.message ?: "no message"}" }

        /** Returns a ready processor, or null when JNI is unavailable. Never throws. */
        fun create(): RnnoiseProcessor? {
            if (loadFailure != null) return null
            return try {
                val processor = RnnoiseProcessor()
                val ptr = processor.nativeCreate()
                if (ptr == 0L) {
                    logWarning("RNNoise nativeCreate returned null; using Kotlin DSP fallback", null)
                    null
                } else {
                    processor.handle = ptr
                    processor
                }
            } catch (t: Throwable) {
                logWarning("RNNoise JNI initialisation failed; using Kotlin DSP fallback", t)
                null
            }
        }

        private fun logWarning(message: String, error: Throwable?) {
            // android.util.Log is unavailable (and unmocked) in plain JVM tests.
            runCatching { android.util.Log.w(TAG, message, error) }
                .onFailure { System.err.println("$TAG: $message${error?.let { " (${it.javaClass.simpleName}: ${it.message})" } ?: ""}") }
        }
    }
}
