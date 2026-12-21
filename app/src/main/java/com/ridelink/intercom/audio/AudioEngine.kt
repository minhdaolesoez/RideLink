package com.ridelink.intercom.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.ridelink.intercom.audio.dsp.AudioProcessorChain
import com.ridelink.intercom.audio.dsp.DspConfig
import com.ridelink.intercom.audio.dsp.NoiseGate
import com.ridelink.intercom.audio.dsp.SidetoneMode
import com.ridelink.intercom.transport.JitterBuffer
import com.ridelink.intercom.transport.Wire
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Full-duplex low-latency audio engine:
 *
 *  Capture thread  : AudioRecord (VOICE_COMMUNICATION, 16 kHz PCM16, 20 ms)
 *                    -> AudioProcessorChain (TX) -> callback.onTxFrame
 *  Network threads : transport -> submitRxFrame -> per-peer JitterBuffer
 *  Playback thread : pull all jitter buffers -> integer mix bus -> per-peer
 *                    gain/mute -> RX limiter -> AudioTrack (LOW_LATENCY)
 *
 * The capture and playback threads never allocate per frame. Both run at
 * THREAD_PRIORITY_URGENT_AUDIO. Hardware AEC/NS are attached to the record
 * session; AEC is enabled only while the speakerphone route is active.
 */
