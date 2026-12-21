package com.ridelink.intercom.service

import com.ridelink.intercom.audio.AudioRouteState
import com.ridelink.intercom.audio.TalkMode
import com.ridelink.intercom.audio.dsp.DspConfig
import com.ridelink.intercom.audio.dsp.DspPreset
import com.ridelink.intercom.transport.BondedDevice
import com.ridelink.intercom.transport.PeerInfo
import com.ridelink.intercom.transport.TransportMode

enum class SessionStatus { IDLE, STARTING, RUNNING, STOPPING }

enum class BluetoothRole { NONE, HOST_LISTENING, CLIENT_CONNECTING, CONNECTED }

/**
 * Operating topology for a session.
 *  - PILLION (default): exactly two riders on one bike, one peer, tight
 *    20–40 ms jitter buffer, direct unicast fast path and hands-free VOX.
 *  - GROUP: 3+ riders using Wi-Fi mesh or a Hotspot relay host.
 */
enum class SessionMode(
    val label: String,
    val shortLabel: String,
    val hint: String,
) {
    PILLION(
        label = "Pillion 1-to-1",
        shortLabel = "PILLION",
        hint = "Two riders on one bike: one partner only, 20–40 ms jitter buffer, RNNoise, bleed guard and hands-free VOX.",
    ),
    GROUP(
        label = "Group Ride",
        shortLabel = "GROUP",
        hint = "3+ riders: Wi-Fi mesh or one Hotspot Host relay. Switch here for group rides.",
    ),
}

/** UI model for a connected rider. */
data class PeerUiState(
    val id: String,
    val name: String,
    val transport: TransportMode,
    val viaRelay: Boolean = false,
    val isRelay: Boolean = false,
    val talking: Boolean = false,
    val remoteMuted: Boolean = false,
    val localMuted: Boolean = false,
    val volume: Float = 1f,
)

data class IntercomUiState(
    val status: SessionStatus = SessionStatus.IDLE,
    val mode: TransportMode = TransportMode.WIFI_LAN,
    /** Pillion 1-to-1 (default) or Group Ride. */
    val sessionMode: SessionMode = SessionMode.PILLION,
    /** In Pillion mode a single headset media-button tap toggles mute. */
    val pillionMediaToggle: Boolean = true,
    val relayHost: Boolean = false,
    val peers: List<PeerUiState> = emptyList(),
    val talkMode: TalkMode = TalkMode.VOX,
    val pttPressed: Boolean = false,
    val latchOn: Boolean = false,
    val micMuted: Boolean = false,
    val dspConfig: DspConfig = DspPreset.SAIGON_PILLION.config,
    val activePreset: DspPreset? = DspPreset.SAIGON_PILLION,
    val speakerPreferred: Boolean = false,
    val cueEnabled: Boolean = true,
    val riderName: String = "Rider",
    val nodeId: String = "",
    val statusMessage: String = "Ready. Pillion 1-to-1 is the default — pick a link and start riding.",
    val lastError: String? = null,
    val bluetoothDevices: List<BondedDevice> = emptyList(),
    val bluetoothRole: BluetoothRole = BluetoothRole.NONE,
    val bluetoothTargetName: String? = null,
    val audioRoute: AudioRouteState = AudioRouteState(),
) {
    val isActive: Boolean get() = status == SessionStatus.RUNNING
    val isBusy: Boolean get() = status == SessionStatus.STARTING || status == SessionStatus.STOPPING
    val isPillion: Boolean get() = sessionMode == SessionMode.PILLION
}

fun PeerInfo.toUiState(): PeerUiState = PeerUiState(
    id = id,
    name = name,
    transport = transport,
    viaRelay = viaRelayId != null,
    isRelay = isRelay,
)
