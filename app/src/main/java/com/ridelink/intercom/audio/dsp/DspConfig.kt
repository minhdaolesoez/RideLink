package com.ridelink.intercom.audio.dsp

import kotlin.math.pow

/** Sidetone playback for closed IEM / helmet users. */
enum class SidetoneMode(val label: String) {
    OFF("Off"),
    SUBTLE("Subtle"),
}

/**
 * Immutable DSP tuning snapshot. Every stage clamps its inputs defensively,
 * so values coming from sliders or persisted storage can never destabilise
 * the audio thread.
 *
 * The trailing fields default to the neutral legacy chain (RNNoise, bleed
 * guard, presence, horn tamer and leveler disabled). The app's default tuning
 * lives in [DspPreset.SAIGON_PILLION], which enables and tunes those stages.
 */
data class DspConfig(
    val hpfCutoffHz: Float = 100f,
    val gateEnabled: Boolean = true,
    val gateThresholdDb: Float = -45f,
    val gateHysteresisDb: Float = 6f,
    val gateAttackMs: Float = 2f,
    val gateHoldMs: Float = 110f,
    val gateReleaseMs: Float = 120f,
    val gateFloorDb: Float = -80f,
    val compEnabled: Boolean = true,
    val compThresholdDb: Float = -22f,
    val compRatio: Float = 3.5f,
    val compAttackMs: Float = 8f,
    val compReleaseMs: Float = 140f,
    val compMakeupDb: Float = 5f,
    val ceilingDb: Float = -1f,
    val limiterKneeDb: Float = 3f,
    /** Attach Android's hardware NoiseSuppressor to the AudioRecord session. */
    val hardwareNoiseSuppression: Boolean = true,
    val rxLimiterEnabled: Boolean = true,

    // ---- Pillion / Saigon traffic stages -------------------------------
    /** 2 = 12 dB/oct, 4 = 24 dB/oct Butterworth wind / exhaust high-pass. */
    val hpfOrder: Int = 2,
    val rnnoiseEnabled: Boolean = false,
    /** Wet/dry RNNoise blend, 0 = dry, 1 = fully denoised. */
    val rnnoiseMix: Float = 0f,
    /** RNNoise VAD probability at or above which speech hangover is armed. */
    val rnnoiseVadThreshold: Float = 0.45f,
    /** Strict VAD hangover so final consonants are not clipped between words. */
    val vadHangoverMs: Float = 0f,
    /**
     * Same-bike bleed guard: while the partner's audio is active, a local mic
     * below gate threshold + priority margin is closed and ducked by
     * [bleedDuckDb] to stop direct-voice / intercom echo.
     */
    val bleedGuardEnabled: Boolean = false,
    val bleedDuckDb: Float = -8f,
    val bleedPriorityMarginDb: Float = 6f,
    /** Presence lift for intelligibility, centred around 2.4 kHz. */
    val presenceEnabled: Boolean = false,
    val presenceGainDb: Float = 0f,
    val presenceFrequencyHz: Float = 2400f,
    /** Dynamic band attenuator for horn blasts and BT SCO sibilance (2.5–4.5 kHz). */
    val hornTamerEnabled: Boolean = false,
    val hornTamerThresholdDb: Float = -32f,
    val hornTamerMaxReductionDb: Float = 9f,
    val hornTamerFrequencyHz: Float = 3400f,
    /** Slow automatic leveler matching driver (wind) and pillion (shielded) loudness. */
    val levelerEnabled: Boolean = false,
    val levelerTargetDb: Float = -20f,
    val levelerMaxBoostDb: Float = 8f,
    val levelerMaxCutDb: Float = 6f,
    /** Slightly tighter compressor curve while the active route is Bluetooth SCO. */
    val btScoTighten: Boolean = true,
    /** Local mic sidetone; device preference, ignored when matching presets. */
    val sidetone: SidetoneMode = SidetoneMode.OFF,
) {
    /** Returns a copy with every parameter inside its safe operating range. */
    fun sanitized(): DspConfig = copy(
        hpfCutoffHz = hpfCutoffHz.coerceIn(60f, 240f),
        gateThresholdDb = gateThresholdDb.coerceIn(-70f, -15f),
        gateHysteresisDb = gateHysteresisDb.coerceIn(0f, 15f),
        gateAttackMs = gateAttackMs.coerceIn(0.5f, 30f),
        gateHoldMs = gateHoldMs.coerceIn(0f, 500f),
        gateReleaseMs = gateReleaseMs.coerceIn(20f, 800f),
        gateFloorDb = gateFloorDb.coerceIn(-90f, -20f),
        compThresholdDb = compThresholdDb.coerceIn(-60f, 0f),
        compRatio = compRatio.coerceIn(1f, 20f),
        compAttackMs = compAttackMs.coerceIn(0.5f, 100f),
        compReleaseMs = compReleaseMs.coerceIn(20f, 1000f),
        compMakeupDb = compMakeupDb.coerceIn(0f, 24f),
        ceilingDb = ceilingDb.coerceIn(-12f, -0.1f),
        limiterKneeDb = limiterKneeDb.coerceIn(0.5f, 12f),
        hpfOrder = if (hpfOrder >= 4) 4 else 2,
        rnnoiseMix = rnnoiseMix.coerceIn(0f, 1f),
        rnnoiseVadThreshold = rnnoiseVadThreshold.coerceIn(0.05f, 0.95f),
        vadHangoverMs = vadHangoverMs.coerceIn(0f, 400f),
        bleedDuckDb = bleedDuckDb.coerceIn(-12f, -3f),
        bleedPriorityMarginDb = bleedPriorityMarginDb.coerceIn(0f, 18f),
        presenceGainDb = presenceGainDb.coerceIn(0f, 6f),
        presenceFrequencyHz = presenceFrequencyHz.coerceIn(1500f, 3500f),
        hornTamerThresholdDb = hornTamerThresholdDb.coerceIn(-60f, -6f),
        hornTamerMaxReductionDb = hornTamerMaxReductionDb.coerceIn(0f, 18f),
        hornTamerFrequencyHz = hornTamerFrequencyHz.coerceIn(2500f, 4500f),
        levelerTargetDb = levelerTargetDb.coerceIn(-36f, -8f),
        levelerMaxBoostDb = levelerMaxBoostDb.coerceIn(0f, 18f),
        levelerMaxCutDb = levelerMaxCutDb.coerceIn(0f, 18f),
    )

    companion object {
        /** Neutral legacy tuning used by low-level tests; the app defaults to Saigon Pillion. */
        val DEFAULT = DspConfig()
    }
}

