package com.ridelink.intercom.audio

/** User-selectable talk behavior. */
enum class TalkMode(val label: String, val hint: String) {
    VOX("Open Mic", "Hands-free: transmits automatically when your voice opens the gate."),
    PTT("Push-to-Talk", "Hold the big button, a hardware volume key, or a headset media key to talk."),
    LATCH("Latch", "Tap once to open the mic, tap again to close it."),
}

/** Snapshot of microphone intent shared between UI/controller and audio threads. */
data class MicControl(
    val talkMode: TalkMode = TalkMode.VOX,
    val pttPressed: Boolean = false,
    val latchOn: Boolean = false,
    val micMuted: Boolean = false,
)

/** Live audio telemetry rendered at ~25 Hz by the UI. */
data class AudioMetrics(
    val inputDb: Float = -120f,
    val outputDb: Float = -120f,
    val gateOpen: Boolean = false,
    val gateGainDb: Float = 0f,
    val compressorReductionDb: Float = 0f,
    val txLimiterReductionDb: Float = 0f,
    val rxLimiterReductionDb: Float = 0f,
    val talking: Boolean = false,
    val micMuted: Boolean = false,
    val activeRxPeers: Int = 0,
    val jitterDelayMs: Int = 0,
    val underruns: Long = 0L,
    val hardwareAecAvailable: Boolean = false,
    val hardwareNsAvailable: Boolean = false,
    // Pillion / Saigon DSP telemetry
    val vadScore: Float = 0f,
    val rnnoiseActive: Boolean = false,
    val rnnoiseAvailable: Boolean = false,
    val bleedDucking: Boolean = false,
    val bleedDuckReductionDb: Float = 0f,
    val hornTamerReductionDb: Float = 0f,
    val levelerGainDb: Float = 0f,
    val btScoTuningActive: Boolean = false,
)

/** Audio routing snapshot for the UI status chip and telemetry. */
data class AudioRouteState(
    val label: String = "No route",
    val isSpeaker: Boolean = true,
    val isBluetooth: Boolean = false,
    /** True only for classic Bluetooth SCO (HFP helmet headsets), not LE Audio. */
    val isBtSco: Boolean = false,
)