class AudioEngine(
    context: Context,
    private val callbacks: Callback,
    /** Pillion 1-to-1 fast path: tight 20–40 ms adaptive jitter buffer, short spurt drain. */
    private val pillionFastPath: Boolean = false,
) {
    interface Callback {
        /** Called on the capture thread. [samples] is reused after returning: copy before keeping. */
        fun onTxFrame(samples: ShortArray, count: Int, flags: Int)

        /** Called when the effective transmit state changes (VOX gate, PTT, latch, focus). */
        fun onTalkingChanged(talking: Boolean)

        /** Called on the main thread if a capture/playback loop dies unexpectedly. */
        fun onEngineError(message: String)
    }

    private inner class PeerSlot(val peerId: String) {
        val buffer: JitterBuffer = if (pillionFastPath) JitterBuffer.pillion() else JitterBuffer(initialDepthFrames = 2)
        @Volatile
        var gain: Float = 1f
        @Volatile
        var muted: Boolean = false
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val routeController = AudioRouteController(appContext)
    private val chain = AudioProcessorChain()

    private val _metrics = MutableStateFlow(AudioMetrics())
    val metrics: StateFlow<AudioMetrics> = _metrics.asStateFlow()

    private val _route = MutableStateFlow(AudioRouteState())
    val route: StateFlow<AudioRouteState> = _route.asStateFlow()

    private val lifecycleLock = Any()
    private val effectsLock = Any()
    private val slotsLock = Any()
    private val slots = ArrayList<PeerSlot>()

    @Volatile
    private var dspConfig: DspConfig = DspConfig.DEFAULT

    @Volatile
    private var micControl: MicControl = MicControl()

    @Volatile
    private var running: Boolean = false

    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var recordThread: Thread? = null
    private var playbackThread: Thread? = null

    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    @Volatile
    private var aecAvailable: Boolean = false

    @Volatile
    private var nsAvailable: Boolean = false

    private var txSequence: Int = 0

    // Bleed guard input: true while any remote peer's audio is being played.
    @Volatile
    private var remoteActiveForBleed: Boolean = false

    // Local sidetone: last processed TX frame copied to the playback loop.
    private val sidetoneLock = Any()
    private val sidetoneFrame = ShortArray(AudioSpec.FRAME_SAMPLES)

    @Volatile
    private var sidetoneEnabled: Boolean = false

    private var chainReleased: Boolean = false

    // Telemetry written by the playback thread, published by the capture thread.
    @Volatile private var rxLevelDb: Float = AudioProcessorChain.MIN_LEVEL_DB
    @Volatile private var rxActivePeers: Int = 0
    @Volatile private var rxJitterMs: Int = 0
    @Volatile private var rxUnderruns: Long = 0L
    @Volatile private var rxLimiterReductionDb: Float = 0f

    val isRunning: Boolean get() = running

    // ------------------------------------------------------------- lifecycle

    /**
     * Opens audio devices and starts both audio threads.
     * Throws IllegalStateException / SecurityException if audio cannot start.
     */
    @SuppressLint("MissingPermission")
    fun start(config: DspConfig) {
        synchronized(lifecycleLock) {
            if (running) return
            val sanitized = config.sanitized()
            dspConfig = sanitized
            chain.updateConfig(sanitized)
            sidetoneEnabled = sanitized.sidetone == SidetoneMode.SUBTLE
            txSequence = 0
            rxLevelDb = AudioProcessorChain.MIN_LEVEL_DB
            rxActivePeers = 0
            rxJitterMs = 0
            rxUnderruns = 0L
            rxLimiterReductionDb = 0f
            remoteActiveForBleed = false
            synchronized(sidetoneLock) { sidetoneFrame.fill(0) }
            synchronized(slotsLock) { slots.clear() }

            routeController.onRouteChanged = { state ->
                _route.value = state
                updateAecEnabled()
                chain.setBtScoActive(state.isBtSco)
            }

            var newRecord: AudioRecord? = null
            var newTrack: AudioTrack? = null
            try {
                routeController.start()
                _route.value = routeController.routeState
                chain.setBtScoActive(routeController.routeState.isBtSco)

                newRecord = buildAudioRecord()
                newTrack = buildAudioTrack()

                attachEffects(newRecord.audioSessionId)
                newRecord.startRecording()
                check(newRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    "AudioRecord did not enter the recording state"
                }
                newTrack.play()

                record = newRecord
                track = newTrack
                running = true
                recordThread = Thread({ captureLoop(newRecord) }, "RideLink-Capture").also { it.start() }
                playbackThread = Thread({ playbackLoop(newTrack) }, "RideLink-Playback").also { it.start() }
            } catch (t: Throwable) {
                running = false
                releaseEffects()
                runCatching { newRecord?.release() }
                runCatching { newTrack?.release() }
                record = null
                track = null
                routeController.onRouteChanged = null
                runCatching { routeController.stop() }
                throw t
            }
        }
    }

    fun stop() {
        val oldRecord: AudioRecord?
        val oldTrack: AudioTrack?
        val oldRecordThread: Thread?
        val oldPlaybackThread: Thread?
        synchronized(lifecycleLock) {
            if (!running && record == null && track == null) {
                // start() failed before threads were created: still free native RNNoise state.
                if (!chainReleased) {
                    chainReleased = true
                    chain.release()
                }
                return
            }
            running = false
            oldRecord = record
            oldTrack = track
            oldRecordThread = recordThread
            oldPlaybackThread = playbackThread
        }

        // Unblock the worker threads before joining them.
        runCatching { oldRecord?.stop() }
        runCatching {
            oldTrack?.pause()
            oldTrack?.flush()
            oldTrack?.stop()
        }
        runCatching { oldRecordThread?.join(700) }
        runCatching { oldPlaybackThread?.join(700) }

        synchronized(lifecycleLock) {
            releaseEffects()
            runCatching { oldRecord?.release() }
            runCatching { oldTrack?.release() }
            record = null
            track = null
            recordThread = null
            playbackThread = null
            remoteActiveForBleed = false
            synchronized(sidetoneLock) { sidetoneFrame.fill(0) }
            routeController.onRouteChanged = null
            runCatching { routeController.stop() }
            synchronized(slotsLock) { slots.clear() }
            if (!chainReleased) {
                chainReleased = true
                chain.release()
            }
            _route.value = AudioRouteState()
            _metrics.value = AudioMetrics()
        }
    }

    // ---------------------------------------------------------------- control

    fun setMicControl(control: MicControl) {
        micControl = control
    }

    fun updateDspConfig(config: DspConfig) {
        val sanitized = config.sanitized()
        dspConfig = sanitized
        sidetoneEnabled = sanitized.sidetone == SidetoneMode.SUBTLE
        chain.updateConfig(sanitized)
        synchronized(effectsLock) {
            if (running && noiseSuppressor != null) {
                runCatching { noiseSuppressor?.enabled = sanitized.hardwareNoiseSuppression && nsAvailable }
            }
        }
    }

    fun setSpeakerphonePreferred(preferSpeaker: Boolean) {
        routeController.setPreferSpeaker(preferSpeaker)
    }

    // ------------------------------------------------------- peer audio slots

    /** Registers a remote peer before its audio starts arriving. */
    fun addPeer(peerId: String) {
        synchronized(slotsLock) {
            if (findSlotLocked(peerId) == null) slots.add(PeerSlot(peerId))
        }
    }

    /** Removes a peer and its jitter buffer; late packets for it are ignored. */
    fun removePeer(peerId: String) {
        synchronized(slotsLock) {
            val index = indexOfSlotLocked(peerId)
            if (index >= 0) slots.removeAt(index)
        }
    }

    fun setPeerGain(peerId: String, gain: Float) {
        synchronized(slotsLock) {
            findSlotLocked(peerId)?.gain = gain.coerceIn(0f, 2f)
        }
    }

    fun setPeerMuted(peerId: String, muted: Boolean) {
        synchronized(slotsLock) {
            findSlotLocked(peerId)?.muted = muted
        }
    }

    /**
     * Network-thread entry point. Frames for unknown peers are dropped so late
     * datagrams after a disconnect cannot recreate playback state.
     */
    fun submitRxFrame(senderId: String, sequence: Int, flags: Int, samples: ShortArray, count: Int) {
        if (count != AudioSpec.FRAME_SAMPLES) return
        val slot = synchronized(slotsLock) { findSlotLocked(senderId) } ?: return
        slot.buffer.push(sequence, samples, 0, flags)
    }

    // ------------------------------------------------------------ audio loops

    private fun captureLoop(audioRecord: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val frame = ShortArray(AudioSpec.FRAME_SAMPLES)
        var txWasSending = false
        var talkingReported = false
        var frameCounter = 0

        while (running) {
            val read = try {
                audioRecord.read(frame, 0, AudioSpec.FRAME_SAMPLES, AudioRecord.READ_BLOCKING)
            } catch (t: Throwable) {
                if (running) reportError("Microphone read failed: ${t.message ?: t.javaClass.simpleName}")
                break
            }
            if (read != AudioSpec.FRAME_SAMPLES) {
                if (read < 0) {
                    if (running) reportError("Microphone read error ($read)")
                    break
                }
                continue
            }

            val control = micControl
            val mode = control.talkMode
            val forcedOpen = !control.micMuted && (
                (mode == TalkMode.PTT && control.pttPressed) ||
                    (mode == TalkMode.LATCH && control.latchOn)
                )

            val gateMode = when {
                control.micMuted -> NoiseGate.Mode.FORCE_CLOSED
                mode == TalkMode.VOX -> NoiseGate.Mode.AUTO
                forcedOpen -> NoiseGate.Mode.FORCE_OPEN
                else -> NoiseGate.Mode.FORCE_CLOSED
            }

            chain.processTx(
                frame = frame,
                offset = 0,
                count = AudioSpec.FRAME_SAMPLES,
                mode = gateMode,
                remoteActive = remoteActiveForBleed,
            )
            if (sidetoneEnabled) {
                synchronized(sidetoneLock) {
                    System.arraycopy(frame, 0, sidetoneFrame, 0, AudioSpec.FRAME_SAMPLES)
                }
            }

            val wantsToTalk = when (mode) {
                TalkMode.VOX -> !control.micMuted && chain.gateOpen
                TalkMode.PTT, TalkMode.LATCH -> forcedOpen
            }
            val sending = wantsToTalk && running && routeController.audioFocusHeld

            if (sending) {
                val flags = if (!txWasSending) Wire.FLAG_START_OF_SPURT else 0
                callbacks.onTxFrame(frame, AudioSpec.FRAME_SAMPLES, flags)
                txSequence++
            }
            txWasSending = sending

            if (talkingReported != sending) {
                talkingReported = sending
                callbacks.onTalkingChanged(sending)
            }

            // ~25 Hz telemetry is smooth for meters without flooding Compose.
            if (frameCounter and 1 == 0) publishMetrics(sending)
            frameCounter++
        }
    }

    private fun playbackLoop(audioTrack: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val mix = IntArray(AudioSpec.FRAME_SAMPLES)
        val temp = ShortArray(AudioSpec.FRAME_SAMPLES)
        val sidetoneScratch = ShortArray(AudioSpec.FRAME_SAMPLES)
        val out = ShortArray(AudioSpec.FRAME_SAMPLES)

        while (running) {
            mix.fill(0)
            var active = 0
            var maxDelay = 0
            var underruns = 0L

            synchronized(slotsLock) {
                for (index in 0 until slots.size) {
                    val slot = slots[index]
                    val result = slot.buffer.pull(temp, 0)
                    if (result != JitterBuffer.PullResult.IDLE) {
                        active++
                        if (slot.buffer.targetDelayMs > maxDelay) maxDelay = slot.buffer.targetDelayMs
                        if (!slot.muted) {
                            val gain = slot.gain
                            if (gain > 0.0001f) {
                                for (i in 0 until AudioSpec.FRAME_SAMPLES) {
                                    mix[i] += (temp[i] * gain).toInt()
                                }
                            }
                        }
                    }
                    underruns += slot.buffer.underrunEvents
                }
            }

            // Partner audio is in the playback path: engage the same-bike bleed
            // guard on our mic even if the user locally muted that peer.
            remoteActiveForBleed = active > 0

            // Local sidetone for closed IEM / helmet users at a subtle -24 dB.
            // Skipped on speakerphone to avoid acoustic feedback.
            if (sidetoneEnabled && !routeController.isSpeakerRoute) {
                synchronized(sidetoneLock) {
                    System.arraycopy(sidetoneFrame, 0, sidetoneScratch, 0, AudioSpec.FRAME_SAMPLES)
                }
                for (i in 0 until AudioSpec.FRAME_SAMPLES) {
                    mix[i] += (sidetoneScratch[i] * SIDETONE_GAIN).toInt()
                }
            }

            chain.processRxMix(mix, out, 0, AudioSpec.FRAME_SAMPLES)
            val levelDb = rmsDb(out)

            val written = try {
                // Blocking write paces this loop to the 20 ms frame period.
                audioTrack.write(out, 0, AudioSpec.FRAME_SAMPLES, AudioTrack.WRITE_BLOCKING)
            } catch (t: Throwable) {
                if (running) reportError("Playback write failed: ${t.message ?: t.javaClass.simpleName}")
                break
            }
            if (written < 0) {
                if (running) reportError("Playback write error ($written)")
                break
            }

            rxLevelDb = levelDb
            rxActivePeers = active
            rxJitterMs = maxDelay
            rxUnderruns = underruns
            rxLimiterReductionDb = chain.rxLimiterReductionDb
        }
    }

    private fun publishMetrics(talking: Boolean) {
        val control = micControl
        _metrics.value = AudioMetrics(
            inputDb = chain.inputLevelDb,
            outputDb = rxLevelDb,
            gateOpen = chain.gateOpen,
            gateGainDb = chain.gateGainDb,
            compressorReductionDb = chain.compressorReductionDb,
            txLimiterReductionDb = chain.txLimiterReductionDb,
            rxLimiterReductionDb = rxLimiterReductionDb,
            talking = talking,
            micMuted = control.micMuted,
            activeRxPeers = rxActivePeers,
            jitterDelayMs = rxJitterMs,
            underruns = rxUnderruns,
            hardwareAecAvailable = aecAvailable,
            hardwareNsAvailable = nsAvailable,
            vadScore = chain.vadScore,
            rnnoiseActive = chain.rnnoiseActive,
            rnnoiseAvailable = chain.rnnoiseAvailable,
            bleedDucking = chain.bleedDucking,
            bleedDuckReductionDb = chain.bleedDuckReductionDb,
            hornTamerReductionDb = chain.hornTamerReductionDb,
            levelerGainDb = chain.levelerGainDb,
            btScoTuningActive = chain.btScoTuningActive,
        )
    }

    // --------------------------------------------------------------- devices

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(): AudioRecord {
        val minBuffer = AudioRecord.getMinBufferSize(
            AudioSpec.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minBuffer > 0) { "AudioRecord min buffer unavailable ($minBuffer)" }
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AudioSpec.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val audioRecord = AudioRecord.Builder()
            // VOICE_COMMUNICATION enables the platform echo canceller / AGC path.
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuffer, AudioSpec.FRAME_BYTES * 4))
            .build()
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            audioRecord.release()
            error("AudioRecord could not be initialised")
        }
        return audioRecord
    }

    private fun buildAudioTrack(): AudioTrack {
        val minBuffer = AudioTrack.getMinBufferSize(
            AudioSpec.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minBuffer > 0) { "AudioTrack min buffer unavailable ($minBuffer)" }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AudioSpec.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        // Two frames of buffer keeps queueing delay low while still absorbing
        // scheduling jitter; the blocking write paces the playback thread.
        val bufferBytes = maxOf(minBuffer, AudioSpec.FRAME_BYTES * 2)
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
            audioTrack.release()
            error("AudioTrack could not be initialised")
        }
        return audioTrack
    }

    private fun attachEffects(sessionId: Int) {
        synchronized(effectsLock) {
            echoCanceler = runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    AcousticEchoCanceler.create(sessionId)?.also { it.enabled = routeController.isSpeakerRoute }
                } else {
                    null
                }
            }.getOrNull()
            aecAvailable = echoCanceler != null

            noiseSuppressor = runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    NoiseSuppressor.create(sessionId)?.also { it.enabled = dspConfig.hardwareNoiseSuppression }
                } else {
                    null
                }
            }.getOrNull()
            nsAvailable = noiseSuppressor != null
        }
    }

    private fun updateAecEnabled() {
        synchronized(effectsLock) {
            if (!running) return
            runCatching { echoCanceler?.enabled = routeController.isSpeakerRoute && aecAvailable }
        }
    }

    private fun releaseEffects() {
        synchronized(effectsLock) {
            runCatching {
                echoCanceler?.enabled = false
                echoCanceler?.release()
            }
            echoCanceler = null
            runCatching {
                noiseSuppressor?.enabled = false
                noiseSuppressor?.release()
            }
            noiseSuppressor = null
            aecAvailable = false
            nsAvailable = false
        }
    }

    private fun reportError(message: String) {
        mainHandler.post { if (running) callbacks.onEngineError(message) }
    }

    private fun indexOfSlotLocked(peerId: String): Int {
        for (i in 0 until slots.size) {
            if (slots[i].peerId == peerId) return i
        }
        return -1
    }

    private fun findSlotLocked(peerId: String): PeerSlot? {
        val index = indexOfSlotLocked(peerId)
        return if (index >= 0) slots[index] else null
    }

    private fun rmsDb(frame: ShortArray): Float {
        var sum = 0.0
        for (sample in frame) {
            val v = sample / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / frame.size)
        if (rms <= 1e-6) return AudioProcessorChain.MIN_LEVEL_DB
        return (20.0 * ln(rms) / LN_10).toFloat().coerceIn(AudioProcessorChain.MIN_LEVEL_DB, 0f)
    }

    private companion object {
        const val LN_10 = 2.302585092994046
        /** Subtle local sidetone: about -24 dBFS relative to the processed mic frame. */
        const val SIDETONE_GAIN = 0.063f
    }
}
