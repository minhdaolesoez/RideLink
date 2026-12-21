package com.ridelink.intercom.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridelink.intercom.R
import com.ridelink.intercom.audio.AudioMetrics
import com.ridelink.intercom.audio.TalkMode
import com.ridelink.intercom.service.BluetoothRole
import com.ridelink.intercom.service.IntercomUiState
import com.ridelink.intercom.service.PeerUiState
import com.ridelink.intercom.service.SessionMode
import com.ridelink.intercom.service.SessionStatus
import com.ridelink.intercom.transport.BondedDevice
import com.ridelink.intercom.transport.TransportMode
import com.ridelink.intercom.ui.components.LevelMeter
import com.ridelink.intercom.ui.components.ModePill
import com.ridelink.intercom.ui.components.PanelCard
import com.ridelink.intercom.ui.components.SectionLabel
import com.ridelink.intercom.ui.components.StatusChip
import com.ridelink.intercom.ui.components.meterSliderColors
import com.ridelink.intercom.ui.theme.RideLinkPalette
import kotlin.math.roundToInt

@Composable
fun MainScreen(viewModel: IntercomViewModel) {
    val state by viewModel.uiState.collectAsState()
    val metrics by viewModel.metrics.collectAsState()
    var showSettings by rememberSaveable { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(RideLinkPalette.Background),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            RideLinkTopBar(state = state, onOpenSettings = { showSettings = true })
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                SessionHeroCard(
                    state = state,
                    onStart = { viewModel.startSession(state.mode) },
                    onStop = { viewModel.stopSession() },
                    onToggleMute = { viewModel.setMicMuted(!state.micMuted) },
                )

                if (state.status == SessionStatus.IDLE) {
                    SessionModeSelector(state = state, onSelect = viewModel::setSessionMode)
                    TransportSelector(state = state, onSelect = viewModel::setTransportMode)
                }

                if (state.status != SessionStatus.IDLE) {
                    LiveAudioCard(state = state, metrics = metrics)
                }

                TalkCard(state = state, metrics = metrics, viewModel = viewModel)

                if (state.status != SessionStatus.IDLE) {
                    PeersSection(state = state, viewModel = viewModel)
                }

                Spacer(Modifier.height(20.dp))
            }
        }
    }

    if (showSettings) {
        DspSettingsSheet(
            state = state,
            metrics = metrics,
            viewModel = viewModel,
            onDismiss = { showSettings = false },
        )
    }
}

@Composable
private fun RideLinkTopBar(state: IntercomUiState, onOpenSettings: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(RideLinkPalette.PanelHigh)
                .border(1.dp, RideLinkPalette.Stroke, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_launcher_foreground),
                contentDescription = null,
                modifier = Modifier.size(36.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "RIDELINK",
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.Black,
                    letterSpacing = 1.4.sp,
                ),
                color = RideLinkPalette.TextPrimary,
            )
            Text(
                text = "${state.mode.shortLabel} · ${state.riderName}",
                style = MaterialTheme.typography.labelSmall,
                color = RideLinkPalette.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onOpenSettings) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = "Voice DSP and settings",
                tint = RideLinkPalette.TextPrimary,
            )
        }
    }
}

