package com.ridelink.intercom.transport

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Local Wi-Fi transport used for both router LANs and phone hotspots.
 *
 * Discovery
 *  - UDP broadcast beacon every 1.2 s on port 47802, repeated to 255.255.255.255
 *    and to every interface's subnet broadcast address (hotspot AP interfaces
 *    included). Receivers answer with a unicast beacon so one-way broadcast
 *    loss does not strand discovery.
 *  - NSD/mDNS `_ridelink._udp.` (optional; disabled in Hotspot Host mode).
 *
 * Control plane
 *  - TCP port 47801 carries HELLO / PING / PONG / TALK_STATE / MUTE_STATE /
 *    PEER_JOINED / PEER_LEFT / BYE. The lexicographically lower node UUID
 *    always dials the higher one, which prevents duplicate connections.
 *
 * Audio plane
 *  - UDP port 47800 carries 20 ms PCM frames with a 30-byte header.
 *  - Wi-Fi LAN mode forms a full mesh (audio sent directly to every peer).
 *  - When a relay host ("Hotspot Host") is present, clients send audio only
 *    to that host and the host rebroadcasts each packet to everyone else with
 *    FLAG_RELAYED set. The host also relays peer presence (PEER_JOINED/LEFT),
 *    so star operation works even on hotspots that isolate clients.
 *  - A relayed duplicate can never loop because relayed packets are never
 *    relayed again; the receiver's jitter buffer drops duplicates anyway.
 */
