package com.ridelink.intercom.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ridelink.intercom.audio.AudioMetrics
import com.ridelink.intercom.audio.dsp.DspConfig
import com.ridelink.intercom.audio.dsp.DspPreset
import com.ridelink.intercom.audio.dsp.RnnoiseProcessor
import com.ridelink.intercom.audio.dsp.SidetoneMode
import com.ridelink.intercom.service.IntercomUiState
import com.ridelink.intercom.ui.components.SectionLabel
import com.ridelink.intercom.ui.components.StatusChip
import com.ridelink.intercom.ui.components.meterSliderColors
import com.ridelink.intercom.ui.theme.RideLinkPalette
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DspSettingsSheet(
    state: IntercomUiState,
    metrics: AudioMetrics,
    viewModel: IntercomViewModel,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val config = state.dspConfig
    val update: (DspConfig) -> Unit = { viewModel.setDspConfig(it) }
    val nativeLoaded = remember { RnnoiseProcessor.isNativeAvailable }
    val rnnoiseBadge: String? = when {
        !config.rnnoiseEnabled -> null
        state.isActive && metrics.rnnoiseActive -> "Active"
        state.isActive && !metrics.rnnoiseAvailable -> "Fallback"
        !nativeLoaded -> "Fallback"
        else -> "Native"
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = RideLinkPalette.Panel,
        contentColor = RideLinkPalette.TextPrimary,
        scrimColor = Color.Black.copy(alpha = 0.62f),
        dragHandle = { BottomSheetDefaults.DragHandle(color = RideLinkPalette.Stroke) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // ---------------------------------------------------------- header
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Voice DSP", style = MaterialTheme.typography.headlineMedium, color = RideLinkPalette.TextPrimary)
                    Text(
                        "Saigon Pillion chain: RNNoise, steep wind HPF, bleed guard and horn tamer. Changes apply live.",
                        style = MaterialTheme.typography.bodySmall,
                        color = RideLinkPalette.TextSecondary,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close settings", tint = RideLinkPalette.TextPrimary)
                }
            }

            // ---------------------------------------------------------- presets
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("Presets")
                DspPreset.entries.chunked(2).forEach { rowPresets ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        rowPresets.forEach { preset ->
                            PresetPill(
                                preset = preset,
                                selected = state.activePreset == preset,
                                onClick = { viewModel.applyPreset(preset) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (rowPresets.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                Text(
                    text = state.activePreset?.description ?: "Custom tuning — adjust the sliders below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = RideLinkPalette.TextSecondary,
                )
            }

            // --------------------------------------- HPF · RNNoise · VAD
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionLabel("Wind filter · RNNoise · VAD")
                TuningSlider(
                    label = "High-pass filter (wind / exhaust)",
                    valueText = formatSignedHz(config.hpfCutoffHz),
                    value = config.hpfCutoffHz,
                    range = 60f..240f,
                    onChange = { update(config.copy(hpfCutoffHz = it.roundToInt().toFloat())) },
                )
                ToggleRow(
                    title = "24 dB/oct steep slope (4th order)",
                    subtitle = "Cascaded Butterworth biquads cut helmet buffeting and exhaust drone harder. Off = 12 dB/oct (2nd order).",
                    checked = config.hpfOrder >= 4,
                    onChange = { update(config.copy(hpfOrder = if (it) 4 else 2)) },
                )
                ToggleRow(
                    title = "RNNoise noise suppression",
                    subtitle = when {
                        !nativeLoaded || (state.isActive && !metrics.rnnoiseAvailable) ->
                            "JNI library unavailable — fallback to the Kotlin HPF + energy gate + dynamics chain."

                        state.isActive && metrics.rnnoiseActive ->
                            "Active: 48 kHz / 480-sample RNNoise v0.2 (JNI/NDK, NEON). VAD ${formatVad(metrics.vadScore)}."

                        else -> "48 kHz / 480-sample RNNoise v0.2 via JNI/NDK (NEON), blended wet/dry before the gate."
                    },
                    checked = config.rnnoiseEnabled,
                    onChange = { update(config.copy(rnnoiseEnabled = it)) },
                    badge = rnnoiseBadge,
                    badgeOk = rnnoiseBadge == "Active" || rnnoiseBadge == "Native",
                )
                TuningSlider(
                    label = "RNNoise strength (wet/dry)",
                    valueText = "${(config.rnnoiseMix * 100f).roundToInt()}%",
                    value = config.rnnoiseMix,
                    range = 0f..1f,
                    onChange = { update(config.copy(rnnoiseMix = (it * 20f).roundToInt() / 20f)) },
                )
                TuningSlider(
                    label = "VAD threshold",
                    valueText = String.format(Locale.US, "%.2f", config.rnnoiseVadThreshold),
                    value = config.rnnoiseVadThreshold,
                    range = 0.2f..0.8f,
                    onChange = { update(config.copy(rnnoiseVadThreshold = (it * 20f).roundToInt() / 20f)) },
                )
                TuningSlider(
                    label = "VAD hangover",
                    valueText = "${config.vadHangoverMs.roundToInt()} ms",
                    value = config.vadHangoverMs,
                    range = 180f..280f,
                    onChange = { update(config.copy(vadHangoverMs = ((it / 10f).roundToInt() * 10).toFloat())) },
                )
                Text(
                    "Hangover holds the gate after RNNoise VAD drops so Vietnamese tones and final consonants are not clipped; 180–280 ms closes cleanly between sentences.",
                    style = MaterialTheme.typography.bodySmall,
                    color = RideLinkPalette.TextMuted,
                )
                ToggleRow(
                    title = "Hardware noise suppression",
                    subtitle = when {
                        !state.isActive -> "Attached to the VOICE_COMMUNICATION capture session when a session starts."
                        metrics.hardwareNsAvailable -> "Android NoiseSuppressor is attached to the capture session."
                        else -> "Not available on this device — RNNoise / the gate still remove idle hiss."
                    },
                    checked = config.hardwareNoiseSuppression,
                    onChange = { update(config.copy(hardwareNoiseSuppression = it)) },
                    badge = if (state.isActive) {
                        if (metrics.hardwareNsAvailable) "Available" else "Unavailable"
                    } else {
                        null
                    },
                )
            }

            // ---------------------------------------------- gate · compressor
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionLabel("Gate · compressor")
                ToggleRow(
                    title = "Noise gate / VAD",
                    subtitle = "Required for hands-free VOX. PTT and Latch bypass the gate while held.",
                    checked = config.gateEnabled,
                    onChange = { update(config.copy(gateEnabled = it)) },
                )
                TuningSlider(
                    label = "Gate threshold",
                    valueText = String.format(Locale.US, "%.0f dBFS", config.gateThresholdDb),
                    value = config.gateThresholdDb,
                    range = -70f..-15f,
                    onChange = { update(config.copy(gateThresholdDb = it.roundToInt().toFloat())) },
                )
                TuningSlider(
                    label = "Gate hold (fallback when RNNoise is off)",
                    valueText = "${config.gateHoldMs.roundToInt()} ms",
                    value = config.gateHoldMs,
                    range = 0f..500f,
                    onChange = { update(config.copy(gateHoldMs = ((it / 5f).roundToInt() * 5).toFloat())) },
                )
                TuningSlider(
                    label = "Gate release",
                    valueText = "${config.gateReleaseMs.roundToInt()} ms",
                    value = config.gateReleaseMs,
                    range = 20f..500f,
                    onChange = { update(config.copy(gateReleaseMs = ((it / 5f).roundToInt() * 5).toFloat())) },
                )
                ToggleRow(
                    title = "Compressor",
                    subtitle = "Keeps whispers and shouts at a consistent, intelligible level.",
                    checked = config.compEnabled,
                    onChange = { update(config.copy(compEnabled = it)) },
                )
                TuningSlider(
                    label = "Threshold",
                    valueText = String.format(Locale.US, "%.1f dBFS", config.compThresholdDb),
                    value = config.compThresholdDb,
                    range = -60f..0f,
                    onChange = { update(config.copy(compThresholdDb = ((it * 2f).roundToInt() / 2f))) },
                )
                TuningSlider(
                    label = "Ratio",
                    valueText = String.format(Locale.US, "%.1f : 1", config.compRatio),
                    value = config.compRatio,
                    range = 1f..10f,
                    onChange = { update(config.copy(compRatio = ((it * 10f).roundToInt() / 10f))) },
                )
                TuningSlider(
                    label = "Make-up gain",
                    valueText = String.format(Locale.US, "+%.1f dB", config.compMakeupDb),
                    value = config.compMakeupDb,
                    range = 0f..18f,
                    onChange = { update(config.copy(compMakeupDb = ((it * 2f).roundToInt() / 2f))) },
                )
                ToggleRow(
                    title = "Tighten dynamics on BT SCO",
                    subtitle = "When classic Bluetooth SCO is the active route: threshold -2.5 dB, ratio x1.25, +1 dB make-up.",
                    checked = config.btScoTighten,
                    onChange = { update(config.copy(btScoTighten = it)) },
                    badge = when {
                        state.isActive && metrics.btScoTuningActive -> "BT SCO active"
                        state.isActive && state.audioRoute.isBtSco -> "BT SCO"
                        else -> null
                    },
                )
            }

            // ------------------------------------------------ bleed guard
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionLabel("Same-bike bleed guard")
                ToggleRow(
                    title = "Half-duplex bleed guard",
                    subtitle = "While your partner's audio is playing, a local mic below gate threshold + margin is closed and ducked, preventing direct-voice vs intercom echo. A louder local voice (or PTT) overrides immediately.",
                    checked = config.bleedGuardEnabled,
                    onChange = { update(config.copy(bleedGuardEnabled = it)) },
                    badge = if (state.isActive && metrics.bleedDucking) "Ducking" else null,
                    badgeOk = false,
                )
                TuningSlider(
                    label = "Idle-mic duck depth",
                    valueText = formatSignedDb(config.bleedDuckDb),
                    value = config.bleedDuckDb,
                    range = -12f..-3f,
                    onChange = { update(config.copy(bleedDuckDb = ((it * 2f).roundToInt() / 2f))) },
                )
                TuningSlider(
                    label = "Near-field override margin",
                    valueText = "+${config.bleedPriorityMarginDb.roundToInt()} dB above gate",
                    value = config.bleedPriorityMarginDb,
                    range = 0f..18f,
                    onChange = { update(config.copy(bleedPriorityMarginDb = it.roundToInt().toFloat())) },
                )
            }

            // --------------------------------- presence · horn tamer · leveler
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionLabel("Presence · horn tamer · leveler")
                ToggleRow(
                    title = "Presence boost",
                    subtitle = "Peaking EQ lift for speech intelligibility (about 2.2–2.4 kHz).",
                    checked = config.presenceEnabled,
                    onChange = { update(config.copy(presenceEnabled = it)) },
                    badge = if (state.isActive && config.presenceEnabled) formatSignedDb(config.presenceGainDb) else null,
                    badgeOk = true,
                )
                TuningSlider(
                    label = "Presence gain",
                    valueText = formatSignedDb(config.presenceGainDb),
                    value = config.presenceGainDb,
                    range = 0f..6f,
                    onChange = { update(config.copy(presenceGainDb = ((it * 2f).roundToInt() / 2f))) },
                )
                TuningSlider(
                    label = "Presence frequency",
                    valueText = formatSignedHz(config.presenceFrequencyHz),
                    value = config.presenceFrequencyHz,
                    range = 1500f..3500f,
                    onChange = { update(config.copy(presenceFrequencyHz = ((it / 50f).roundToInt() * 50).toFloat())) },
                )
                ToggleRow(
                    title = "Horn / harshness tamer (2.5–4.5 kHz)",
                    subtitle = "Dynamic band attenuator that turns down horn blasts and BT SCO sibilance without dulling low voice fundamentals.",
                    checked = config.hornTamerEnabled,
                    onChange = { update(config.copy(hornTamerEnabled = it)) },
                    badge = when {
                        !config.hornTamerEnabled || !state.isActive -> null
                        metrics.hornTamerReductionDb < -0.3f -> formatReduction(metrics.hornTamerReductionDb)
                        else -> "Ready"
                    },
                    badgeOk = state.isActive && metrics.hornTamerReductionDb >= -0.3f,
                )
                TuningSlider(
                    label = "Tamer threshold",
                    valueText = String.format(Locale.US, "%.1f dBFS", config.hornTamerThresholdDb),
                    value = config.hornTamerThresholdDb,
                    range = -50f..-10f,
                    onChange = { update(config.copy(hornTamerThresholdDb = ((it * 2f).roundToInt() / 2f))) },
                )
                TuningSlider(
                    label = "Tamer max reduction",
                    valueText = String.format(Locale.US, "-%.1f dB", config.hornTamerMaxReductionDb),
                    value = config.hornTamerMaxReductionDb,
                    range = 0f..15f,
                    onChange = { update(config.copy(hornTamerMaxReductionDb = ((it * 2f).roundToInt() / 2f))) },
                )
                TuningSlider(
                    label = "Tamer frequency",
                    valueText = formatSignedHz(config.hornTamerFrequencyHz),
                    value = config.hornTamerFrequencyHz,
                    range = 2500f..4500f,
                    onChange = { update(config.copy(hornTamerFrequencyHz = ((it / 50f).roundToInt() * 50).toFloat())) },
                )
                ToggleRow(
                    title = "Auto leveler",
                    subtitle = "Slow gain matching so the driver (facing wind) and pillion (shielded) land at the same perceived loudness. Bounded boost/cut; relaxes to 0 dB when the gate is closed.",
                    checked = config.levelerEnabled,
                    onChange = { update(config.copy(levelerEnabled = it)) },
                    badge = if (state.isActive && config.levelerEnabled) formatSignedDb(metrics.levelerGainDb) else null,
                    badgeOk = true,
                )
                TuningSlider(
                    label = "Leveler target",
                    valueText = String.format(Locale.US, "%.1f dBFS", config.levelerTargetDb),
                    value = config.levelerTargetDb,
                    range = -32f..-12f,
                    onChange = { update(config.copy(levelerTargetDb = ((it * 2f).roundToInt() / 2f))) },
                )
                TuningSlider(
                    label = "Leveler max boost",
                    valueText = String.format(Locale.US, "+%.0f dB", config.levelerMaxBoostDb),
                    value = config.levelerMaxBoostDb,
                    range = 0f..18f,
                    onChange = { update(config.copy(levelerMaxBoostDb = it.roundToInt().toFloat())) },
                )
                TuningSlider(
                    label = "Leveler max cut",
                    valueText = String.format(Locale.US, "-%.0f dB", config.levelerMaxCutDb),
                    value = config.levelerMaxCutDb,
                    range = 0f..18f,
                    onChange = { update(config.copy(levelerMaxCutDb = it.roundToInt().toFloat())) },
                )
            }

            // -------------------------------------------------------- sidetone
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionLabel("Sidetone")
                ToggleRow(
                    title = "Subtle sidetone",
                    subtitle = "Hear your processed voice quietly (-24 dB) in closed IEMs or a helmet headset so you do not shout over traffic. Automatically skipped when output is on the speakerphone.",
                    checked = config.sidetone == SidetoneMode.SUBTLE,
                    onChange = {
                        update(config.copy(sidetone = if (it) SidetoneMode.SUBTLE else SidetoneMode.OFF))
                    },
                    badge = config.sidetone.label,
                    badgeOk = config.sidetone == SidetoneMode.SUBTLE,
                )
            }

            // ------------------------------------------------- brickwall limiter
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionLabel("Brickwall limiter")
                TuningSlider(
                    label = "Ceiling (TX + RX)",
                    valueText = String.format(Locale.US, "%.1f dBFS", config.ceilingDb),
                    value = config.ceilingDb,
                    range = -6f..-0.2f,
                    onChange = { update(config.copy(ceilingDb = ((it * 10f).roundToInt() / 10f))) },
                )
                ToggleRow(
                    title = "RX bus limiter",
                    subtitle = "Soft-knee tanh limiter + hard clamp on the mixed playback bus.",
                    checked = config.rxLimiterEnabled,
                    onChange = { update(config.copy(rxLimiterEnabled = it)) },
                )
                TextButton(
                    onClick = {
                        update(
                            DspPreset.SAIGON_PILLION.config.copy(
                                hardwareNoiseSuppression = config.hardwareNoiseSuppression,
                                rxLimiterEnabled = config.rxLimiterEnabled,
                                sidetone = config.sidetone,
                            ),
                        )
                    },
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Reset tuning to Saigon Pillion", color = RideLinkPalette.Accent)
                }
            }

            // -------------------------------------------------------- session
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionLabel("Session & rider")
                ToggleRow(
                    title = "Pillion headset tap toggles mute",
                    subtitle = "In Pillion 1-to-1, one HEADSETHOOK / PLAY_PAUSE tap mutes or unmutes regardless of talk mode. Off = the media key follows PTT / Latch / VOX.",
                    checked = state.pillionMediaToggle,
                    onChange = viewModel::setPillionMediaToggle,
                )
                RiderNameField(state = state, onSave = viewModel::setRiderName)
                ToggleRow(
                    title = "Force speakerphone",
                    subtitle = when {
                        state.isActive && state.audioRoute.isSpeaker ->
                            "Output is on the phone speaker. Hardware AEC is enabled and sidetone is skipped."

                        state.isActive -> "Currently routing to ${state.audioRoute.label}. Turn on to force the speaker."
                        else -> "Off picks the best headset, wired IEM, or USB DAC automatically. On forces the speaker and AEC."
                    },
                    checked = state.speakerPreferred,
                    onChange = viewModel::setSpeakerPreferred,
                )
                ToggleRow(
                    title = "Audio cues",
                    subtitle = "Quiet chimes for rider connect/disconnect and PTT key-down/key-up.",
                    checked = state.cueEnabled,
                    onChange = viewModel::setCueEnabled,
                )
                Text(
                    text = "Rider ID ${state.nodeId.take(8)}… · ${state.mode.label} · ${state.sessionMode.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = RideLinkPalette.TextMuted,
                )
            }
        }
    }
}