@Composable
private fun SessionHeroCard(
    state: IntercomUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onToggleMute: () -> Unit,
) {
    val statusColor = when (state.status) {
        SessionStatus.IDLE -> RideLinkPalette.TextMuted
        SessionStatus.STARTING, SessionStatus.STOPPING -> RideLinkPalette.Accent
        SessionStatus.RUNNING -> RideLinkPalette.Ok
    }
    val statusLabel = when (state.status) {
        SessionStatus.IDLE -> "Standby"
        SessionStatus.STARTING -> "Starting"
        SessionStatus.RUNNING -> if (state.relayHost) "Relay live" else "On air"
        SessionStatus.STOPPING -> "Stopping"
    }
    val title = when (state.status) {
        SessionStatus.IDLE -> "Ready to ride"
        SessionStatus.STARTING -> "Building the link…"
        SessionStatus.RUNNING -> if (state.relayHost) "Hotspot relay live" else "Intercom live"
        SessionStatus.STOPPING -> "Ending session…"
    }

    PanelCard(accent = if (state.status == SessionStatus.RUNNING) RideLinkPalette.Ok.copy(alpha = 0.35f) else null) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                SectionLabel("Session")
                Spacer(Modifier.height(6.dp))
                Text(title, style = MaterialTheme.typography.headlineMedium, color = RideLinkPalette.TextPrimary)
            }
            Spacer(Modifier.width(10.dp))
            StatusChip(text = statusLabel, active = state.status != SessionStatus.IDLE, color = statusColor)
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = state.statusMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = RideLinkPalette.TextSecondary,
        )

        if (state.lastError != null && state.status == SessionStatus.IDLE) {
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(RideLinkPalette.Danger.copy(alpha = 0.10f))
                    .border(1.dp, RideLinkPalette.Danger.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = RideLinkPalette.Danger,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = state.lastError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFFD5D5),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusChip(
                text = state.mode.label,
                active = true,
                color = RideLinkPalette.Accent,
                icon = state.mode.icon(),
            )
            StatusChip(
                text = state.sessionMode.label,
                active = true,
                color = if (state.isPillion) RideLinkPalette.Ok else RideLinkPalette.Info,
                icon = if (state.isPillion) Icons.Rounded.Mic else Icons.Rounded.Groups,
            )
            if (state.relayHost) {
                StatusChip(text = "Relay host", active = true, color = RideLinkPalette.Info, icon = Icons.Rounded.WifiTethering)
            }
            StatusChip(
                text = if (state.peers.isEmpty()) "No riders" else "${state.peers.size} ${if (state.peers.size == 1) "rider" else "riders"}",
                active = state.peers.isNotEmpty(),
                color = RideLinkPalette.Ok,
                icon = Icons.Rounded.Groups,
            )
            if (state.isActive) {
                StatusChip(
                    text = state.audioRoute.label,
                    active = true,
                    color = if (state.audioRoute.isBluetooth) RideLinkPalette.Info else RideLinkPalette.Accent,
                    icon = if (state.audioRoute.isBluetooth) Icons.Rounded.Headphones else Icons.Rounded.Speaker,
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        when (state.status) {
            SessionStatus.IDLE -> Button(
                onClick = onStart,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = RideLinkPalette.Accent,
                    contentColor = Color(0xFF1B0C00),
                ),
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Start Intercom · ${state.mode.label}", style = MaterialTheme.typography.labelLarge)
            }

            SessionStatus.STARTING -> Button(
                onClick = {},
                enabled = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    disabledContainerColor = RideLinkPalette.PanelHigh,
                    disabledContentColor = RideLinkPalette.Accent,
                ),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    color = RideLinkPalette.Accent,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(10.dp))
                Text("Starting ${state.mode.label}…", style = MaterialTheme.typography.labelLarge)
            }

            SessionStatus.RUNNING -> Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Big glove-friendly single-tap Mute / Unmute, always at the top of the screen.
                Button(
                    onClick = onToggleMute,
                    modifier = Modifier
                        .weight(1f)
                        .height(62.dp),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(
                        1.dp,
                        if (state.micMuted) RideLinkPalette.Danger.copy(alpha = 0.75f) else RideLinkPalette.Accent.copy(alpha = 0.5f),
                    ),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.micMuted) RideLinkPalette.Danger.copy(alpha = 0.22f) else RideLinkPalette.PanelHigh,
                        contentColor = if (state.micMuted) RideLinkPalette.Danger else RideLinkPalette.TextPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(
                        imageVector = if (state.micMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (state.micMuted) "Unmute mic" else "Mute mic",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                    )
                }
                Button(
                    onClick = onStop,
                    modifier = Modifier
                        .weight(1f)
                        .height(62.dp),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, RideLinkPalette.Danger.copy(alpha = 0.45f)),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2A1517),
                        contentColor = RideLinkPalette.Danger,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("End Session", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), maxLines = 1)
                }
            }

            SessionStatus.STOPPING -> Button(
                onClick = {},
                enabled = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    disabledContainerColor = RideLinkPalette.PanelHigh,
                    disabledContentColor = RideLinkPalette.TextSecondary,
                ),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    color = RideLinkPalette.TextSecondary,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(10.dp))
                Text("Stopping…", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun SessionModeSelector(state: IntercomUiState, onSelect: (SessionMode) -> Unit) {
    PanelCard {
        SectionLabel("Intercom mode")
        Spacer(Modifier.height(4.dp))
        Text(
            text = state.sessionMode.hint,
            style = MaterialTheme.typography.bodySmall,
            color = RideLinkPalette.TextSecondary,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ModePill(
                text = SessionMode.PILLION.label,
                selected = state.sessionMode == SessionMode.PILLION,
                onClick = { onSelect(SessionMode.PILLION) },
                enabled = state.status != SessionStatus.STOPPING,
                modifier = Modifier.weight(1.15f),
                accent = RideLinkPalette.Ok,
            )
            ModePill(
                text = SessionMode.GROUP.label,
                selected = state.sessionMode == SessionMode.GROUP,
                onClick = { onSelect(SessionMode.GROUP) },
                enabled = state.status != SessionStatus.STOPPING,
                modifier = Modifier.weight(0.85f),
            )
        }
    }
}

@Composable
private fun TransportSelector(state: IntercomUiState, onSelect: (TransportMode) -> Unit) {
    PanelCard {
        SectionLabel("Transport")
        Spacer(Modifier.height(4.dp))
        Text(
            "Pick how your group connects. Everything is peer-to-peer on the local link.",
            style = MaterialTheme.typography.bodySmall,
            color = RideLinkPalette.TextSecondary,
        )
        Spacer(Modifier.height(12.dp))
        TransportMode.entries.forEachIndexed { index, mode ->
            TransportOption(
                mode = mode,
                selected = state.mode == mode,
                onClick = { onSelect(mode) },
            )
            if (index != TransportMode.entries.lastIndex) Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun TransportOption(mode: TransportMode, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) RideLinkPalette.Accent.copy(alpha = 0.10f) else RideLinkPalette.PanelHigh)
            .border(
                if (selected) 1.5.dp else 1.dp,
                if (selected) RideLinkPalette.Accent.copy(alpha = 0.75f) else RideLinkPalette.Stroke,
                shape,
            )
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(if (selected) RideLinkPalette.Accent.copy(alpha = 0.18f) else RideLinkPalette.Panel),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = mode.icon(),
                contentDescription = null,
                tint = if (selected) RideLinkPalette.Accent else RideLinkPalette.TextSecondary,
                modifier = Modifier.size(21.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = mode.label,
                style = MaterialTheme.typography.titleMedium,
                color = if (selected) RideLinkPalette.AccentSoft else RideLinkPalette.TextPrimary,
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = mode.hint,
                style = MaterialTheme.typography.bodySmall,
                color = RideLinkPalette.TextSecondary,
            )
        }
        Spacer(Modifier.width(10.dp))
        Box(
            modifier = Modifier
                .padding(top = 3.dp)
                .size(22.dp)
                .clip(CircleShape)
                .border(
                    width = if (selected) 6.dp else 1.5.dp,
                    color = if (selected) RideLinkPalette.Accent else RideLinkPalette.TextMuted,
                    shape = CircleShape,
                )
                .background(if (selected) RideLinkPalette.Panel else Color.Transparent),
        )
    }
}