/** One-tap starting points for different riding environments. */
enum class DspPreset(
    val label: String,
    val description: String,
    val config: DspConfig,
) {
    SAIGON_PILLION(
        label = "Saigon Pillion",
        description = "Default two-up city tuning: strong RNNoise, 24 dB/oct wind cut at 160 Hz, " +
            "220 ms VAD hangover, same-bike bleed ducking, horn tamer and matched loudness.",
        config = DspConfig(
            hpfCutoffHz = 160f,
            hpfOrder = 4,
            gateThresholdDb = -44f,
            gateHysteresisDb = 6f,
            gateAttackMs = 2f,
            gateHoldMs = 220f,
            gateReleaseMs = 120f,
            gateFloorDb = -80f,
            compThresholdDb = -24f,
            compRatio = 4.5f,
            compAttackMs = 6f,
            compReleaseMs = 120f,
            compMakeupDb = 7f,
            ceilingDb = -1f,
            limiterKneeDb = 2.5f,
            rnnoiseEnabled = true,
            rnnoiseMix = 0.9f,
            rnnoiseVadThreshold = 0.45f,
            vadHangoverMs = 220f,
            bleedGuardEnabled = true,
            bleedDuckDb = -8f,
            bleedPriorityMarginDb = 6f,
            presenceEnabled = true,
            presenceGainDb = 3f,
            presenceFrequencyHz = 2400f,
            hornTamerEnabled = true,
            hornTamerThresholdDb = -32f,
            hornTamerMaxReductionDb = 9f,
            hornTamerFrequencyHz = 3400f,
            levelerEnabled = true,
            levelerTargetDb = -20f,
            levelerMaxBoostDb = 8f,
            levelerMaxCutDb = 6f,
            btScoTighten = true,
        ),
    ),
    OPEN_ROAD(
        label = "Open Road / Highway",
        description = "High-speed wind rejection: 180 Hz 24 dB/oct high-pass, full-strength RNNoise, " +
            "shorter 180 ms hangover and stronger leveling for helmet buffeting.",
        config = DspConfig(
            hpfCutoffHz = 180f,
            hpfOrder = 4,
            gateThresholdDb = -38f,
            gateHysteresisDb = 7f,
            gateAttackMs = 2f,
            gateHoldMs = 180f,
            gateReleaseMs = 100f,
            gateFloorDb = -80f,
            compThresholdDb = -26f,
            compRatio = 5.5f,
            compAttackMs = 4f,
            compReleaseMs = 100f,
            compMakeupDb = 8f,
            ceilingDb = -1f,
            limiterKneeDb = 2.5f,
            rnnoiseEnabled = true,
            rnnoiseMix = 1f,
            rnnoiseVadThreshold = 0.5f,
            vadHangoverMs = 180f,
            bleedGuardEnabled = true,
            bleedDuckDb = -8f,
            bleedPriorityMarginDb = 6f,
            presenceEnabled = true,
            presenceGainDb = 3f,
            presenceFrequencyHz = 2400f,
            hornTamerEnabled = true,
            hornTamerThresholdDb = -30f,
            hornTamerMaxReductionDb = 8f,
            hornTamerFrequencyHz = 3400f,
            levelerEnabled = true,
            levelerTargetDb = -19f,
            levelerMaxBoostDb = 10f,
            levelerMaxCutDb = 6f,
            btScoTighten = true,
        ),
    ),
    BT_SCO_HELMET(
        label = "BT SCO Helmet",
        description = "For QINLIFE Y80 / TimeEar BTE-9 style Bluetooth helmet headsets: extra de-harsh " +
            "around 3.2 kHz, tighter BT SCO dynamics and stronger leveling.",
        config = DspConfig(
            hpfCutoffHz = 170f,
            hpfOrder = 4,
            gateThresholdDb = -42f,
            gateHysteresisDb = 6f,
            gateAttackMs = 2f,
            gateHoldMs = 220f,
            gateReleaseMs = 130f,
            gateFloorDb = -80f,
            compThresholdDb = -26f,
            compRatio = 5f,
            compAttackMs = 5f,
            compReleaseMs = 110f,
            compMakeupDb = 9f,
            ceilingDb = -1f,
            limiterKneeDb = 2.5f,
            rnnoiseEnabled = true,
            rnnoiseMix = 0.85f,
            rnnoiseVadThreshold = 0.45f,
            vadHangoverMs = 240f,
            bleedGuardEnabled = true,
            bleedDuckDb = -8f,
            bleedPriorityMarginDb = 6f,
            presenceEnabled = true,
            presenceGainDb = 3.5f,
            presenceFrequencyHz = 2200f,
            hornTamerEnabled = true,
            hornTamerThresholdDb = -30f,
            hornTamerMaxReductionDb = 10f,
            hornTamerFrequencyHz = 3200f,
            levelerEnabled = true,
            levelerTargetDb = -19f,
            levelerMaxBoostDb = 9f,
            levelerMaxCutDb = 6f,
            btScoTighten = true,
        ),
    ),
    INDOOR_TEST(
        label = "Indoor / Test",
        description = "Bench and living-room checks: gentler 2nd-order HPF at 100 Hz, lighter RNNoise blend, " +
            "bleed guard and horn tamer off.",
        config = DspConfig(
            hpfCutoffHz = 100f,
            hpfOrder = 2,
            gateThresholdDb = -48f,
            gateHysteresisDb = 6f,
            gateAttackMs = 2f,
            gateHoldMs = 200f,
            gateReleaseMs = 140f,
            gateFloorDb = -80f,
            compThresholdDb = -20f,
            compRatio = 2.5f,
            compAttackMs = 12f,
            compReleaseMs = 180f,
            compMakeupDb = 3f,
            ceilingDb = -1f,
            limiterKneeDb = 3f,
            rnnoiseEnabled = true,
            rnnoiseMix = 0.6f,
            rnnoiseVadThreshold = 0.5f,
            vadHangoverMs = 200f,
            bleedGuardEnabled = false,
            bleedDuckDb = -8f,
            bleedPriorityMarginDb = 6f,
            presenceEnabled = true,
            presenceGainDb = 1.5f,
            presenceFrequencyHz = 2400f,
            hornTamerEnabled = false,
            hornTamerThresholdDb = -32f,
            hornTamerMaxReductionDb = 9f,
            hornTamerFrequencyHz = 3400f,
            levelerEnabled = false,
            levelerTargetDb = -20f,
            levelerMaxBoostDb = 8f,
            levelerMaxCutDb = 6f,
            btScoTighten = false,
        ),
    ),
    ;

    companion object {
        /** Returns a preset whose voice tuning matches [config], or null for custom tuning. */
        fun matching(config: DspConfig): DspPreset? {
            val other = config.sanitized()
            return entries.firstOrNull { preset ->
                val tuning = preset.config.sanitized().copy(
                    hardwareNoiseSuppression = other.hardwareNoiseSuppression,
                    rxLimiterEnabled = other.rxLimiterEnabled,
                    sidetone = other.sidetone,
                )
                tuning == other
            }
        }
    }
}

/** Converts dBFS to linear amplitude. */
internal fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)
