package com.ridelink.intercom.service

import android.content.Context
import com.ridelink.intercom.audio.TalkMode
import com.ridelink.intercom.audio.dsp.DspConfig
import com.ridelink.intercom.audio.dsp.DspPreset
import com.ridelink.intercom.audio.dsp.SidetoneMode
import com.ridelink.intercom.transport.TransportMode
import java.util.UUID

/**
 * Small SharedPreferences-backed store for identity and user tuning.
 * Keeps the node UUID stable across restarts so paired peers recognise us.
 *
 * DSP profile versioning: v2 introduces the Saigon Pillion chain (RNNoise,
 * bleed guard, presence, horn tamer, leveler, sidetone). Existing installs are
 * migrated once to [DspPreset.SAIGON_PILLION] while preserving their hardware
 * NS, RX limiter and sidetone preferences.
 */
class PrefsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("ridelink_prefs", Context.MODE_PRIVATE)

    val nodeId: String
        get() {
            prefs.getString(KEY_NODE_ID, null)?.let { return it }
            val generated = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_NODE_ID, generated).apply()
            return generated
        }

    var riderName: String
        get() = prefs.getString(KEY_RIDER_NAME, null)?.takeIf { it.isNotBlank() } ?: "Rider"
        set(value) {
            prefs.edit().putString(KEY_RIDER_NAME, value.trim().take(24)).apply()
        }

    var talkMode: TalkMode
        get() = runCatching {
            TalkMode.valueOf(prefs.getString(KEY_TALK_MODE, TalkMode.VOX.name) ?: TalkMode.VOX.name)
        }.getOrDefault(TalkMode.VOX)
        set(value) = prefs.edit().putString(KEY_TALK_MODE, value.name).apply()

    var cueEnabled: Boolean
        get() = prefs.getBoolean(KEY_CUE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_CUE_ENABLED, value).apply()

    var speakerPreferred: Boolean
        get() = prefs.getBoolean(KEY_SPEAKER_PREFERRED, false)
        set(value) = prefs.edit().putBoolean(KEY_SPEAKER_PREFERRED, value).apply()

    var lastTransport: TransportMode
        get() = runCatching {
            TransportMode.valueOf(prefs.getString(KEY_LAST_TRANSPORT, TransportMode.WIFI_LAN.name) ?: TransportMode.WIFI_LAN.name)
        }.getOrDefault(TransportMode.WIFI_LAN)
        set(value) = prefs.edit().putString(KEY_LAST_TRANSPORT, value.name).apply()

    /** Pillion 1-to-1 is the default; Group Ride is the secondary 3+ rider mode. */
    var sessionMode: SessionMode
        get() = runCatching {
            SessionMode.valueOf(prefs.getString(KEY_SESSION_MODE, SessionMode.PILLION.name) ?: SessionMode.PILLION.name)
        }.getOrDefault(SessionMode.PILLION)
        set(value) = prefs.edit().putString(KEY_SESSION_MODE, value.name).apply()

    /**
     * Pillion mode: one headset tap (HEADSETHOOK / PLAY_PAUSE) toggles mute.
     * When false, media buttons follow the selected talk mode (PTT/latch).
     */
    var pillionMediaToggle: Boolean
        get() = prefs.getBoolean(KEY_PILLION_MEDIA_TOGGLE, true)
        set(value) = prefs.edit().putBoolean(KEY_PILLION_MEDIA_TOGGLE, value).apply()

    fun loadDspConfig(): DspConfig {
        val defaults = DspPreset.SAIGON_PILLION.config

        // One-time migration from the pre-Pillion DSP profile (v1 keys had no version).
        if (prefs.getInt(KEY_DSP_VERSION, 0) < DSP_VERSION) {
            val migrated = defaults.copy(
                hardwareNoiseSuppression = prefs.getBoolean(KEY_HW_NS, defaults.hardwareNoiseSuppression),
                rxLimiterEnabled = prefs.getBoolean(KEY_RX_LIMITER, defaults.rxLimiterEnabled),
                sidetone = readEnum(KEY_SIDETONE, SidetoneMode.OFF),
            ).sanitized()
            saveDspConfig(migrated)
            return migrated
        }

        return DspConfig(
            hpfCutoffHz = prefs.getFloat(KEY_HPF, defaults.hpfCutoffHz),
            gateEnabled = prefs.getBoolean(KEY_GATE_ENABLED, defaults.gateEnabled),
            gateThresholdDb = prefs.getFloat(KEY_GATE_THRESHOLD, defaults.gateThresholdDb),
            gateHysteresisDb = prefs.getFloat(KEY_GATE_HYSTERESIS, defaults.gateHysteresisDb),
            gateAttackMs = prefs.getFloat(KEY_GATE_ATTACK, defaults.gateAttackMs),
            gateHoldMs = prefs.getFloat(KEY_GATE_HOLD, defaults.gateHoldMs),
            gateReleaseMs = prefs.getFloat(KEY_GATE_RELEASE, defaults.gateReleaseMs),
            gateFloorDb = prefs.getFloat(KEY_GATE_FLOOR, defaults.gateFloorDb),
            compEnabled = prefs.getBoolean(KEY_COMP_ENABLED, defaults.compEnabled),
            compThresholdDb = prefs.getFloat(KEY_COMP_THRESHOLD, defaults.compThresholdDb),
            compRatio = prefs.getFloat(KEY_COMP_RATIO, defaults.compRatio),
            compAttackMs = prefs.getFloat(KEY_COMP_ATTACK, defaults.compAttackMs),
            compReleaseMs = prefs.getFloat(KEY_COMP_RELEASE, defaults.compReleaseMs),
            compMakeupDb = prefs.getFloat(KEY_COMP_MAKEUP, defaults.compMakeupDb),
            ceilingDb = prefs.getFloat(KEY_CEILING, defaults.ceilingDb),
            limiterKneeDb = prefs.getFloat(KEY_LIMITER_KNEE, defaults.limiterKneeDb),
            hardwareNoiseSuppression = prefs.getBoolean(KEY_HW_NS, defaults.hardwareNoiseSuppression),
            rxLimiterEnabled = prefs.getBoolean(KEY_RX_LIMITER, defaults.rxLimiterEnabled),
            hpfOrder = prefs.getInt(KEY_HPF_ORDER, defaults.hpfOrder),
            rnnoiseEnabled = prefs.getBoolean(KEY_RNNOISE_ENABLED, defaults.rnnoiseEnabled),
            rnnoiseMix = prefs.getFloat(KEY_RNNOISE_MIX, defaults.rnnoiseMix),
            rnnoiseVadThreshold = prefs.getFloat(KEY_RNNOISE_VAD_THRESHOLD, defaults.rnnoiseVadThreshold),
            vadHangoverMs = prefs.getFloat(KEY_VAD_HANGOVER, defaults.vadHangoverMs),
            bleedGuardEnabled = prefs.getBoolean(KEY_BLEED_ENABLED, defaults.bleedGuardEnabled),
            bleedDuckDb = prefs.getFloat(KEY_BLEED_DUCK_DB, defaults.bleedDuckDb),
            bleedPriorityMarginDb = prefs.getFloat(KEY_BLEED_MARGIN_DB, defaults.bleedPriorityMarginDb),
            presenceEnabled = prefs.getBoolean(KEY_PRESENCE_ENABLED, defaults.presenceEnabled),
            presenceGainDb = prefs.getFloat(KEY_PRESENCE_GAIN_DB, defaults.presenceGainDb),
            presenceFrequencyHz = prefs.getFloat(KEY_PRESENCE_FREQ_HZ, defaults.presenceFrequencyHz),
            hornTamerEnabled = prefs.getBoolean(KEY_TAMER_ENABLED, defaults.hornTamerEnabled),
            hornTamerThresholdDb = prefs.getFloat(KEY_TAMER_THRESHOLD_DB, defaults.hornTamerThresholdDb),
            hornTamerMaxReductionDb = prefs.getFloat(KEY_TAMER_MAX_REDUCTION_DB, defaults.hornTamerMaxReductionDb),
            hornTamerFrequencyHz = prefs.getFloat(KEY_TAMER_FREQ_HZ, defaults.hornTamerFrequencyHz),
            levelerEnabled = prefs.getBoolean(KEY_LEVELER_ENABLED, defaults.levelerEnabled),
            levelerTargetDb = prefs.getFloat(KEY_LEVELER_TARGET_DB, defaults.levelerTargetDb),
            levelerMaxBoostDb = prefs.getFloat(KEY_LEVELER_MAX_BOOST_DB, defaults.levelerMaxBoostDb),
            levelerMaxCutDb = prefs.getFloat(KEY_LEVELER_MAX_CUT_DB, defaults.levelerMaxCutDb),
            btScoTighten = prefs.getBoolean(KEY_BT_SCO_TIGHTEN, defaults.btScoTighten),
            sidetone = readEnum(KEY_SIDETONE, defaults.sidetone),
        ).sanitized()
    }

    fun saveDspConfig(config: DspConfig) {
        val c = config.sanitized()
        prefs.edit()
            .putFloat(KEY_HPF, c.hpfCutoffHz)
            .putBoolean(KEY_GATE_ENABLED, c.gateEnabled)
            .putFloat(KEY_GATE_THRESHOLD, c.gateThresholdDb)
            .putFloat(KEY_GATE_HYSTERESIS, c.gateHysteresisDb)
            .putFloat(KEY_GATE_ATTACK, c.gateAttackMs)
            .putFloat(KEY_GATE_HOLD, c.gateHoldMs)
            .putFloat(KEY_GATE_RELEASE, c.gateReleaseMs)
            .putFloat(KEY_GATE_FLOOR, c.gateFloorDb)
            .putBoolean(KEY_COMP_ENABLED, c.compEnabled)
            .putFloat(KEY_COMP_THRESHOLD, c.compThresholdDb)
            .putFloat(KEY_COMP_RATIO, c.compRatio)
            .putFloat(KEY_COMP_ATTACK, c.compAttackMs)
            .putFloat(KEY_COMP_RELEASE, c.compReleaseMs)
            .putFloat(KEY_COMP_MAKEUP, c.compMakeupDb)
            .putFloat(KEY_CEILING, c.ceilingDb)
            .putFloat(KEY_LIMITER_KNEE, c.limiterKneeDb)
            .putBoolean(KEY_HW_NS, c.hardwareNoiseSuppression)
            .putBoolean(KEY_RX_LIMITER, c.rxLimiterEnabled)
            .putInt(KEY_HPF_ORDER, c.hpfOrder)
            .putBoolean(KEY_RNNOISE_ENABLED, c.rnnoiseEnabled)
            .putFloat(KEY_RNNOISE_MIX, c.rnnoiseMix)
            .putFloat(KEY_RNNOISE_VAD_THRESHOLD, c.rnnoiseVadThreshold)
            .putFloat(KEY_VAD_HANGOVER, c.vadHangoverMs)
            .putBoolean(KEY_BLEED_ENABLED, c.bleedGuardEnabled)
            .putFloat(KEY_BLEED_DUCK_DB, c.bleedDuckDb)
            .putFloat(KEY_BLEED_MARGIN_DB, c.bleedPriorityMarginDb)
            .putBoolean(KEY_PRESENCE_ENABLED, c.presenceEnabled)
            .putFloat(KEY_PRESENCE_GAIN_DB, c.presenceGainDb)
            .putFloat(KEY_PRESENCE_FREQ_HZ, c.presenceFrequencyHz)
            .putBoolean(KEY_TAMER_ENABLED, c.hornTamerEnabled)
            .putFloat(KEY_TAMER_THRESHOLD_DB, c.hornTamerThresholdDb)
            .putFloat(KEY_TAMER_MAX_REDUCTION_DB, c.hornTamerMaxReductionDb)
            .putFloat(KEY_TAMER_FREQ_HZ, c.hornTamerFrequencyHz)
            .putBoolean(KEY_LEVELER_ENABLED, c.levelerEnabled)
            .putFloat(KEY_LEVELER_TARGET_DB, c.levelerTargetDb)
            .putFloat(KEY_LEVELER_MAX_BOOST_DB, c.levelerMaxBoostDb)
            .putFloat(KEY_LEVELER_MAX_CUT_DB, c.levelerMaxCutDb)
            .putBoolean(KEY_BT_SCO_TIGHTEN, c.btScoTighten)
            .putString(KEY_SIDETONE, c.sidetone.name)
            .putInt(KEY_DSP_VERSION, DSP_VERSION)
            .apply()
    }

    private inline fun <reified T : Enum<T>> readEnum(key: String, fallback: T): T {
        val raw = prefs.getString(key, null) ?: return fallback
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
    }

    private companion object {
        const val DSP_VERSION = 2

        const val KEY_NODE_ID = "node_id"
        const val KEY_RIDER_NAME = "rider_name"
        const val KEY_TALK_MODE = "talk_mode"
        const val KEY_CUE_ENABLED = "cue_enabled"
        const val KEY_SPEAKER_PREFERRED = "speaker_preferred"
        const val KEY_LAST_TRANSPORT = "last_transport"
        const val KEY_SESSION_MODE = "session_mode"
        const val KEY_PILLION_MEDIA_TOGGLE = "pillion_media_toggle"

        const val KEY_DSP_VERSION = "dsp_profile_version"
        const val KEY_HPF = "dsp_hpf"
        const val KEY_GATE_ENABLED = "dsp_gate_enabled"
        const val KEY_GATE_THRESHOLD = "dsp_gate_threshold"
        const val KEY_GATE_HYSTERESIS = "dsp_gate_hysteresis"
        const val KEY_GATE_ATTACK = "dsp_gate_attack"
        const val KEY_GATE_HOLD = "dsp_gate_hold"
        const val KEY_GATE_RELEASE = "dsp_gate_release"
        const val KEY_GATE_FLOOR = "dsp_gate_floor"
        const val KEY_COMP_ENABLED = "dsp_comp_enabled"
        const val KEY_COMP_THRESHOLD = "dsp_comp_threshold"
        const val KEY_COMP_RATIO = "dsp_comp_ratio"
        const val KEY_COMP_ATTACK = "dsp_comp_attack"
        const val KEY_COMP_RELEASE = "dsp_comp_release"
        const val KEY_COMP_MAKEUP = "dsp_comp_makeup"
        const val KEY_CEILING = "dsp_ceiling"
        const val KEY_LIMITER_KNEE = "dsp_limiter_knee"
        const val KEY_HW_NS = "dsp_hw_ns"
        const val KEY_RX_LIMITER = "dsp_rx_limiter"
        const val KEY_HPF_ORDER = "dsp_hpf_order"
        const val KEY_RNNOISE_ENABLED = "dsp_rnnoise_enabled"
        const val KEY_RNNOISE_MIX = "dsp_rnnoise_mix"
        const val KEY_RNNOISE_VAD_THRESHOLD = "dsp_rnnoise_vad_threshold"
        const val KEY_VAD_HANGOVER = "dsp_vad_hangover_ms"
        const val KEY_BLEED_ENABLED = "dsp_bleed_enabled"
        const val KEY_BLEED_DUCK_DB = "dsp_bleed_duck_db"
        const val KEY_BLEED_MARGIN_DB = "dsp_bleed_margin_db"
        const val KEY_PRESENCE_ENABLED = "dsp_presence_enabled"
        const val KEY_PRESENCE_GAIN_DB = "dsp_presence_gain_db"
        const val KEY_PRESENCE_FREQ_HZ = "dsp_presence_freq_hz"
        const val KEY_TAMER_ENABLED = "dsp_tamer_enabled"
        const val KEY_TAMER_THRESHOLD_DB = "dsp_tamer_threshold_db"
        const val KEY_TAMER_MAX_REDUCTION_DB = "dsp_tamer_max_reduction_db"
        const val KEY_TAMER_FREQ_HZ = "dsp_tamer_freq_hz"
        const val KEY_LEVELER_ENABLED = "dsp_leveler_enabled"
        const val KEY_LEVELER_TARGET_DB = "dsp_leveler_target_db"
        const val KEY_LEVELER_MAX_BOOST_DB = "dsp_leveler_max_boost_db"
        const val KEY_LEVELER_MAX_CUT_DB = "dsp_leveler_max_cut_db"
        const val KEY_BT_SCO_TIGHTEN = "dsp_bt_sco_tighten"
        const val KEY_SIDETONE = "dsp_sidetone"
    }
}