@Composable
private fun LiveAudioCard(state: IntercomUiState, metrics: AudioMetrics) {
    PanelCard {
        SectionLabel(
            text = "Live audio",
            trailing = {
                StatusChip(
                    text = when {
                        metrics.talking -> "Transmitting"
                        metrics.gateOpen -> "Gate open"
                        else -> "Mic idle"
                    },
                    active = metrics.talking || metrics.gateOpen,
                    color = if (metrics.talking) RideLinkPalette.Accent else RideLinkPalette.Ok,
                    icon = if (metrics.talking) Icons.Rounded.Mic else Icons.Rounded.GraphicEq,
                )
            },
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            LevelMeter(
                label = "Mic in",
                db = metrics.inputDb,
                icon = Icons.Rounded.Mic,
                modifier = Modifier.weight(1f),
            )
            LevelMeter(
                label = "RX mix out",
                db = metrics.outputDb,
                icon = Icons.AutoMirrored.Rounded.VolumeUp,
                modifier = Modifier.weight(1f),
                activeColor = RideLinkPalette.Info,
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatusChip(
                text = if (metrics.gateOpen) "Gate open" else "Gate closed",
                active = metrics.gateOpen,
                color = RideLinkPalette.Ok,
            )
            StatusChip(
                text = "Comp ${formatReduction(metrics.compressorReductionDb)}",
                active = metrics.compressorReductionDb < -0.3f,
                color = RideLinkPalette.Info,
            )
            StatusChip(
                text = "TX limit ${formatReduction(metrics.txLimiterReductionDb)}",
                active = metrics.txLimiterReductionDb < -0.1f,
                color = RideLinkPalette.Warn,
            )
            StatusChip(
                text = "RX limit ${formatReduction(metrics.rxLimiterReductionDb)}",
                active = metrics.rxLimiterReductionDb < -0.1f,
                color = RideLinkPalette.Warn,
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatusChip(
                text = if (metrics.bleedDucking) "Bleed duck ${formatReduction(metrics.bleedDuckReductionDb)}" else "Bleed guard",
                active = metrics.bleedDucking,
                color = RideLinkPalette.Warn,
            )
            StatusChip(
                text = "Horn ${formatReduction(metrics.hornTamerReductionDb)}",
                active = metrics.hornTamerReductionDb < -0.3f,
                color = RideLinkPalette.Warn,
            )
            StatusChip(
                text = "Level ${formatSignedDb(metrics.levelerGainDb)}",
                active = kotlin.math.abs(metrics.levelerGainDb) > 0.3f,
                color = RideLinkPalette.Info,
            )
            if (metrics.btScoTuningActive) {
                StatusChip(text = "BT SCO tune", active = true, color = RideLinkPalette.Info)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            MetaText("Mode ${state.sessionMode.label}")
            MetaText("Route ${routeTelemetryLabel(state)}")
            MetaText("RNNoise ${rnnoiseStateLabel(state, metrics)}")
            MetaText("VAD ${formatVad(metrics.vadScore)}")
            MetaText("Jitter ${if (metrics.jitterDelayMs > 0) "${metrics.jitterDelayMs} ms" else "—"}")
            MetaText("Underruns ${metrics.underruns}")
            MetaText("AEC ${if (metrics.hardwareAecAvailable) "HW" else "off"}")
            MetaText("HW NS ${if (metrics.hardwareNsAvailable) "HW" else "off"}")
        }
    }
}

/** Compact transport/route diagnostic: hotspot / wifi_lan / bt_sco (or rfcomm). */
private fun routeTelemetryLabel(state: IntercomUiState): String = when {
    state.audioRoute.isBtSco -> "bt_sco"
    state.mode == TransportMode.HOTSPOT -> "hotspot"
    state.mode == TransportMode.WIFI_LAN -> "wifi_lan"
    else -> "rfcomm"
}

/** RNNoise state for the diagnostics row: active / fallback / off (or ready before first frame). */
private fun rnnoiseStateLabel(state: IntercomUiState, metrics: AudioMetrics): String = when {
    metrics.rnnoiseActive -> "ACTIVE"
    !state.dspConfig.rnnoiseEnabled || state.dspConfig.rnnoiseMix <= 0f -> "OFF"
    !metrics.rnnoiseAvailable -> "FALLBACK"
    else -> "READY"
}

@Composable
private fun MetaText(text: String) {
    Text(text = text, style = MaterialTheme.typography.labelSmall, color = RideLinkPalette.TextMuted)
}

@Composable
private fun TalkCard(
    state: IntercomUiState,
    metrics: AudioMetrics,
    viewModel: IntercomViewModel,
) {
    val active = state.status == SessionStatus.RUNNING
    val selectable = state.status != SessionStatus.STOPPING
    val muted = state.micMuted
    val talking = active && !muted && when (state.talkMode) {
        TalkMode.VOX -> metrics.gateOpen
        TalkMode.PTT -> state.pttPressed
        TalkMode.LATCH -> state.latchOn
    }

    PanelCard(accent = if (talking) RideLinkPalette.Ok.copy(alpha = 0.45f) else null) {
        SectionLabel(
            text = "Talk",
            trailing = {
                Text(
                    text = when {
                        active -> "Session live"
                        state.status == SessionStatus.IDLE -> "Start a session to talk"
                        else -> "Please wait…"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) RideLinkPalette.Ok else RideLinkPalette.TextMuted,
                )
            },
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ModePill(
                text = "Open Mic",
                selected = state.talkMode == TalkMode.VOX,
                onClick = { viewModel.setTalkMode(TalkMode.VOX) },
                enabled = selectable,
                modifier = Modifier.weight(1f),
            )
            ModePill(
                text = "Push-to-Talk",
                selected = state.talkMode == TalkMode.PTT,
                onClick = { viewModel.setTalkMode(TalkMode.PTT) },
                enabled = selectable,
                modifier = Modifier.weight(1.25f),
            )
            ModePill(
                text = "Latch",
                selected = state.talkMode == TalkMode.LATCH,
                onClick = { viewModel.setTalkMode(TalkMode.LATCH) },
                enabled = selectable,
                modifier = Modifier.weight(0.85f),
            )
        }

        Spacer(Modifier.height(16.dp))
        TalkDial(
            state = state,
            metrics = metrics,
            active = active,
            talking = talking,
            viewModel = viewModel,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = when {
                !active -> "Start an intercom session to enable the microphone."
                muted -> "Microphone is muted — no audio is transmitted, even if you press the dial."
                state.talkMode == TalkMode.VOX -> buildString {
                    append("Hands-free VOX: voice above ${state.dspConfig.gateThresholdDb.roundToInt()} dBFS opens the gate automatically")
                    if (state.dspConfig.rnnoiseEnabled) {
                        append(", with RNNoise and ${state.dspConfig.vadHangoverMs.roundToInt()} ms VAD hangover protecting word endings")
                    }
                    append(". Tune it from the DSP sheet.")
                }

                state.talkMode == TalkMode.PTT -> if (state.isPillion && state.pillionMediaToggle) {
                    "Hold the dial to talk. In Pillion 1-to-1 a single headset tap toggles mute; Volume Up/Down works while this screen is open."
                } else {
                    "Hold the dial to talk. Volume Up/Down works while this screen is open; a paired headset's media key works with the screen off."
                }

                else -> if (state.isPillion && state.pillionMediaToggle) {
                    "Tap the dial to toggle talk. In Pillion 1-to-1 a single headset tap toggles mute; Volume keys toggle while this screen is open."
                } else {
                    "Tap the dial to open the mic, tap again to close it. Volume keys toggle while this screen is open; a headset media key works with the screen off."
                }
            },
            style = MaterialTheme.typography.bodySmall,
            color = RideLinkPalette.TextSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = { viewModel.setMicMuted(!muted) },
            enabled = active,
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp),
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(
                if (muted && active) 1.5.dp else 1.dp,
                if (muted && active) RideLinkPalette.Danger.copy(alpha = 0.75f) else RideLinkPalette.Stroke,
            ),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = if (muted) RideLinkPalette.Danger else RideLinkPalette.TextPrimary,
                disabledContentColor = RideLinkPalette.TextMuted,
            ),
        ) {
            Icon(
                imageVector = if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (muted) "Unmute microphone" else "Mute microphone",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            )
        }
    }
}

@Composable
private fun TalkDial(
    state: IntercomUiState,
    metrics: AudioMetrics,
    active: Boolean,
    talking: Boolean,
    viewModel: IntercomViewModel,
) {
    val haptic = LocalHapticFeedback.current
    val muted = state.micMuted
    val enabled = active && !muted && state.talkMode != TalkMode.VOX

    val dialBrush = when {
        talking -> Brush.radialGradient(
            listOf(RideLinkPalette.Accent, Color(0xFFC24E00), Color(0xFF7A3000)),
        )

        enabled -> Brush.radialGradient(listOf(Color(0xFF1D2833), Color(0xFF0D1319)))
        else -> Brush.radialGradient(listOf(Color(0xFF151C24), Color(0xFF0A0F14)))
    }
    val borderColor = when {
        muted && active -> RideLinkPalette.Danger.copy(alpha = 0.65f)
        talking -> RideLinkPalette.Accent
        enabled -> RideLinkPalette.Accent.copy(alpha = 0.55f)
        else -> RideLinkPalette.Stroke
    }
    val icon: ImageVector = when {
        muted -> Icons.Rounded.MicOff
        talking || state.talkMode == TalkMode.VOX -> Icons.Rounded.GraphicEq
        else -> Icons.Rounded.Mic
    }
    val title = when {
        muted -> "MUTED"
        state.talkMode == TalkMode.VOX -> if (active && metrics.gateOpen) "HEARING YOU" else "OPEN MIC"
        state.talkMode == TalkMode.PTT -> if (talking) "TALKING" else "HOLD TO TALK"
        else -> if (talking) "TALKING" else "TAP TO TALK"
    }
    val caption = when {
        muted -> "Unmute below"
        state.talkMode == TalkMode.VOX -> "Hands-free VOX"
        state.talkMode == TalkMode.PTT -> "Press & hold"
        else -> "Tap to toggle"
    }
    val primaryContent = if (talking) Color(0xFF1B0C00) else RideLinkPalette.TextPrimary
    val secondaryContent = if (talking) Color(0xCC1B0C00) else RideLinkPalette.TextMuted
    val iconTint = when {
        talking -> Color(0xFF1B0C00)
        muted -> RideLinkPalette.Danger
        active -> RideLinkPalette.Accent
        else -> RideLinkPalette.TextMuted
    }

    val gestureModifier: Modifier = when (state.talkMode) {
        TalkMode.PTT -> Modifier.pointerInput(state.talkMode, enabled) {
            detectTapGestures(
                onPress = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (enabled) {
                        viewModel.setPttPressed(true)
                        try {
                            tryAwaitRelease()
                        } finally {
                            viewModel.setPttPressed(false)
                        }
                    } else {
                        tryAwaitRelease()
                    }
                },
            )
        }

        TalkMode.LATCH -> Modifier.clickable(enabled = enabled) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            viewModel.toggleLatch()
        }

        TalkMode.VOX -> Modifier
    }

    val description = when (state.talkMode) {
        TalkMode.PTT -> if (muted) "Push-to-talk, microphone muted" else "Hold to talk"
        TalkMode.LATCH -> if (state.latchOn) "Latch talk on, tap to stop" else "Latch talk off, tap to talk"
        TalkMode.VOX -> "Open microphone, hands-free"
    }
    val semanticsModifier = if (state.talkMode == TalkMode.VOX) {
        Modifier.semantics { contentDescription = description }
    } else {
        Modifier.semantics {
            contentDescription = description
            role = Role.Button
        }
    }

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .size(178.dp)
                .clip(CircleShape)
                .background(dialBrush)
                .border(if (talking) 3.dp else 2.dp, borderColor, CircleShape)
                .then(gestureModifier)
                .then(semanticsModifier),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(18.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(40.dp),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Black,
                        letterSpacing = 0.8.sp,
                    ),
                    color = primaryContent,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = caption,
                    style = MaterialTheme.typography.labelSmall,
                    color = secondaryContent,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun PeersSection(state: IntercomUiState, viewModel: IntercomViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (state.isPillion) "PARTNER" else "RIDERS",
                style = MaterialTheme.typography.labelSmall,
                color = RideLinkPalette.TextMuted,
            )
            StatusChip(
                text = if (state.peers.isEmpty()) "0 connected" else "${state.peers.size} connected",
                active = state.peers.isNotEmpty(),
                color = RideLinkPalette.Ok,
                icon = Icons.Rounded.Groups,
            )
        }

        if (state.mode == TransportMode.BLUETOOTH) {
            BluetoothPanel(state = state, viewModel = viewModel)
        }

        if (state.peers.isEmpty()) {
            if (state.mode != TransportMode.BLUETOOTH) {
                EmptyPeersCard(state.mode, state.sessionMode)
            }
        } else {
            state.peers.forEach { peer -> PeerCard(peer = peer, viewModel = viewModel) }
        }
    }
}

