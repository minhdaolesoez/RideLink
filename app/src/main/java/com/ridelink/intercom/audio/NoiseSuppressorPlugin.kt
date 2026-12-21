package com.ridelink.intercom.audio

/**
 * Optional in-chain software noise suppressor hook.
 *
 * Android's hardware [android.media.audiofx.NoiseSuppressor] attaches to the
 * AudioRecord session and runs before [com.ridelink.intercom.audio.dsp.AudioProcessorChain]
 * ever sees a sample, so it is not implemented through this interface.
 * This hook exists so a native RNNoise / WebRTC NS library can be dropped in
 * later (JNI wrapper implementing this interface) without touching the rest
 * of the TX pipeline.
 */
interface NoiseSuppressorPlugin {
    val name: String

    /** Processes PCM16 in place. Must not allocate per frame. */
    fun process(frame: ShortArray, offset: Int, count: Int)

    fun reset()
}

/** Default plugin; hardware NoiseSuppressor (if available) does the work. */
object PassThroughNoiseSuppressor : NoiseSuppressorPlugin {
    override val name: String = "Pass-through (hardware NS handles suppression)"

    override fun process(frame: ShortArray, offset: Int, count: Int) = Unit

    override fun reset() = Unit
}