@Composable
private fun PresetPill(
    preset: DspPreset,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (selected) RideLinkPalette.Accent.copy(alpha = 0.16f) else RideLinkPalette.PanelHigh)
            .border(
                if (selected) 1.5.dp else 1.dp,
                if (selected) RideLinkPalette.Accent.copy(alpha = 0.8f) else RideLinkPalette.Stroke,
                shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = preset.label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) RideLinkPalette.Accent else RideLinkPalette.TextPrimary,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = if (selected) "ACTIVE" else "PRESET",
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) RideLinkPalette.Accent else RideLinkPalette.TextMuted,
        )
    }
}

@Composable
private fun TuningSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = RideLinkPalette.TextPrimary,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = RideLinkPalette.Accent,
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "$label, $valueText" },
            colors = meterSliderColors(),
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    badge: String? = null,
    badgeOk: Boolean = badge == "Available",
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = RideLinkPalette.TextPrimary,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (badge != null) {
                    Spacer(Modifier.width(8.dp))
                    StatusChip(
                        text = badge,
                        active = checked && badgeOk,
                        color = if (badgeOk) RideLinkPalette.Ok else RideLinkPalette.Warn,
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = RideLinkPalette.TextSecondary)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF1B0C00),
                checkedTrackColor = RideLinkPalette.Accent,
                checkedBorderColor = RideLinkPalette.Accent,
                uncheckedThumbColor = RideLinkPalette.TextMuted,
                uncheckedTrackColor = RideLinkPalette.PanelHigh,
                uncheckedBorderColor = RideLinkPalette.Stroke,
            ),
        )
    }
}

