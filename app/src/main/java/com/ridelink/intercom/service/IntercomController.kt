package com.ridelink.intercom.service

import android.content.Context
import android.os.SystemClock
import com.ridelink.intercom.audio.AudioCuePlayer
import com.ridelink.intercom.audio.AudioEngine
import com.ridelink.intercom.audio.AudioMetrics
import com.ridelink.intercom.audio.AudioRouteState
import com.ridelink.intercom.audio.MicControl
import com.ridelink.intercom.audio.TalkMode
import com.ridelink.intercom.audio.dsp.DspConfig
import com.ridelink.intercom.audio.dsp.DspPreset
import com.ridelink.intercom.transport.BluetoothRfcommTransport
import com.ridelink.intercom.transport.IncomingAudioSink
import com.ridelink.intercom.transport.IntercomTransport
import com.ridelink.intercom.transport.PeerInfo
import com.ridelink.intercom.transport.TransportConfig
import com.ridelink.intercom.transport.TransportEvent
import com.ridelink.intercom.transport.TransportMode
import com.ridelink.intercom.transport.WifiLanTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Single orchestrator for an intercom session.
 *
 * Owned by [com.ridelink.intercom.RideLinkApp] so the UI and the foreground
 * service talk to the same instance. It wires together:
 *   Service -> Controller -> { AudioEngine, IntercomTransport }
 * and exposes UI state, live audio metrics, and user commands as StateFlows.
 *
 * All state mutations happen on the main dispatcher; audio and network threads
 * only touch thread-safe engine/transport entry points.
 */
