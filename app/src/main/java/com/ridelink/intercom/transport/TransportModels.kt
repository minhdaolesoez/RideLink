package com.ridelink.intercom.transport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/** Transport choices shown on the main screen. */
enum class TransportMode(val label: String, val shortLabel: String, val hint: String) {
    WIFI_LAN(
        label = "Wi-Fi LAN",
        shortLabel = "WIFI",
        hint = "Peer-to-peer mesh on a router LAN or an existing hotspot. Auto-discovers riders.",
    ),
    HOTSPOT(
        label = "Hotspot Host",
        shortLabel = "HOST",
        hint = "This phone is the relay: start your hotspot, then let other riders join in Wi-Fi LAN mode.",
    ),
    BLUETOOTH(
        label = "Bluetooth",
        shortLabel = "BT",
        hint = "Classic RFCOMM point-to-point fallback. Pair phones in system settings first.",
    ),
}

/** A rider visible to the intercom session. */
data class PeerInfo(
    val id: String,
    val name: String,
    val host: String,
    val controlPort: Int,
    val audioPort: Int,
    val transport: TransportMode,
    /** True when the peer itself is a hotspot relay host. */
    val isRelay: Boolean = false,
    /** Non-null when this peer is reached through a relay host (not a direct link). */
    val viaRelayId: String? = null,
    val connectedAtMs: Long = System.currentTimeMillis(),
)

/** A bonded Bluetooth device offered for RFCOMM connection. */
data class BondedDevice(
    val name: String,
    val address: String,
)

/** Events emitted by a transport on its control plane. Audio uses [IncomingAudioSink]. */
sealed interface TransportEvent {
    data class PeerConnected(val peer: PeerInfo) : TransportEvent
    data class PeerDisconnected(val peerId: String) : TransportEvent
    data class PeerTalking(val peerId: String, val talking: Boolean) : TransportEvent
    data class PeerMuted(val peerId: String, val muted: Boolean) : TransportEvent
    data class Status(val message: String) : TransportEvent
    data class Error(val message: String) : TransportEvent
}

/** Session settings handed to a transport at start. */
data class TransportConfig(
    val nodeId: String,
    val displayName: String,
    /** Wi-Fi: act as a hotspot relay that rebroadcasts peers' audio. */
    val relayEnabled: Boolean = false,
    /** Wi-Fi: advertise and browse via NSD/mDNS in addition to UDP beacons. */
    val enableNsd: Boolean = true,
    /**
     * Maximum simultaneously connected peers; 0 = unlimited (group mesh/relay).
     * Pillion 1-to-1 mode sets 1 so extra riders are rejected cleanly and the
     * single unicast path stays free of relay fan-out.
     */
    val maxPeers: Int = 0,
)

/** Hot-path audio callback. Implementations must copy what they keep. */
fun interface IncomingAudioSink {
    /**
     * @param samples decoded PCM16 frame; valid only for the duration of the call
     * @param count number of valid samples in [samples]
     * @param flags protocol flags (FLAG_START_OF_SPURT, FLAG_RELAYED)
     */
    fun onAudioFrame(senderId: String, sequence: Int, flags: Int, samples: ShortArray, count: Int)
}

/**
 * Pluggable transport used by the intercom controller.
 *
 * [sendAudio] is called from the audio capture thread and must never block on
 * network I/O or allocate unbounded queues.
 */
interface IntercomTransport {
    val mode: TransportMode
    val events: Flow<TransportEvent>
    val isRunning: Boolean

    /** Binds sockets / starts loops. Throws if the transport cannot start. */
    fun start(scope: CoroutineScope, config: TransportConfig, sink: IncomingAudioSink)

    fun stop()

    /** Sends one encoded PCM frame to all relevant peers. [flags] uses Wire.FLAG_*. */
    fun sendAudio(samples: ShortArray, count: Int, flags: Int)

    /** Broadcasts the local PTT/talk state over the control channel. */
    fun sendTalkState(talking: Boolean)

    /** Broadcasts whether the local microphone is muted. */
    fun sendMuteState(muted: Boolean)

    // ---- Bluetooth-specific hooks (default no-op for Wi-Fi transports) ----

    /** Bluetooth host role: listen for an incoming RFCOMM connection. */
    fun startListening() = Unit

    /** Bluetooth client role: connect to a bonded device and auto-reconnect. */
    fun connectToDevice(address: String, fallbackName: String) = Unit

    fun bondedDevices(): List<BondedDevice> = emptyList()
}
