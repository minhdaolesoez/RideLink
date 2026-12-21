package com.ridelink.intercom.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.ridelink.intercom.RideLinkApp
import com.ridelink.intercom.audio.TalkMode
import com.ridelink.intercom.audio.dsp.DspConfig
import com.ridelink.intercom.audio.dsp.DspPreset
import com.ridelink.intercom.service.IntercomForegroundService
import com.ridelink.intercom.service.SessionMode
import com.ridelink.intercom.transport.TransportMode

/**
 * Thin MVVM adapter between Compose and [com.ridelink.intercom.service.IntercomController].
 * The controller survives configuration changes because it is owned by the Application;
 * the ViewModel simply exposes its flows and forwards user intents to the foreground service.
 */
class IntercomViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as RideLinkApp
    val controller = app.controller

    val uiState = controller.uiState
    val metrics = controller.metrics

    fun startSession(mode: TransportMode) {
        IntercomForegroundService.start(getApplication(), mode)
    }

    fun stopSession() {
        IntercomForegroundService.stop(getApplication())
    }

    fun setTransportMode(mode: TransportMode) = controller.setTransportMode(mode)
    fun setSessionMode(mode: SessionMode) = controller.setSessionMode(mode)
    fun setPillionMediaToggle(enabled: Boolean) = controller.setPillionMediaToggle(enabled)
    fun setTalkMode(mode: TalkMode) = controller.setTalkMode(mode)
    fun setPttPressed(pressed: Boolean) = controller.setPttPressed(pressed)
    fun toggleLatch() = controller.toggleLatch()
    fun setMicMuted(muted: Boolean) = controller.setMicMuted(muted)
    fun setPeerMuted(peerId: String, muted: Boolean) = controller.setPeerMuted(peerId, muted)
    fun setPeerVolume(peerId: String, volume: Float) = controller.setPeerVolume(peerId, volume)
    fun setDspConfig(config: DspConfig) = controller.setDspConfig(config)
    fun applyPreset(preset: DspPreset) = controller.applyPreset(preset)
    fun setSpeakerPreferred(prefer: Boolean) = controller.setSpeakerPreferred(prefer)
    fun setRiderName(name: String) = controller.setRiderName(name)
    fun setCueEnabled(enabled: Boolean) = controller.setCueEnabled(enabled)
    fun startBluetoothHosting() = controller.startBluetoothHosting()
    fun connectBluetooth(address: String, name: String) = controller.connectBluetooth(address, name)
    fun refreshBluetoothDevices() = controller.refreshBluetoothDevices()
}
