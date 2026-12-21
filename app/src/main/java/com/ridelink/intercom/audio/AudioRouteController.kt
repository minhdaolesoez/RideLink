package com.ridelink.intercom.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns session-level audio state:
 *  - audio focus (USAGE_VOICE_COMMUNICATION)
 *  - AudioManager.MODE_IN_COMMUNICATION
 *  - communication device routing (LE Audio / Bluetooth SCO / wired / USB / speaker)
 *  - route change callbacks so the engine can update AEC and the UI can show the route
 *
 * Routing rules (API 31+): pick the best available communication device with
 * AudioManager.setCommunicationDevice(). On API 26-30 fall back to
 * startBluetoothSco()/setSpeakerphoneOn().
 */
class AudioRouteController(context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val appContext = context.applicationContext

    private val started = AtomicBoolean(false)
    private val hasAudioFocus = AtomicBoolean(false)

    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setAcceptsDelayedFocusGain(false)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { change ->
            hasAudioFocus.set(
                change == AudioManager.AUDIOFOCUS_GAIN ||
                    change == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT ||
                    change == AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            )
        }
        .build()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = reevaluateRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = reevaluateRoute()
    }

    private val communicationDeviceListener = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        AudioManager.OnCommunicationDeviceChangedListener { device -> updateLabelForDevice(device) }
    } else {
        null
    }

    @Volatile
    var preferSpeaker: Boolean = false
        private set

    @Volatile
    var routeState: AudioRouteState = AudioRouteState()
        private set

    /** Called on the main thread whenever the output route changes. */
    @Volatile
    var onRouteChanged: ((AudioRouteState) -> Unit)? = null

    val isSpeakerRoute: Boolean get() = routeState.isSpeaker
    val audioFocusHeld: Boolean get() = hasAudioFocus.get()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val granted = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        hasAudioFocus.set(granted)
        @Suppress("DEPRECATION")
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && communicationDeviceListener != null) {
            audioManager.addOnCommunicationDeviceChangedListener(appContext.mainExecutor, communicationDeviceListener)
        }
        selectRoute()
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && communicationDeviceListener != null) {
            audioManager.removeOnCommunicationDeviceChangedListener(communicationDeviceListener)
        }
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = false
            }
        }
        @Suppress("DEPRECATION")
        runCatching { audioManager.mode = AudioManager.MODE_NORMAL }
        audioManager.abandonAudioFocusRequest(focusRequest)
        hasAudioFocus.set(false)
    }

    /** Toggles between best headset/USB route and forced speakerphone. */
    fun setPreferSpeaker(prefer: Boolean) {
        if (preferSpeaker == prefer) return
        preferSpeaker = prefer
        mainHandler.post { selectRoute() }
    }

    /** Re-evaluates the route, e.g. after a headset is plugged in. */
    fun reevaluateRoute() {
        mainHandler.post { if (started.get()) selectRoute() }
    }

    @SuppressLint("InlinedApi")
    private fun selectRoute() {
        if (!started.get()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val available = audioManager.availableCommunicationDevices
            val chosen = chooseDevice(available)
            if (chosen != null) {
                if (audioManager.communicationDevice?.type != chosen.type) {
                    audioManager.setCommunicationDevice(chosen)
                }
                updateLabelForDevice(chosen)
            } else {
                audioManager.clearCommunicationDevice()
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = true
                updateState(AudioRouteState(label = "Speaker", isSpeaker = true, isBluetooth = false))
            }
            return
        }

        // API 26-30 fallback.
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val chosen = chooseDevice(outputs)
        val hasHeadset = chosen != null && chosen.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
            chosen.type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        @Suppress("DEPRECATION")
        when {
            preferSpeaker || !hasHeadset && chosen?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> {
                runCatching {
                    audioManager.stopBluetoothSco()
                    audioManager.isBluetoothScoOn = false
                }
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = true
            }

            isBluetoothType(chosen?.type) -> {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
                runCatching {
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                }
            }

            else -> {
                runCatching {
                    @Suppress("DEPRECATION")
                    audioManager.stopBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = false
                }
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
        }
        updateLabelForDevice(chosen)
    }

    @SuppressLint("InlinedApi")
    private fun chooseDevice(devices: List<AudioDeviceInfo>): AudioDeviceInfo? {
        // Forced speakerphone wins over everything.
        if (preferSpeaker) {
            return devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        }
        val priority = intArrayOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,       // LE Audio helmet headsets
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,     // Classic Bluetooth headsets / intercoms
            AudioDeviceInfo.TYPE_WIRED_HEADSET,     // Wired IEMs with mic
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,  // Wired IEMs / aux
            AudioDeviceInfo.TYPE_USB_HEADSET,       // USB-C DAC with mic
            AudioDeviceInfo.TYPE_USB_DEVICE,        // USB DAC
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        )
        for (type in priority) {
            val match = devices.firstOrNull { it.type == type }
            if (match != null) return match
        }
        return null
    }

    @SuppressLint("InlinedApi")
    private fun updateLabelForDevice(device: AudioDeviceInfo?) {
        if (!started.get()) return
        if (device == null) {
            updateState(AudioRouteState())
            return
        }
        val label = when (device.type) {
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "LE Audio Headset"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "LE Audio Speaker"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Headset"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headset"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
            else -> device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Audio Device"
        }
        updateState(
            AudioRouteState(
                label = label,
                isSpeaker = device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER,
                isBluetooth = isBluetoothType(device.type),
                isBtSco = device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            ),
        )
    }

    @SuppressLint("InlinedApi")
    private fun isBluetoothType(type: Int?): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER

    private fun updateState(newState: AudioRouteState) {
        if (routeState != newState) {
            routeState = newState
            onRouteChanged?.invoke(newState)
        }
    }
}
