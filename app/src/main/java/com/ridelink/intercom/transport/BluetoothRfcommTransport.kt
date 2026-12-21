package com.ridelink.intercom.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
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
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Bluetooth Classic RFCOMM fallback for point-to-point intercom without Wi-Fi.
 *
 * Both roles use a secure RFCOMM socket with a RideLink-specific SPP-like UUID,
 * so phones must be paired first. After connect, both sides
 * exchange a HELLO control frame. Runtime traffic is multiplexed over the same
 * stream as [kind:1][length:2][payload] frames:
 *   kind 1 = control message (PING/PONG/TALK_STATE/MUTE_STATE/BYE)
 *   kind 2 = complete Wire audio packet
 *
 * Host role: listenUsingRfcommWithServiceRecord + accept loop.
 * Client role: createRfcommSocketToServiceRecord + auto-reconnect loop.
 */
class BluetoothRfcommTransport(context: Context) : IntercomTransport {

    override val mode: TransportMode = TransportMode.BLUETOOTH

    private inner class BtSession(val socket: BluetoothSocket) {
        lateinit var peer: PeerInfo
        val controlQueue = LinkedBlockingQueue<ByteArray>(CONTROL_QUEUE_CAPACITY)
        val audioQueue = LinkedBlockingQueue<ByteArray>(AUDIO_QUEUE_CAPACITY)

        @Volatile
        var closed: Boolean = false

        @Volatile
        var lastSeenMs: Long = SystemClock.elapsedRealtime()

        fun enqueueControl(message: ControlMessage) {
            if (closed) return
            val frame = WireCodec.frameRfcomm(Wire.RFCOMM_KIND_CONTROL, WireCodec.encodeControl(message))
            offerDropOldest(controlQueue, frame)
        }

        fun enqueueAudio(payload: ByteArray) {
            if (closed) return
            val frame = WireCodec.frameRfcomm(Wire.RFCOMM_KIND_AUDIO, payload)
            offerDropOldest(audioQueue, frame)
        }

        fun close() {
            closed = true
            runCatching { socket.close() }
        }
    }

    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val _events = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 64)
    override val events: Flow<TransportEvent> = _events.asSharedFlow()

    @Volatile
    private var running: Boolean = false
    override val isRunning: Boolean get() = running

    @Volatile
    private var config: TransportConfig = TransportConfig(nodeId = "", displayName = "")
    private var localUuid: UUID = UUID.randomUUID()
    private var ioScope: CoroutineScope? = null
    private var transportJob: Job? = null
    private var roleJob: Job? = null

    @Volatile
    private var activeSession: BtSession? = null
    @Volatile
    private var serverSocket: BluetoothServerSocket? = null
    @Volatile
    private var connectingSocket: BluetoothSocket? = null

    @Volatile
    private var lastTalkState: Boolean = false
    @Volatile
    private var lastMuteState: Boolean = false
    private var txSequence: Int = 0
    private var lastFailureNoticeAt: Long = 0L

    // ------------------------------------------------------------- lifecycle

    @Synchronized
    override fun start(scope: CoroutineScope, config: TransportConfig, sink: IncomingAudioSink) {
        check(!running) { "BluetoothRfcommTransport is already running" }
        this.config = config
        this.sink = sink
        localUuid = WireCodec.parseUuid(config.nodeId)
        txSequence = 0
        activeSession = null
        serverSocket = null
        connectingSocket = null
        lastFailureNoticeAt = 0L

        val job = SupervisorJob(scope.coroutineContext[Job])
        transportJob = job
        val newScope = CoroutineScope(scope.coroutineContext + job + Dispatchers.IO)
        ioScope = newScope
        running = true

        if (adapter == null) {
            emit(TransportEvent.Error("Bluetooth is not supported on this device"))
        }
    }

    @Synchronized
    override fun stop() {
        if (!running) return
        running = false
        roleJob?.cancel()
        roleJob = null
        closeRoleSockets()
        activeSession?.close()
        activeSession = null
        transportJob?.cancel()
        transportJob = null
        ioScope = null
        sink = null
    }

    // ----------------------------------------------------------- control API

    override fun sendAudio(samples: ShortArray, count: Int, flags: Int) {
        if (!running || count <= 0) return
        val session = activeSession ?: return
        if (session.closed) return
        if (session.audioQueue.remainingCapacity() == 0) {
            // Audio is real-time: drop the oldest queued frame rather than adding latency.
            session.audioQueue.poll()
        }
        val payload = WireCodec.encodeAudio(
            senderUuid = localUuid,
            sequence = txSequence++,
            timestampMs = SystemClock.elapsedRealtime().toInt(),
            flags = flags,
            samples = samples,
            count = count,
        )
        session.enqueueAudio(payload)
    }

    override fun sendTalkState(talking: Boolean) {
        lastTalkState = talking
        activeSession?.enqueueControl(ControlMessage.TalkState(talking))
    }

    override fun sendMuteState(muted: Boolean) {
        lastMuteState = muted
        activeSession?.enqueueControl(ControlMessage.MuteState(muted))
    }

    // --------------------------------------------------------------- roles

    @SuppressLint("MissingPermission")
    override fun connectToDevice(address: String, fallbackName: String) {
        if (!running) return
        val scope = ioScope ?: return
        cancelRole()
        emit(TransportEvent.Status("Connecting to $fallbackName…"))
        roleJob = scope.launch {
            while (isActive && running) {
                val localAdapter = adapter
                if (localAdapter == null) {
                    emitFailureOnce("Bluetooth is not supported on this device")
                    delay(RECONNECT_DELAY_MS)
                    continue
                }
                try {
                    if (!localAdapter.isEnabled) {
                        emitFailureOnce("Bluetooth is off — enable it to connect")
                        delay(RECONNECT_DELAY_MS)
                        continue
                    }
                    val device: BluetoothDevice = localAdapter.getRemoteDevice(address)
                    val socket = device.createRfcommSocketToServiceRecord(SERVICE_UUID)
                    connectingSocket = socket
                    try {
                        socket.connect()
                        runSession(socket)
                    } catch (t: Throwable) {
                        runCatching { socket.close() }
                        if (t is CancellationException) throw t
                    } finally {
                        if (connectingSocket === socket) connectingSocket = null
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    // A role switch or stop closes the socket while connect() is blocked;
                    // never report that intentional abort as a connection failure.
                    if (!isActive || !running) break
                    when (t) {
                        is SecurityException -> emitFailureOnce("Bluetooth permission missing — grant Nearby devices access")
                        is IllegalArgumentException -> {
                            emitFailureOnce("Invalid Bluetooth address")
                            break
                        }

                        else -> emitFailureOnce("Bluetooth link unavailable — retrying")
                    }
                }
                delay(RECONNECT_DELAY_MS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun startListening() {
        if (!running) return
        val scope = ioScope ?: return
        cancelRole()
        emit(TransportEvent.Status("Listening for a Bluetooth rider…"))
        roleJob = scope.launch {
            while (isActive && running) {
                val localAdapter = adapter
                if (localAdapter == null) {
                    emitFailureOnce("Bluetooth is not supported on this device")
                    delay(RECONNECT_DELAY_MS)
                    continue
                }
                var server: BluetoothServerSocket? = null
                try {
                    if (!localAdapter.isEnabled) {
                        emitFailureOnce("Bluetooth is off — enable it to listen")
                        delay(RECONNECT_DELAY_MS)
                        continue
                    }
                    server = localAdapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
                    serverSocket = server
                    val socket = server.accept()
                    runCatching { server.close() }
                    if (serverSocket === server) serverSocket = null
                    runSession(socket)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    runCatching { server?.close() }
                    if (serverSocket === server) serverSocket = null
                    // Closing the server socket during a role switch is expected, not an error.
                    if (!isActive || !running) break
                    when (t) {
                        is SecurityException -> emitFailureOnce("Bluetooth permission missing — grant Nearby devices access")
                        is IOException -> emitFailureOnce("Bluetooth listener interrupted — retrying")
                        else -> emitFailureOnce("Bluetooth listen failed — retrying")
                    }
                }
                if (!running) break
                delay(RECONNECT_DELAY_MS / 2)
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun bondedDevices(): List<BondedDevice> {
        if (!running) return emptyList()
        return try {
            adapter?.bondedDevices
                ?.map { BondedDevice(name = it.name?.takeIf { n -> n.isNotBlank() } ?: it.address, address = it.address) }
                ?.sortedBy { it.name.lowercase() }
                ?: emptyList()
        } catch (_: SecurityException) {
            emitFailureOnce("Bluetooth permission missing — grant Nearby devices access")
            emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun cancelRole() {
        roleJob?.cancel()
        roleJob = null
        closeRoleSockets()
        activeSession?.close()
        // The session's finally block clears activeSession and emits PeerDisconnected.
    }

    private fun closeRoleSockets() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { connectingSocket?.close() }
        connectingSocket = null
    }

    // ------------------------------------------------------------- session

    private suspend fun runSession(socket: BluetoothSocket) {
        val scope = ioScope ?: run {
            runCatching { socket.close() }
            return
        }
        val session = BtSession(socket)
        var registered = false
        try {
            socket.let {
                val input = DataInputStream(BufferedInputStream(it.inputStream))
                val output = BufferedOutputStream(it.outputStream)

                // Symmetric handshake: both sides send HELLO first, then read.
                val hello = ControlMessage.Hello(
                    nodeId = config.nodeId,
                    name = config.displayName,
                    audioPort = Wire.DEFAULT_AUDIO_PORT,
                    isRelay = false,
                )
                val helloFrame = WireCodec.frameRfcomm(Wire.RFCOMM_KIND_CONTROL, WireCodec.encodeControl(hello))
                output.write(helloFrame)
                output.flush()

                val (kind, payload) = WireCodec.readRfcommFrame(input)
                val remoteHello = if (kind == Wire.RFCOMM_KIND_CONTROL) {
                    WireCodec.decodeControl(payload) as? ControlMessage.Hello
                } else {
                    null
                } ?: throw IOException("Expected HELLO over RFCOMM")
                if (remoteHello.nodeId == config.nodeId) throw IOException("Connected to self")

                val remoteAddress = runCatching { it.remoteDevice.address }.getOrNull() ?: "bluetooth"
                session.peer = PeerInfo(
                    id = remoteHello.nodeId,
                    name = remoteHello.name.ifBlank { "Rider" },
                    host = remoteAddress,
                    controlPort = 0,
                    audioPort = 0,
                    transport = TransportMode.BLUETOOTH,
                    isRelay = false,
                )
                session.lastSeenMs = SystemClock.elapsedRealtime()

                val previous = activeSession
                activeSession = session
                registered = true
                if (previous != null && previous !== session) previous.close()

                // Bring the peer up to date with our current PTT/mute state.
                session.enqueueControl(ControlMessage.TalkState(lastTalkState))
                session.enqueueControl(ControlMessage.MuteState(lastMuteState))

                emit(TransportEvent.PeerConnected(session.peer))

                val writerJob = scope.launch { writerLoop(session, output) }
                val pingerJob = scope.launch { pingerLoop(session) }
                try {
                    readerLoop(session, input)
                } finally {
                    writerJob.cancel()
                    pingerJob.cancel()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Handshake failure, EOF, or socket closed during stop()/role switch.
        } finally {
            session.close()
            if (registered) {
                if (activeSession === session) activeSession = null
                if (running) emit(TransportEvent.PeerDisconnected(session.peer.id))
            }
        }
    }

    private suspend fun writerLoop(session: BtSession, output: OutputStream) {
        try {
            while (currentCoroutineContext().isActive && !session.closed) {
                val frame = session.controlQueue.poll() ?: session.audioQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                output.write(frame)
                output.flush()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            session.close()
        }
    }

    private suspend fun pingerLoop(session: BtSession) {
        try {
            while (currentCoroutineContext().isActive && !session.closed) {
                delay(PING_INTERVAL_MS)
                if (SystemClock.elapsedRealtime() - session.lastSeenMs > SESSION_TIMEOUT_MS) {
                    session.close()
                    break
                }
                session.enqueueControl(ControlMessage.Ping)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            session.close()
        }
    }

    private fun readerLoop(session: BtSession, input: DataInputStream) {
        val samples = ShortArray(Wire.MAX_SAMPLES_PER_PACKET)
        while (!session.closed) {
            val (kind, payload) = WireCodec.readRfcommFrame(input)
            session.lastSeenMs = SystemClock.elapsedRealtime()
            when (kind) {
                Wire.RFCOMM_KIND_CONTROL -> {
                    val message = WireCodec.decodeControl(payload) ?: continue
                    when (message) {
                        ControlMessage.Ping -> session.enqueueControl(ControlMessage.Pong)
                        ControlMessage.Pong -> Unit
                        is ControlMessage.TalkState -> emit(TransportEvent.PeerTalking(session.peer.id, message.talking))
                        is ControlMessage.MuteState -> emit(TransportEvent.PeerMuted(session.peer.id, message.muted))
                        ControlMessage.Bye -> return
                        else -> Unit // Relay presence is not used on point-to-point RFCOMM.
                    }
                }

                Wire.RFCOMM_KIND_AUDIO -> {
                    val decoded = WireCodec.decodeAudio(payload, payload.size, samples) ?: continue
                    if (decoded.senderId != session.peer.id) continue
                    sink?.onAudioFrame(decoded.senderId, decoded.sequence, decoded.flags, samples, decoded.sampleCount)
                }
            }
        }
    }

    // -------------------------------------------------------------- helpers

    private var sink: IncomingAudioSink? = null

    private fun emit(event: TransportEvent) {
        _events.tryEmit(event)
    }

    private fun emitFailureOnce(message: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFailureNoticeAt < FAILURE_NOTICE_INTERVAL_MS) return
        lastFailureNoticeAt = now
        emit(TransportEvent.Status(message))
    }

    private fun <T> offerDropOldest(queue: LinkedBlockingQueue<T>, value: T) {
        if (!queue.offer(value)) {
            queue.poll()
            queue.offer(value)
        }
    }

    private companion object {
        const val SERVICE_NAME = "RideLink Intercom"

        // Application-specific UUID registered in the SDP record by the host.
        val SERVICE_UUID: UUID = UUID.fromString("6f1d8a8e-5a3b-4c2e-9f1d-7b6a5c4d3e2f")

        const val RECONNECT_DELAY_MS = 1_800L
        const val PING_INTERVAL_MS = 2_000L
        const val SESSION_TIMEOUT_MS = 9_000L
        const val CONTROL_QUEUE_CAPACITY = 32
        // At 20 ms per frame this caps queued audio at 120 ms so RFCOMM stalls
        // drop stale frames instead of building latency.
        const val AUDIO_QUEUE_CAPACITY = 6
        const val FAILURE_NOTICE_INTERVAL_MS = 4_000L
    }
}