class IntercomController(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = PrefsStore(appContext)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cuePlayer = AudioCuePlayer()

    private val _uiState = MutableStateFlow(initialState())
    val uiState: StateFlow<IntercomUiState> = _uiState.asStateFlow()

    private val _metrics = MutableStateFlow(AudioMetrics())
    val metrics: StateFlow<AudioMetrics> = _metrics.asStateFlow()

    @Volatile
    private var activeEngine: AudioEngine? = null

    @Volatile
    private var activeTransport: IntercomTransport? = null

    private var sessionScope: CoroutineScope? = null
    private var setupJob: Job? = null
    private var eventJob: Job? = null
    private var metricsJob: Job? = null
    private var routeJob: Job? = null
    private var refreshJob: Job? = null

    /** Incremented on every start/stop/failure; stale setup coroutines check it. */
    private var sessionGeneration: Int = 0
    private var btTargetAddress: String? = null
    private var lastPeerCueAt: Long = 0L

    private val engineCallback = object : AudioEngine.Callback {
        override fun onTxFrame(samples: ShortArray, count: Int, flags: Int) {
            activeTransport?.sendAudio(samples, count, flags)
        }

        override fun onTalkingChanged(talking: Boolean) {
            activeTransport?.sendTalkState(talking)
        }

        override fun onEngineError(message: String) {
            failSession("Audio engine error: $message")
        }
    }

    private fun initialState(): IntercomUiState {
        val config = prefs.loadDspConfig()
        val mode = prefs.lastTransport
        cuePlayer.enabled = prefs.cueEnabled
        return IntercomUiState(
            mode = mode,
            sessionMode = prefs.sessionMode,
            pillionMediaToggle = prefs.pillionMediaToggle,
            relayHost = mode == TransportMode.HOTSPOT,
            talkMode = prefs.talkMode,
            dspConfig = config,
            activePreset = DspPreset.matching(config),
            speakerPreferred = prefs.speakerPreferred,
            cueEnabled = prefs.cueEnabled,
            riderName = prefs.riderName,
            nodeId = prefs.nodeId,
        )
    }

    // ----------------------------------------------------------- session flow

    /**
     * Starts a session. For Bluetooth host role leave [bluetoothAddress] null;
     * for a Bluetooth client pass the bonded device's MAC and display name.
     */
    fun startSession(
        mode: TransportMode,
        bluetoothAddress: String? = null,
        bluetoothName: String? = null,
    ) {
        if (_uiState.value.status != SessionStatus.IDLE) return
        prefs.lastTransport = mode
        val generation = ++sessionGeneration
        btTargetAddress = bluetoothAddress.takeIf { mode == TransportMode.BLUETOOTH }
        val btHost = mode == TransportMode.BLUETOOTH && bluetoothAddress == null

        _uiState.update { state ->
            state.copy(
                status = SessionStatus.STARTING,
                mode = mode,
                relayHost = mode == TransportMode.HOTSPOT,
                peers = emptyList(),
                pttPressed = false,
                latchOn = false,
                micMuted = false,
                lastError = null,
                bluetoothDevices = emptyList(),
                bluetoothRole = when {
                    mode != TransportMode.BLUETOOTH -> BluetoothRole.NONE
                    btHost -> BluetoothRole.HOST_LISTENING
                    else -> BluetoothRole.CLIENT_CONNECTING
                },
                bluetoothTargetName = if (mode == TransportMode.BLUETOOTH) {
                    bluetoothName ?: bluetoothAddress ?: "Waiting for rider"
                } else {
                    null
                },
                statusMessage = startMessage(mode, bluetoothAddress, bluetoothName),
                audioRoute = AudioRouteState(),
            )
        }

        setupJob = appScope.launch {
            runSession(generation, mode, bluetoothAddress, bluetoothName)
        }
    }

    /** Stops the active session (if any) and waits for audio threads to wind down. */
    fun stopSession() = terminateSession(null)

    private fun startMessage(mode: TransportMode, address: String?, name: String?): String = when (mode) {
        TransportMode.WIFI_LAN -> "Starting Wi-Fi intercom — discovering riders…"
        TransportMode.HOTSPOT -> "Starting hotspot relay — other riders join in Wi-Fi LAN mode…"
        TransportMode.BLUETOOTH -> if (address != null) {
            "Connecting to ${name ?: "Bluetooth rider"}…"
        } else {
            "Starting Bluetooth host — listening for a paired rider…"
        }
    }

    private fun runningMessage(mode: TransportMode): String = when (mode) {
        TransportMode.WIFI_LAN -> "Listening on Wi-Fi — waiting for riders…"
        TransportMode.HOTSPOT -> "Hotspot relay is live — waiting for riders…"
        TransportMode.BLUETOOTH ->
            if (btTargetAddress != null) "Connecting to ${bluetoothTargetLabel()}…" else "Listening for a Bluetooth rider…"
    }

    private fun bluetoothTargetLabel(): String =
        _uiState.value.bluetoothTargetName ?: btTargetAddress ?: "Bluetooth rider"

    private suspend fun runSession(
        generation: Int,
        mode: TransportMode,
        bluetoothAddress: String?,
        bluetoothName: String?,
    ) {
        try {
            val pillion = _uiState.value.sessionMode == SessionMode.PILLION
            val engine = AudioEngine(appContext, engineCallback, pillionFastPath = pillion)
            activeEngine = engine
            engine.setMicControl(currentMicControl())
            engine.updateDspConfig(_uiState.value.dspConfig)
            engine.setSpeakerphonePreferred(_uiState.value.speakerPreferred)
            withContext(Dispatchers.IO) { engine.start(_uiState.value.dspConfig) }
            currentCoroutineContext().ensureActive()
            if (generation != sessionGeneration) {
                cleanupActiveSession()
                return
            }

            metricsJob = appScope.launch {
                engine.metrics.collect { metrics -> _metrics.value = metrics }
            }
            routeJob = appScope.launch {
                engine.route.collect { route ->
                    _uiState.update { if (it.audioRoute != route) it.copy(audioRoute = route) else it }
                }
            }

            val transport = createTransport(mode)
            activeTransport = transport
            val netScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            sessionScope = netScope

            // Subscribe before starting so the first PeerConnected event is never missed.
            eventJob = appScope.launch(start = CoroutineStart.UNDISPATCHED) {
                transport.events.collect { event -> handleTransportEvent(event) }
            }

            val config = TransportConfig(
                nodeId = prefs.nodeId,
                displayName = _uiState.value.riderName,
                relayEnabled = mode == TransportMode.HOTSPOT,
                enableNsd = mode == TransportMode.WIFI_LAN,
                // Pillion 1-to-1: accept exactly one partner; Group Ride: unlimited.
                maxPeers = if (pillion) 1 else 0,
            )
            val sink = IncomingAudioSink { senderId, sequence, flags, samples, count ->
                engine.submitRxFrame(senderId, sequence, flags, samples, count)
            }
            withContext(Dispatchers.IO) { transport.start(netScope, config, sink) }
            currentCoroutineContext().ensureActive()
            if (generation != sessionGeneration) {
                cleanupActiveSession()
                return
            }

            if (mode == TransportMode.BLUETOOTH) {
                if (bluetoothAddress != null) {
                    transport.connectToDevice(bluetoothAddress, bluetoothName ?: bluetoothAddress)
                } else {
                    transport.startListening()
                }
                refreshBluetoothDevices()
            }

            _uiState.update { state ->
                if (generation == sessionGeneration && state.status == SessionStatus.STARTING) {
                    val message = if (state.peers.isEmpty()) runningMessage(mode) else state.statusMessage
                    state.copy(status = SessionStatus.RUNNING, statusMessage = message)
                } else {
                    state
                }
            }
        } catch (ce: CancellationException) {
            cleanupActiveSession()
            throw ce
        } catch (t: Throwable) {
            cleanupActiveSession()
            if (generation == sessionGeneration) {
                sessionGeneration++
                val message = "Could not start ${mode.label}: ${t.message ?: t.javaClass.simpleName}"
                _uiState.update { state ->
                    state.copy(
                        status = SessionStatus.IDLE,
                        peers = emptyList(),
                        bluetoothDevices = emptyList(),
                        bluetoothRole = BluetoothRole.NONE,
                        bluetoothTargetName = null,
                        audioRoute = AudioRouteState(),
                        pttPressed = false,
                        latchOn = false,
                        micMuted = false,
                        statusMessage = message,
                        lastError = message,
                    )
                }
            }
        }
    }

    private fun createTransport(mode: TransportMode): IntercomTransport = when (mode) {
        TransportMode.WIFI_LAN, TransportMode.HOTSPOT -> WifiLanTransport(appContext, mode)
        TransportMode.BLUETOOTH -> BluetoothRfcommTransport(appContext)
    }

    private fun terminateSession(errorMessage: String?) {
        when (_uiState.value.status) {
            SessionStatus.IDLE -> return
            SessionStatus.STOPPING -> {
                if (errorMessage != null) {
                    _uiState.update { it.copy(lastError = errorMessage, statusMessage = errorMessage) }
                }
                return
            }
            else -> Unit
        }

        sessionGeneration++
        _uiState.update {
            it.copy(status = SessionStatus.STOPPING, pttPressed = false, latchOn = false)
        }

        appScope.launch {
            val job = setupJob
            setupJob = null
            job?.cancel()
            job?.join()
            cleanupActiveSession()
            btTargetAddress = null
            _uiState.update { state ->
                state.copy(
                    status = SessionStatus.IDLE,
                    peers = emptyList(),
                    bluetoothDevices = emptyList(),
                    bluetoothRole = BluetoothRole.NONE,
                    bluetoothTargetName = null,
                    audioRoute = AudioRouteState(),
                    pttPressed = false,
                    latchOn = false,
                    micMuted = false,
                    statusMessage = errorMessage ?: "Session ended.",
                    lastError = errorMessage,
                )
            }
        }
    }

    /**
     * Tears down active collectors, transport, and engine. Safe to call more
     * than once; runs the blocking thread joins on IO even during cancellation.
     */
    private suspend fun cleanupActiveSession() {
        eventJob?.cancel(); eventJob = null
        metricsJob?.cancel(); metricsJob = null
        routeJob?.cancel(); routeJob = null
        refreshJob?.cancel(); refreshJob = null

        val transport = activeTransport
        activeTransport = null
        val engine = activeEngine
        activeEngine = null
        val scope = sessionScope
        sessionScope = null

        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { transport?.stop() }
            scope?.cancel()
            engine?.let { runCatching { it.stop() } }
        }
        cuePlayer.release()
        _metrics.value = AudioMetrics()
    }

    private fun failSession(message: String) {
        _uiState.update { it.copy(lastError = message, statusMessage = message) }
        terminateSession(message)
    }

    // ------------------------------------------------------------- transport events

    private fun handleTransportEvent(event: TransportEvent) {
        when (event) {
            is TransportEvent.PeerConnected -> onPeerConnected(event.peer)
            is TransportEvent.PeerDisconnected -> onPeerDisconnected(event.peerId)
            is TransportEvent.PeerTalking -> updatePeer(event.peerId) { it.copy(talking = event.talking) }
            is TransportEvent.PeerMuted -> updatePeer(event.peerId) { it.copy(remoteMuted = event.muted) }
            is TransportEvent.Status -> _uiState.update { it.copy(statusMessage = event.message) }
            is TransportEvent.Error -> failSession(event.message)
        }
    }

    private fun onPeerConnected(peer: PeerInfo) {
        val existing = _uiState.value.peers.firstOrNull { it.id == peer.id }
        val engine = activeEngine
        if (existing != null) {
            _uiState.update { state ->
                state.copy(
                    peers = state.peers.map {
                        if (it.id == peer.id) {
                            it.copy(
                                name = peer.name,
                                transport = peer.transport,
                                viaRelay = peer.viaRelayId != null,
                                isRelay = peer.isRelay,
                            )
                        } else {
                            it
                        }
                    },
                    bluetoothRole = if (state.mode == TransportMode.BLUETOOTH) BluetoothRole.CONNECTED else state.bluetoothRole,
                    bluetoothTargetName = if (state.mode == TransportMode.BLUETOOTH) peer.name else state.bluetoothTargetName,
                )
            }
            return
        }

        engine?.addPeer(peer.id)
        engine?.setPeerGain(peer.id, 1f)
        engine?.setPeerMuted(peer.id, false)

        _uiState.update { state ->
            val bluetooth = state.mode == TransportMode.BLUETOOTH
            state.copy(
                peers = state.peers + peer.toUiState(),
                statusMessage = peerJoinMessage(peer),
                bluetoothRole = if (bluetooth) BluetoothRole.CONNECTED else state.bluetoothRole,
                bluetoothTargetName = if (bluetooth) peer.name else state.bluetoothTargetName,
            )
        }
        playPeerCue(AudioCuePlayer.Cue.PEER_CONNECTED)
    }

    private fun onPeerDisconnected(peerId: String) {
        val state = _uiState.value
        val peer = state.peers.firstOrNull { it.id == peerId } ?: return
        activeEngine?.removePeer(peerId)
        _uiState.update { current ->
            current.copy(
                peers = current.peers.filterNot { it.id == peerId },
                statusMessage = "${peer.name} left",
                bluetoothRole = if (current.mode == TransportMode.BLUETOOTH) {
                    if (btTargetAddress != null) BluetoothRole.CLIENT_CONNECTING else BluetoothRole.HOST_LISTENING
                } else {
                    current.bluetoothRole
                },
            )
        }
        playPeerCue(AudioCuePlayer.Cue.PEER_DISCONNECTED)
    }

    private fun peerJoinMessage(peer: PeerInfo): String = when {
        peer.viaRelayId != null -> "${peer.name} joined via relay host"
        peer.isRelay -> "Relay host ${peer.name} connected"
        else -> "${peer.name} joined"
    }

    /** Throttles connect/disconnect chimes so a hub teardown does not machine-gun beeps. */
    private fun playPeerCue(cue: AudioCuePlayer.Cue) {
        if (!_uiState.value.cueEnabled) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastPeerCueAt < 500L) return
        lastPeerCueAt = now
        cuePlayer.play(cue)
    }

    private inline fun updatePeer(peerId: String, transform: (PeerUiState) -> PeerUiState) {
        _uiState.update { state ->
            if (state.peers.none { it.id == peerId }) {
                state
            } else {
                state.copy(peers = state.peers.map { if (it.id == peerId) transform(it) else it })
            }
        }
    }

    // ----------------------------------------------------------- user controls

    fun setTransportMode(mode: TransportMode) {
        if (_uiState.value.status != SessionStatus.IDLE) return
        prefs.lastTransport = mode
        _uiState.update { it.copy(mode = mode, relayHost = mode == TransportMode.HOTSPOT) }
    }

    /** Selects Pillion 1-to-1 (two riders on one bike) or Group Ride (3+ riders). */
    fun setSessionMode(mode: SessionMode) {
        val state = _uiState.value
        if (state.status != SessionStatus.IDLE || state.sessionMode == mode) return
        prefs.sessionMode = mode
        _uiState.update {
            it.copy(
                sessionMode = mode,
                statusMessage = if (mode == SessionMode.PILLION) {
                    "Pillion 1-to-1 selected — one partner, hands-free VOX ready."
                } else {
                    "Group Ride selected — 3+ riders over Wi-Fi mesh or Hotspot relay."
                },
            )
        }
    }

    /** Pillion mode: headset single tap toggles mute instead of following talk mode. */
    fun setPillionMediaToggle(enabled: Boolean) {
        if (_uiState.value.pillionMediaToggle == enabled) return
        prefs.pillionMediaToggle = enabled
        _uiState.update { it.copy(pillionMediaToggle = enabled) }
    }

    fun setTalkMode(mode: TalkMode) {
        val state = _uiState.value
        if (state.talkMode == mode) return
        prefs.talkMode = mode
        _uiState.update { it.copy(talkMode = mode, pttPressed = false, latchOn = false) }
        applyMicControl()
    }

    /** Physical/on-screen PTT hold. Only takes effect in [TalkMode.PTT]. */
    fun setPttPressed(pressed: Boolean) {
        val state = _uiState.value
        if (state.talkMode != TalkMode.PTT) return
        if (state.pttPressed == pressed) return
        _uiState.update { it.copy(pttPressed = pressed) }
        applyMicControl()
        if (state.isActive && state.cueEnabled && !state.micMuted) {
            cuePlayer.play(if (pressed) AudioCuePlayer.Cue.PTT_DOWN else AudioCuePlayer.Cue.PTT_UP)
        }
    }

    /** Latch PTT toggle. Only takes effect in [TalkMode.LATCH]. */
    fun toggleLatch() {
        val state = _uiState.value
        if (state.talkMode != TalkMode.LATCH) return
        val newValue = !state.latchOn
        _uiState.update { it.copy(latchOn = newValue, pttPressed = false) }
        applyMicControl()
        if (state.isActive && state.cueEnabled && !state.micMuted) {
            cuePlayer.play(if (newValue) AudioCuePlayer.Cue.PTT_DOWN else AudioCuePlayer.Cue.PTT_UP)
        }
    }

    /** Hardware media button handler used by the foreground service. */
    fun handleMediaButtonKeyDown(keyCode: Int, repeatCount: Int): Boolean {
        if (repeatCount != 0) return true
        val state = _uiState.value
        if (!state.isActive) return false
        // Pillion 1-to-1 (default): one tap on HEADSETHOOK / PLAY_PAUSE toggles
        // mute/unmute regardless of the selected talk mode. Configurable in
        // Voice DSP settings.
        if (state.isPillion && state.pillionMediaToggle) {
            setMicMuted(!state.micMuted)
            return true
        }
        return when (state.talkMode) {
            TalkMode.PTT -> {
                setPttPressed(true)
                true
            }

            TalkMode.LATCH -> {
                toggleLatch()
                true
            }

            TalkMode.VOX -> false
        }
    }

    fun handleMediaButtonKeyUp(keyCode: Int, repeatCount: Int): Boolean {
        val state = _uiState.value
        if (!state.isActive) return false
        if (state.isPillion && state.pillionMediaToggle) return true
        return when (state.talkMode) {
            TalkMode.PTT -> {
                setPttPressed(false)
                true
            }

            TalkMode.LATCH -> true
            TalkMode.VOX -> false
        }
    }

    fun setMicMuted(muted: Boolean) {
        val state = _uiState.value
        if (state.micMuted == muted) return
        _uiState.update {
            it.copy(
                micMuted = muted,
                pttPressed = false,
                latchOn = false,
                statusMessage = if (muted) "Microphone muted" else "Microphone live",
            )
        }
        applyMicControl()
        activeTransport?.sendMuteState(muted)
    }

    private fun currentMicControl(): MicControl {
        val state = _uiState.value
        return MicControl(
            talkMode = state.talkMode,
            pttPressed = state.pttPressed,
            latchOn = state.latchOn,
            micMuted = state.micMuted,
        )
    }

    private fun applyMicControl() {
        activeEngine?.setMicControl(currentMicControl())
    }

    fun setDspConfig(config: DspConfig) {
        val sanitized = config.sanitized()
        _uiState.update { it.copy(dspConfig = sanitized, activePreset = DspPreset.matching(sanitized)) }
        activeEngine?.updateDspConfig(sanitized)
        prefs.saveDspConfig(sanitized)
    }

    fun applyPreset(preset: DspPreset) {
        val current = _uiState.value.dspConfig
        setDspConfig(
            preset.config.copy(
                hardwareNoiseSuppression = current.hardwareNoiseSuppression,
                rxLimiterEnabled = current.rxLimiterEnabled,
                sidetone = current.sidetone,
            ),
        )
    }

    fun setPeerMuted(peerId: String, muted: Boolean) {
        updatePeer(peerId) { it.copy(localMuted = muted) }
        activeEngine?.setPeerMuted(peerId, muted)
    }

    fun setPeerVolume(peerId: String, volume: Float) {
        val clamped = volume.coerceIn(0f, 1.5f)
        updatePeer(peerId) { it.copy(volume = clamped) }
        activeEngine?.setPeerGain(peerId, clamped)
    }

    fun setSpeakerPreferred(prefer: Boolean) {
        if (_uiState.value.speakerPreferred == prefer) return
        _uiState.update { it.copy(speakerPreferred = prefer) }
        activeEngine?.setSpeakerphonePreferred(prefer)
        prefs.speakerPreferred = prefer
    }

    fun setRiderName(name: String) {
        val cleaned = name.trim().take(24)
        if (cleaned.isEmpty()) return
        _uiState.update { it.copy(riderName = cleaned) }
        prefs.riderName = cleaned
        if (_uiState.value.isActive) {
            _uiState.update { it.copy(statusMessage = "Rider name saved — peers see it after the next session start") }
        }
    }

    fun setCueEnabled(enabled: Boolean) {
        _uiState.update { it.copy(cueEnabled = enabled) }
        cuePlayer.enabled = enabled
        prefs.cueEnabled = enabled
    }

    // ------------------------------------------------------------- Bluetooth UI

    /** Bluetooth host role: (re)start listening without dropping the session. */
    fun startBluetoothHosting() {
        when (_uiState.value.status) {
            SessionStatus.IDLE -> {
                startSession(TransportMode.BLUETOOTH)
                return
            }

            SessionStatus.RUNNING -> {
                if (_uiState.value.mode != TransportMode.BLUETOOTH) return
                btTargetAddress = null
                _uiState.update {
                    it.copy(
                        bluetoothRole = BluetoothRole.HOST_LISTENING,
                        bluetoothTargetName = null,
                        statusMessage = "Listening for a Bluetooth rider…",
                        lastError = null,
                    )
                }
                activeTransport?.startListening()
            }

            else -> Unit
        }
    }

    /**
     * Connect to a bonded Bluetooth phone. Starts a Bluetooth session if idle,
     * otherwise switches the active Bluetooth session into client mode.
     */
    fun connectBluetooth(address: String, name: String) {
        when (_uiState.value.status) {
            SessionStatus.IDLE -> {
                startSession(TransportMode.BLUETOOTH, address, name)
                return
            }

            SessionStatus.RUNNING -> {
                if (_uiState.value.mode != TransportMode.BLUETOOTH) return
                btTargetAddress = address
                _uiState.update {
                    it.copy(
                        bluetoothRole = BluetoothRole.CLIENT_CONNECTING,
                        bluetoothTargetName = name,
                        statusMessage = "Connecting to $name…",
                        lastError = null,
                    )
                }
                activeTransport?.connectToDevice(address, name)
            }

            else -> Unit
        }
    }

    /** Refreshes the bonded-device list shown in Bluetooth mode. */
    fun refreshBluetoothDevices() {
        val transport = activeTransport ?: return
        if (_uiState.value.mode != TransportMode.BLUETOOTH) return
        refreshJob?.cancel()
        refreshJob = appScope.launch {
            val devices = withContext(Dispatchers.IO) { runCatching { transport.bondedDevices() }.getOrDefault(emptyList()) }
            _uiState.update { state ->
                if (state.mode == TransportMode.BLUETOOTH) state.copy(bluetoothDevices = devices) else state
            }
        }
    }
}