@Composable
private fun EmptyPeersCard(mode: TransportMode, sessionMode: SessionMode) {
    val icon: ImageVector = when {
        mode == TransportMode.HOTSPOT -> Icons.Rounded.WifiTethering
        sessionMode == SessionMode.PILLION -> Icons.Rounded.Mic
        else -> Icons.Rounded.Groups
    }
    val title = when {
        sessionMode == SessionMode.PILLION && mode == TransportMode.HOTSPOT -> "Pillion host is waiting"
        sessionMode == SessionMode.PILLION -> "Waiting for your pillion partner"
        mode == TransportMode.HOTSPOT -> "Hotspot relay is live"
        else -> "Waiting for riders"
    }
    val body = when {
        sessionMode == SessionMode.PILLION && mode == TransportMode.HOTSPOT ->
            "Enable the phone hotspot, then on your partner's phone join that hotspot and start Wi-Fi LAN " +
                "in Pillion 1-to-1 mode. Only one partner is accepted and audio flows unicast directly (20–40 ms jitter target)."

        sessionMode == SessionMode.PILLION ->
            "Open RideLink on the other phone, keep Pillion 1-to-1, and start the same link: Wi-Fi LAN on the same " +
                "router/hotspot, or Bluetooth RFCOMM. Only one partner is accepted. Use Group Ride for 3+ riders."

        mode == TransportMode.HOTSPOT ->
            "Turn on your phone's hotspot, then have other riders connect to it and start a Wi-Fi LAN session. " +
                "They appear here and you forward their voice, even if the hotspot isolates clients."

        else ->
            "Open RideLink on another phone on the same Wi-Fi or hotspot and start a Wi-Fi LAN session. " +
                "Riders are discovered automatically and appear here."
    }
    PanelCard {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(RideLinkPalette.PanelHigh),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = RideLinkPalette.TextMuted, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = RideLinkPalette.TextPrimary)
                Spacer(Modifier.height(3.dp))
                Text(body, style = MaterialTheme.typography.bodySmall, color = RideLinkPalette.TextSecondary)
            }
        }
    }
}