class WifiLanTransport(
    context: Context,
    override val mode: TransportMode,
) : IntercomTransport {

    private inner class PeerSession(
        val socket: Socket,
        val initiatedByUs: Boolean,
    ) {
        lateinit var peer: PeerInfo
        lateinit var audioAddress: InetSocketAddress
        var canonical: Boolean = false

        /** Raw control payloads (without the 4-byte TCP length prefix). */
        val writeQueue = LinkedBlockingQueue<ByteArray>(WRITE_QUEUE_CAPACITY)

        @Volatile
        var closed: Boolean = false

        @Volatile
        var lastSeenMs: Long = SystemClock.elapsedRealtime()

        fun offer(message: ControlMessage) = offerPayload(WireCodec.encodeControl(message))

        fun offerPayload(payload: ByteArray) {
            if (closed) return
            if (!writeQueue.offer(payload)) {
                // Control traffic is tiny; if a slow peer backs up, drop the oldest.
                writeQueue.poll()
                writeQueue.offer(payload)
            }
        }

        fun close() {
            closed = true
            runCatching { socket.close() }
        }
    }

    private val appContext = context.applicationContext

    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 128)
    override val events: Flow<TransportEvent> = _events.asSharedFlow()

    @Volatile
    private var running: Boolean = false
    override val isRunning: Boolean get() = running

    @Volatile
    private var config: TransportConfig = TransportConfig(nodeId = "", displayName = "")
    @Volatile
    private var sink: IncomingAudioSink? = null
    private var localUuid: UUID = UUID.randomUUID()
    private var scope: CoroutineScope? = null
    private var transportJob: Job? = null

    private var audioSocket: DatagramSocket? = null
    private var beaconSocket: DatagramSocket? = null
    private var serverSocket: ServerSocket? = null
    private var nsd: NsdDiscovery? = null

    private val sessions = ConcurrentHashMap<String, PeerSession>()
    private val virtualPeers = ConcurrentHashMap<String, PeerInfo>()
    private val connecting: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val lastUnicastReply = ConcurrentHashMap<String, Long>()

    private val sessionsLock = Any()
    private val sendLock = Any()

    private var txSequence: Int = 0

    // ------------------------------------------------------------- lifecycle

    @Synchronized
    override fun start(scope: CoroutineScope, config: TransportConfig, sink: IncomingAudioSink) {
        check(!running) { "WifiLanTransport is already running" }
        this.config = config
        localUuid = WireCodec.parseUuid(config.nodeId)
        txSequence = 0
        sessions.clear()
        virtualPeers.clear()
        connecting.clear()
        lastUnicastReply.clear()

        var newServer: ServerSocket? = null
        var newAudio: DatagramSocket? = null
        var newBeacon: DatagramSocket? = null
        try {
            newServer = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(Wire.DEFAULT_CONTROL_PORT))
            }
            newAudio = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(Wire.DEFAULT_AUDIO_PORT))
                runCatching { receiveBufferSize = 256 * 1024 }
                runCatching { sendBufferSize = 256 * 1024 }
                runCatching { trafficClass = DSCP_EF }
            }
            newBeacon = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(Wire.DEFAULT_BEACON_PORT))
                runCatching { trafficClass = DSCP_EF }
            }
        } catch (t: Throwable) {
            runCatching { newServer?.close() }
            runCatching { newAudio?.close() }
            runCatching { newBeacon?.close() }
            throw t
        }

        serverSocket = newServer
        audioSocket = newAudio
        beaconSocket = newBeacon

        val job = SupervisorJob(scope.coroutineContext[Job])
        val ioScope = CoroutineScope(scope.coroutineContext + job + Dispatchers.IO)
        transportJob = job
        this.scope = ioScope

        // Routes must be ready before the first loop runs.
        this.sink = sink
        running = true

        launchControlAcceptLoop(ioScope, newServer)
        launchAudioReceiveLoop(ioScope, newAudio)
        launchBeaconLoops(ioScope, newBeacon)

        if (config.enableNsd) {
            nsd = NsdDiscovery(
                context = appContext,
                nodeId = config.nodeId,
                displayName = config.displayName,
                controlPort = Wire.DEFAULT_CONTROL_PORT,
                isRelay = config.relayEnabled,
                onPeerResolved = { peer -> handleNsdPeer(peer) },
                onStatus = { message -> emit(TransportEvent.Status(message)) },
            ).also { it.start(ioScope) }
        }
    }

    @Synchronized
    override fun stop() {
        if (!running) return
        running = false
        runCatching { nsd?.stop() }
        nsd = null

        // Forget sessions before closing them so teardown emits no spurious disconnects.
        val openSessions = sessions.values.toList()
        sessions.clear()
        virtualPeers.clear()
        connecting.clear()
        lastUnicastReply.clear()
        for (session in openSessions) session.close()

        runCatching { serverSocket?.close() }
        runCatching { audioSocket?.close() }
        runCatching { beaconSocket?.close() }
        serverSocket = null
        audioSocket = null
        beaconSocket = null

        transportJob?.cancel()
        transportJob = null
        scope = null
        sink = null
    }

    // ----------------------------------------------------------- control API

    override fun sendAudio(samples: ShortArray, count: Int, flags: Int) {
        if (!running || count <= 0) return
        val socket = audioSocket ?: return
        if (sessions.isEmpty()) return

        val payload = WireCodec.encodeAudio(
            senderUuid = localUuid,
            sequence = txSequence++,
            timestampMs = SystemClock.elapsedRealtime().toInt(),
            flags = flags,
            samples = samples,
            count = count,
        )

        // Clients of a relay host send once to the hub; the host fans out.
        val hub = if (!config.relayEnabled) findHubSession() else null
        if (hub != null) {
            sendAudioToSession(socket, hub, payload)
        } else {
            for (session in sessions.values) sendAudioToSession(socket, session, payload)
        }
    }

    override fun sendTalkState(talking: Boolean) {
        if (!running) return
        val message = ControlMessage.TalkState(talking)
        for (session in sessions.values) session.offer(message)
    }

    override fun sendMuteState(muted: Boolean) {
        if (!running) return
        val message = ControlMessage.MuteState(muted)
        for (session in sessions.values) session.offer(message)
    }

    // -------------------------------------------------------------- discovery

    private fun launchBeaconLoops(ioScope: CoroutineScope, socket: DatagramSocket) {
        // Sender
        ioScope.launch {
            var first = true
            while (isActive && running) {
                val beacon = BeaconInfo(
                    nodeId = config.nodeId,
                    displayName = config.displayName,
                    controlPort = Wire.DEFAULT_CONTROL_PORT,
                    audioPort = Wire.DEFAULT_AUDIO_PORT,
                    isRelay = config.relayEnabled,
                )
                val bytes = WireCodec.encodeBeacon(beacon)
                for (target in collectBroadcastTargets()) {
                    sendBeaconPacket(socket, bytes, target)
                }
                // A quick second beacon on startup shortens first-peer discovery.
                delay(if (first) FIRST_BEACON_GAP_MS else BEACON_INTERVAL_MS)
                first = false
            }
        }

        // Receiver
        ioScope.launch {
            val buffer = ByteArray(512)
            while (isActive && running) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: Throwable) {
                    if (!running) break
                    delay(150)
                    continue
                }
                val info = WireCodec.decodeBeacon(packet.data, packet.length) ?: continue
                val address = packet.address ?: continue
                handleBeacon(info, address)
            }
        }
    }

    private fun handleBeacon(info: BeaconInfo, address: InetAddress) {
        if (!running || info.nodeId == config.nodeId) return
        val host = address.hostAddress ?: return
        if (config.nodeId < info.nodeId) {
            // Deterministic dialer: only the lower UUID opens the TCP session.
            if (info.controlPort in 1..65535) {
                ensureConnection(host, info.controlPort, info.nodeId)
            }
        } else {
            // Help a lower-ID peer that may not hear our broadcasts.
            val now = SystemClock.elapsedRealtime()
            val last = lastUnicastReply[info.nodeId] ?: 0L
            if (now - last > UNICAST_REPLY_INTERVAL_MS) {
                lastUnicastReply[info.nodeId] = now
                val beacon = BeaconInfo(
                    nodeId = config.nodeId,
                    displayName = config.displayName,
                    controlPort = Wire.DEFAULT_CONTROL_PORT,
                    audioPort = Wire.DEFAULT_AUDIO_PORT,
                    isRelay = config.relayEnabled,
                )
                beaconSocket?.let { sendBeaconPacket(it, WireCodec.encodeBeacon(beacon), address) }
            }
        }
    }

    private fun handleNsdPeer(peer: NsdDiscovery.NsdPeer) {
        if (!running || peer.peerId == config.nodeId) return
        if (config.nodeId < peer.peerId && peer.controlPort in 1..65535) {
            ensureConnection(peer.host, peer.controlPort, peer.peerId)
        }
    }

    private fun sendBeaconPacket(socket: DatagramSocket, bytes: ByteArray, target: InetAddress) {
        synchronized(sendLock) {
            runCatching {
                socket.send(DatagramPacket(bytes, bytes.size, target, Wire.DEFAULT_BEACON_PORT))
            }
        }
    }

    private fun collectBroadcastTargets(): List<InetAddress> {
        val targets = ArrayList<InetAddress>(4)
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (interfaceAddress in iface.interfaceAddresses) {
                    val ip = interfaceAddress.address
                    if (ip !is Inet4Address) continue
                    var broadcast = interfaceAddress.broadcast
                    if (broadcast == null) {
                        val prefix = interfaceAddress.networkPrefixLength.toInt()
                        if (prefix in 1..30) broadcast = computeBroadcast(ip, prefix)
                    }
                    if (broadcast != null && !targets.contains(broadcast)) targets.add(broadcast)
                }
            }
        }
        return targets
    }

    private fun computeBroadcast(ip: Inet4Address, prefixLength: Int): Inet4Address? {
        val raw = ip.address
        val value = ((raw[0].toInt() and 0xFF) shl 24) or
            ((raw[1].toInt() and 0xFF) shl 16) or
            ((raw[2].toInt() and 0xFF) shl 8) or
            (raw[3].toInt() and 0xFF)
        val mask = (-1 shl (32 - prefixLength))
        val broadcast = value or mask.inv()
        val bytes = byteArrayOf(
            ((broadcast ushr 24) and 0xFF).toByte(),
            ((broadcast ushr 16) and 0xFF).toByte(),
            ((broadcast ushr 8) and 0xFF).toByte(),
            (broadcast and 0xFF).toByte(),
        )
        return runCatching { InetAddress.getByAddress(bytes) as? Inet4Address }.getOrNull()
    }

    // -------------------------------------------------------- control channel

    private fun launchControlAcceptLoop(ioScope: CoroutineScope, server: ServerSocket) {
        ioScope.launch {
            while (isActive && running) {
                val client = try {
                    server.accept()
                } catch (_: Throwable) {
                    if (!running) break
                    emit(TransportEvent.Error("Control listener stopped; restart the session"))
                    break
                }
                ioScope.launch {
                    handleConnection(client, initiatedByUs = false, expectedPeerId = null)
                }
            }
        }
    }

    private fun ensureConnection(host: String, port: Int, expectedPeerId: String) {
        val ioScope = scope ?: return
        if (!running || sessions.containsKey(expectedPeerId)) return
        if (!connecting.add(expectedPeerId)) return
        ioScope.launch {
            try {
                val socket = Socket()
                try {
                    socket.tcpNoDelay = true
                    socket.keepAlive = true
                    socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    handleConnection(socket, initiatedByUs = true, expectedPeerId = expectedPeerId)
                } catch (t: Throwable) {
                    runCatching { socket.close() }
                    if (t is CancellationException) throw t
                }
            } finally {
                connecting.remove(expectedPeerId)
            }
        }
    }

    private suspend fun handleConnection(
        socket: Socket,
        initiatedByUs: Boolean,
        expectedPeerId: String?,
    ) {
        val ioScope = scope
        if (ioScope == null) {
            runCatching { socket.close() }
            return
        }
        val session = PeerSession(socket, initiatedByUs)
        var registered = false
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS

            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = BufferedOutputStream(socket.getOutputStream())

            // Both sides send HELLO first, then read the peer's HELLO: no deadlock.
            val hello = ControlMessage.Hello(
                nodeId = config.nodeId,
                name = config.displayName,
                audioPort = Wire.DEFAULT_AUDIO_PORT,
                isRelay = config.relayEnabled,
            )
            WireCodec.writeTcpFrame(output, WireCodec.encodeControl(hello))

            val firstPayload = WireCodec.readTcpFrame(input)
            val remoteHello = WireCodec.decodeControl(firstPayload) as? ControlMessage.Hello
                ?: throw IOException("Expected HELLO")
            if (remoteHello.nodeId == config.nodeId) throw IOException("Reflected connection to self")
            if (expectedPeerId != null && remoteHello.nodeId != expectedPeerId) {
                throw IOException("Peer identity mismatch")
            }

            socket.soTimeout = 0
            val remoteHost = socket.inetAddress?.hostAddress ?: throw IOException("Missing peer address")
            val remoteAudioPort = remoteHello.audioPort.takeIf { it in 1..65535 } ?: Wire.DEFAULT_AUDIO_PORT

            session.peer = PeerInfo(
                id = remoteHello.nodeId,
                name = remoteHello.name.ifBlank { "Rider" },
                host = remoteHost,
                controlPort = Wire.DEFAULT_CONTROL_PORT,
                audioPort = remoteAudioPort,
                transport = mode,
                isRelay = remoteHello.isRelay,
            )
            session.audioAddress = InetSocketAddress(remoteHost, remoteAudioPort)
            // With the lower UUID dialing, the canonical session is the one initiated
            // by the lower node. Both sides compute the same answer.
            session.canonical = initiatedByUs == (config.nodeId < remoteHello.nodeId)

            if (!registerSession(session)) {
                session.close()
                return
            }
            registered = true
            session.lastSeenMs = SystemClock.elapsedRealtime()

            val writerJob = ioScope.launch { writerLoop(session, output) }
            val pingerJob = ioScope.launch { pingerLoop(session) }
            try {
                readerLoop(session, input)
            } finally {
                writerJob.cancel()
                pingerJob.cancel()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Handshake failure, normal EOF, or socket closed by stop().
        } finally {
            session.close()
            if (registered) unregisterSession(session)
        }
    }

    private suspend fun writerLoop(session: PeerSession, output: OutputStream) {
        try {
            while (currentCoroutineContext().isActive && !session.closed) {
                val payload = session.writeQueue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                WireCodec.writeTcpFrame(output, payload)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            session.close()
        }
    }

    private suspend fun pingerLoop(session: PeerSession) {
        try {
            while (currentCoroutineContext().isActive && !session.closed) {
                delay(PING_INTERVAL_MS)
                if (SystemClock.elapsedRealtime() - session.lastSeenMs > SESSION_TIMEOUT_MS) {
                    session.close()
                    break
                }
                session.offer(ControlMessage.Ping)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            session.close()
        }
    }

    private fun readerLoop(session: PeerSession, input: DataInputStream) {
        while (!session.closed) {
            val payload = WireCodec.readTcpFrame(input) // throws at EOF / close
            session.lastSeenMs = SystemClock.elapsedRealtime()
            val message = WireCodec.decodeControl(payload) ?: continue
            if (!handleControlMessage(session, message)) break
        }
    }

    /** @return false when the session should be closed. */
    private fun handleControlMessage(session: PeerSession, message: ControlMessage): Boolean {
        when (message) {
            ControlMessage.Ping -> session.offer(ControlMessage.Pong)
            ControlMessage.Pong -> Unit
            is ControlMessage.TalkState -> emit(TransportEvent.PeerTalking(session.peer.id, message.talking))
            is ControlMessage.MuteState -> emit(TransportEvent.PeerMuted(session.peer.id, message.muted))
            is ControlMessage.PeerJoined -> handleRelayPeerJoined(session, message)
            is ControlMessage.PeerLeft -> handleRelayPeerLeft(session, message)
            ControlMessage.Bye -> return false
            is ControlMessage.Hello -> Unit
        }
        return true
    }

    private fun registerSession(session: PeerSession): Boolean {
        val remoteId = session.peer.id
        var replaced: PeerSession? = null
        synchronized(sessionsLock) {
            val existing = sessions[remoteId]
            if (existing == null && config.maxPeers > 0 && sessions.size >= config.maxPeers) {
                // Pillion 1-to-1 mode: one partner only. Extra riders must switch
                // their session to Group Ride to join a mesh/relay.
                return false
            }
            if (existing != null && existing !== session) {
                if (session.canonical && !existing.canonical) {
                    sessions[remoteId] = session
                    replaced = existing
                } else {
                    return false
                }
            } else {
                sessions[remoteId] = session
            }
        }
        replaced?.close()

        if (config.relayEnabled) {
            // Relay host: teach the new client about existing riders, and existing
            // riders about the newcomer.
            val others = sessions.values.filter { it !== session && it.peer.id != remoteId }
            for (other in others) {
                session.offer(ControlMessage.PeerJoined(other.peer.id, other.peer.name, other.peer.isRelay))
                other.offer(ControlMessage.PeerJoined(remoteId, session.peer.name, session.peer.isRelay))
            }
        }

        emit(TransportEvent.PeerConnected(session.peer))
        return true
    }

    private fun unregisterSession(session: PeerSession) {
        val peerId = session.peer.id
        var removed = false
        synchronized(sessionsLock) {
            if (sessions[peerId] === session) {
                sessions.remove(peerId)
                removed = true
            }
        }
        if (!removed) return

        if (config.relayEnabled) {
            val left = ControlMessage.PeerLeft(peerId)
            for (other in sessions.values) if (other !== session) other.offer(left)
        }

        // If this was our relay hub, all riders learned through it are gone too.
        val removedVirtual = ArrayList<PeerInfo>()
        for (virtual in virtualPeers.values) {
            if (virtual.viaRelayId == peerId && virtualPeers.remove(virtual.id, virtual)) {
                removedVirtual.add(virtual)
            }
        }

        if (running) {
            emit(TransportEvent.PeerDisconnected(peerId))
            for (virtual in removedVirtual) emit(TransportEvent.PeerDisconnected(virtual.id))
        }
    }

    private fun handleRelayPeerJoined(session: PeerSession, message: ControlMessage.PeerJoined) {
        // Only a relay host may announce other riders, and only to non-host clients.
        if (config.relayEnabled || !session.peer.isRelay) return
        if (message.peerId == config.nodeId || message.peerId == session.peer.id) return
        if (sessions.containsKey(message.peerId) || virtualPeers.containsKey(message.peerId)) return

        val host = session.peer
        val virtual = PeerInfo(
            id = message.peerId,
            name = message.name.ifBlank { "Rider" },
            host = host.host,
            controlPort = host.controlPort,
            audioPort = host.audioPort,
            transport = mode,
            isRelay = message.isRelay,
            viaRelayId = host.id,
        )
        if (virtualPeers.putIfAbsent(virtual.id, virtual) == null) {
            emit(TransportEvent.PeerConnected(virtual))
        }
    }

    private fun handleRelayPeerLeft(session: PeerSession, message: ControlMessage.PeerLeft) {
        val virtual = virtualPeers[message.peerId] ?: return
        if (virtual.viaRelayId != session.peer.id) return
        if (virtualPeers.remove(message.peerId, virtual)) {
            emit(TransportEvent.PeerDisconnected(message.peerId))
        }
    }

    private fun findHubSession(): PeerSession? {
        for (session in sessions.values) {
            if (!session.closed && session.peer.isRelay) return session
        }
        return null
    }

    // ------------------------------------------------------------ audio plane

    private fun launchAudioReceiveLoop(ioScope: CoroutineScope, socket: DatagramSocket) {
        ioScope.launch {
            val buffer = ByteArray(2048)
            val samples = ShortArray(Wire.MAX_SAMPLES_PER_PACKET)
            while (isActive && running) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: Throwable) {
                    if (!running) break
                    delay(100)
                    continue
                }

                val decoded = WireCodec.decodeAudio(packet.data, packet.length, samples) ?: continue
                val sender = sessions[decoded.senderId]
                if (sender != null) sender.lastSeenMs = SystemClock.elapsedRealtime()

                // Forward to the engine before mutating flags; samples is reused next packet,
                // and the engine's jitter buffer copies it synchronously.
                sink?.onAudioFrame(decoded.senderId, decoded.sequence, decoded.flags, samples, decoded.sampleCount)

                // Pillion fast path (maxPeers == 1) never relays: host and client
                // exchange direct unicast frames, so skip fan-out/flag mutation.
                if (config.relayEnabled && config.maxPeers != 1 && sender != null && (decoded.flags and Wire.FLAG_RELAYED) == 0) {
                    // Mark as relayed in the header (byte offset 3) and fan out to everyone else.
                    packet.data[3] = (decoded.flags or Wire.FLAG_RELAYED).toByte()
                    for (other in sessions.values) {
                        if (other === sender || other.closed) continue
                        synchronized(sendLock) {
                            runCatching {
                                socket.send(DatagramPacket(packet.data, packet.length, other.audioAddress))
                            }
                        }
                    }
                }
            }
            if (running) emit(TransportEvent.Error("Audio receiver stopped unexpectedly; restart the session"))
        }
    }

    private fun sendAudioToSession(socket: DatagramSocket, session: PeerSession, payload: ByteArray) {
        if (session.closed) return
        synchronized(sendLock) {
            runCatching {
                socket.send(DatagramPacket(payload, payload.size, session.audioAddress))
            }
        }
    }

    private fun emit(event: TransportEvent) {
        _events.tryEmit(event)
    }

    private companion object {
        const val BEACON_INTERVAL_MS = 1_200L
        const val FIRST_BEACON_GAP_MS = 250L
        const val UNICAST_REPLY_INTERVAL_MS = 1_000L
        const val CONNECT_TIMEOUT_MS = 1_200
        const val HANDSHAKE_TIMEOUT_MS = 3_500
        const val PING_INTERVAL_MS = 2_000L
        const val SESSION_TIMEOUT_MS = 9_000L
        const val WRITE_QUEUE_CAPACITY = 64
        const val DSCP_EF = 0xB8
    }
}