@Composable
private fun RiderNameField(state: IntercomUiState, onSave: (String) -> Unit) {
    val focusManager = LocalFocusManager.current
    var nameInput by remember { mutableStateOf(state.riderName) }
    LaunchedEffect(state.riderName) {
        nameInput = state.riderName
    }
    Column {
        OutlinedTextField(
            value = nameInput,
            onValueChange = { nameInput = it.take(24) },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Rider name") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(
                onDone = {
                    onSave(nameInput)
                    focusManager.clearFocus()
                },
            ),
            trailingIcon = {
                TextButton(
                    onClick = {
                        onSave(nameInput)
                        focusManager.clearFocus()
                    },
                    enabled = nameInput.isNotBlank() && nameInput.trim() != state.riderName,
                ) {
                    Text("Save", color = if (nameInput.isNotBlank()) RideLinkPalette.Accent else RideLinkPalette.TextMuted)
                }
            },
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = RideLinkPalette.TextPrimary,
                unfocusedTextColor = RideLinkPalette.TextPrimary,
                focusedBorderColor = RideLinkPalette.Accent,
                unfocusedBorderColor = RideLinkPalette.Stroke,
                focusedLabelColor = RideLinkPalette.Accent,
                unfocusedLabelColor = RideLinkPalette.TextMuted,
                cursorColor = RideLinkPalette.Accent,
            ),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (state.isActive) {
                "Peers see a new name after the session is restarted."
            } else {
                "Shown to other riders when they discover you."
            },
            style = MaterialTheme.typography.bodySmall,
            color = RideLinkPalette.TextMuted,
        )
    }
}