@Composable
private fun BluetoothPanel(state: IntercomUiState, viewModel: IntercomViewModel) {
    val role = state.bluetoothRole
    val roleChip = when (role) {
        BluetoothRole.NONE -> "Idle"
        BluetoothRole.HOST_LISTENING -> "Listening"
        BluetoothRole.CLIENT_CONNECTING -> "Connecting"
        BluetoothRole.CONNECTED -> "Connected"
    }
    val roleColor = when (role) {
        BluetoothRole.CONNECTED, BluetoothRole.HOST_LISTENING -> RideLinkPalette.Ok
        BluetoothRole.CLIENT_CONNECTING -> RideLinkPalette.Accent
        BluetoothRole.NONE -> RideLinkPalette.TextMuted
    }
    val target = state.bluetoothTargetName ?: "the other phone"

    PanelCard {
        SectionLabel(
            text = "Bluetooth link",
            trailing = { StatusChip(text = roleChip, active = role != BluetoothRole.NONE, color = roleColor) },
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = when (role) {
                BluetoothRole.HOST_LISTENING ->
                    "Host mode: listening for a paired RideLink phone over RFCOMM. You can also connect to a paired phone below."

                BluetoothRole.CLIENT_CONNECTING ->
                    "Trying to reach $target. Auto-reconnect stays active. The other phone should be listening in Bluetooth mode."

                BluetoothRole.CONNECTED ->
                    "RFCOMM link is up with $target. If the link drops, RideLink reconnects automatically."

                BluetoothRole.NONE -> "Choose host or client mode for the Bluetooth fallback link."
            },
            style = MaterialTheme.typography.bodySmall,
            color = RideLinkPalette.TextSecondary,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = viewModel::startBluetoothHosting,
                enabled = role != BluetoothRole.HOST_LISTENING,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                border = BorderStroke(1.dp, RideLinkPalette.Stroke),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = RideLinkPalette.TextPrimary,
                    disabledContentColor = RideLinkPalette.TextMuted,
                ),
            ) {
                Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Be host", style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(
                onClick = viewModel::refreshBluetoothDevices,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                border = BorderStroke(1.dp, RideLinkPalette.Stroke),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = RideLinkPalette.TextPrimary),
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Refresh", style = MaterialTheme.typography.labelMedium)
            }
        }
        Spacer(Modifier.height(10.dp))
        if (state.bluetoothDevices.isEmpty()) {
            Text(
                text = "No paired phones found. Pair the other phone in Android Bluetooth settings, " +
                    "grant Nearby devices permission, then tap Refresh.",
                style = MaterialTheme.typography.bodySmall,
                color = RideLinkPalette.TextMuted,
            )
        } else {
            state.bluetoothDevices.forEachIndexed { index, device ->
                BluetoothDeviceRow(
                    device = device,
                    connecting = role == BluetoothRole.CLIENT_CONNECTING && target == device.name,
                    connected = role == BluetoothRole.CONNECTED && target == device.name,
                    onConnect = { viewModel.connectBluetooth(device.address, device.name) },
                )
                if (index != state.bluetoothDevices.lastIndex) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .height(1.dp)
                            .background(RideLinkPalette.Stroke.copy(alpha = 0.5f)),
                    )
                }
            }
        }
    }
}

@Composable
private fun BluetoothDeviceRow(
    device: BondedDevice,
    connecting: Boolean,
    connected: Boolean,
    onConnect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = device.name,
                style = MaterialTheme.typography.titleMedium,
                color = RideLinkPalette.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = device.address,
                style = MaterialTheme.typography.bodySmall,
                color = RideLinkPalette.TextMuted,
            )
        }
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = onConnect,
            enabled = !connecting,
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (connected) RideLinkPalette.Ok.copy(alpha = 0.16f) else RideLinkPalette.Accent.copy(alpha = 0.16f),
                contentColor = if (connected) RideLinkPalette.Ok else RideLinkPalette.Accent,
                disabledContainerColor = RideLinkPalette.PanelHigh,
                disabledContentColor = RideLinkPalette.TextMuted,
            ),
        ) {
            Text(
                text = when {
                    connecting -> "Connecting…"
                    connected -> "Reconnect"
                    else -> "Connect"
                },
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun PeerCard(peer: PeerUiState, viewModel: IntercomViewModel) {
    PanelCard(
        accent = if (peer.talking && !peer.localMuted) RideLinkPalette.Ok else null,
        contentPadding = PaddingValues(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(
                        if (peer.talking && !peer.localMuted) RideLinkPalette.Ok.copy(alpha = 0.18f) else RideLinkPalette.PanelHigh,
                    )
                    .border(
                        1.dp,
                        if (peer.talking && !peer.localMuted) RideLinkPalette.Ok.copy(alpha = 0.6f) else RideLinkPalette.Stroke,
                        CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = initials(peer.name),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (peer.talking && !peer.localMuted) RideLinkPalette.Ok else RideLinkPalette.TextPrimary,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = peer.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = RideLinkPalette.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (peer.isRelay) {
                        Spacer(Modifier.width(6.dp))
                        StatusChip(text = "Relay", active = true, color = RideLinkPalette.Info)
                    }
                    if (peer.viaRelay) {
                        Spacer(Modifier.width(6.dp))
                        StatusChip(text = "Via host", active = false)
                    }
                    if (peer.remoteMuted) {
                        Spacer(Modifier.width(6.dp))
                        StatusChip(text = "Muted", active = true, color = RideLinkPalette.Danger)
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = when {
                        peer.localMuted -> "Muted on your phone"
                        peer.talking -> "Talking now"
                        peer.viaRelay -> "Connected through relay host"
                        peer.isRelay -> "Relay host · ${peer.transport.shortLabel}"
                        else -> "Connected · ${peer.transport.shortLabel}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        peer.localMuted -> RideLinkPalette.TextMuted
                        peer.talking -> RideLinkPalette.Ok
                        else -> RideLinkPalette.TextSecondary
                    },
                )
            }
            IconButton(onClick = { viewModel.setPeerMuted(peer.id, !peer.localMuted) }) {
                Icon(
                    imageVector = if (peer.localMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                    contentDescription = if (peer.localMuted) "Unmute ${peer.name}" else "Mute ${peer.name}",
                    tint = if (peer.localMuted) RideLinkPalette.Danger else RideLinkPalette.TextPrimary,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                contentDescription = null,
                tint = RideLinkPalette.TextMuted,
                modifier = Modifier.size(18.dp),
            )
            Slider(
                value = peer.volume,
                onValueChange = { viewModel.setPeerVolume(peer.id, it) },
                valueRange = 0f..1.5f,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp),
                colors = meterSliderColors(),
            )
            Text(
                text = formatPercent(peer.volume),
                style = MaterialTheme.typography.labelMedium,
                color = RideLinkPalette.TextSecondary,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 44.dp),
            )
        }
    }
}

private fun TransportMode.icon(): ImageVector = when (this) {
    TransportMode.WIFI_LAN -> Icons.Rounded.Wifi
    TransportMode.HOTSPOT -> Icons.Rounded.WifiTethering
    TransportMode.BLUETOOTH -> Icons.Rounded.Bluetooth
}

private fun initials(name: String): String {
    val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        words.isEmpty() -> "R"
        words.size == 1 -> words.first().take(2).uppercase()
        else -> (words[0].take(1) + words[1].take(1)).uppercase()
    }
}
