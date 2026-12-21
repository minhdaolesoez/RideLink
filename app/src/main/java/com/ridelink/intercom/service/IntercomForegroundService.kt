package com.ridelink.intercom.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import com.ridelink.intercom.MainActivity
import com.ridelink.intercom.R
import com.ridelink.intercom.RideLinkApp
import com.ridelink.intercom.transport.TransportMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the intercom alive with the screen off.
 *
 * Responsibilities:
 *  - foreground notification (microphone + connectedDevice types)
 *  - PARTIAL_WAKE_LOCK, high-performance/low-latency WifiLock, MulticastLock
 *  - MediaSession that turns a Bluetooth headset media key into PTT/latch
 *  - notification actions for Mute/Unmute and End
 *
 * The actual audio and network work lives in [IntercomController].
 */
class IntercomForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.ridelink.intercom.action.START"
        const val ACTION_STOP = "com.ridelink.intercom.action.STOP"
        const val ACTION_TOGGLE_MUTE = "com.ridelink.intercom.action.TOGGLE_MUTE"

        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_BT_ADDRESS = "extra_bt_address"
        const val EXTRA_BT_NAME = "extra_bt_name"

        private const val CHANNEL_ID = "intercom_session"
        private const val NOTIFICATION_ID = 4201

        private const val REQ_CONTENT = 100
        private const val REQ_STOP = 101
        private const val REQ_MUTE = 102

        /** Starts or re-targets the foreground intercom session. */
        fun start(
            context: Context,
            mode: TransportMode,
            bluetoothAddress: String? = null,
            bluetoothName: String? = null,
        ) {
            val intent = Intent(context, IntercomForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.name)
                bluetoothAddress?.let { putExtra(EXTRA_BT_ADDRESS, it) }
                bluetoothName?.let { putExtra(EXTRA_BT_NAME, it) }
            }
            ContextCompat.startForegroundService(context, intent)
        }

        /** Ends the session and removes the notification. */
        fun stop(context: Context) {
            val intent = Intent(context, IntercomForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
                .onFailure {
                    val stopIntent = Intent(context, IntercomForegroundService::class.java)
                    context.stopService(stopIntent)
                }
        }
    }

    private val controller: IntercomController
        get() = (application as RideLinkApp).controller

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    private var foregroundStarted = false
    private var shuttingDown = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        stateJob = serviceScope.launch {
            controller.uiState.collect { state ->
                if (!foregroundStarted) return@collect
                if (state.status == SessionStatus.IDLE) {
                    // The controller ended on its own (fatal error or external stop).
                    shutdownService()
                } else {
                    notifyState(state)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> {
                controller.stopSession()
                shutdownService()
            }

            ACTION_TOGGLE_MUTE -> {
                controller.setMicMuted(!controller.uiState.value.micMuted)
                notifyState(controller.uiState.value)
            }

            else -> Unit
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            // Without RECORD_AUDIO a microphone FGS cannot legally start.
            stopSelf()
            return
        }
        // A new explicit start can arrive before the previous stopSelf() finishes tearing down.
        shuttingDown = false

        val mode = runCatching {
            TransportMode.valueOf(intent.getStringExtra(EXTRA_MODE) ?: TransportMode.WIFI_LAN.name)
        }.getOrDefault(TransportMode.WIFI_LAN)
        val address = intent.getStringExtra(EXTRA_BT_ADDRESS)
        val name = intent.getStringExtra(EXTRA_BT_NAME)

        acquireLocks(mode)
        activateMediaSession()
        foregroundStarted = true
        startForegroundCompat(buildNotification(controller.uiState.value))

        if (controller.uiState.value.status == SessionStatus.IDLE) {
            controller.startSession(mode, address, name)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        val types = when {
            // Microphone FGS type is defined from API 30; connectedDevice from API 29.
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE

            else -> 0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, types)
    }

    private fun notifyState(state: IntercomUiState) {
        if (!foregroundStarted) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun shutdownService() {
        if (shuttingDown) return
        shuttingDown = true
        foregroundStarted = false
        releaseLocks()
        deactivateMediaSession()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        stateJob?.cancel()
        serviceScope.cancel()
        releaseLocks()
        deactivateMediaSession()
        // If the system tears the service down while a session is live, stop it cleanly.
        if (controller.uiState.value.status != SessionStatus.IDLE) {
            controller.stopSession()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ----------------------------------------------------------------- locks

    private fun acquireLocks(mode: TransportMode) {
        if (wakeLock == null) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RideLink:intercom").apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        if (mode == TransportMode.WIFI_LAN || mode == TransportMode.HOTSPOT) {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifi.createWifiLock(lockMode, "RideLink:audio").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            if (multicastLock == null) {
                multicastLock = wifi.createMulticastLock("RideLink:discovery").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseWifiLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        multicastLock = null
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        releaseWifiLocks()
    }

    // --------------------------------------------------------- media session

    private fun activateMediaSession() {
        val session = mediaSession ?: MediaSession(this, "RideLinkPTT").also { mediaSession = it }
        session.setFlags(
            MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
        )
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val keyEvent: KeyEvent = (
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    ) ?: return false

                if (keyEvent.keyCode !in MEDIA_BUTTON_KEYS) return false
                return when (keyEvent.action) {
                    KeyEvent.ACTION_DOWN -> controller.handleMediaButtonKeyDown(keyEvent.keyCode, keyEvent.repeatCount)
                    KeyEvent.ACTION_UP -> controller.handleMediaButtonKeyUp(keyEvent.keyCode, keyEvent.repeatCount)
                    else -> false
                }
            }
        })
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "RideLink intercom")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Live voice channel")
                .build(),
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE,
                )
                .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build(),
        )
        session.isActive = true
    }

    private fun deactivateMediaSession() {
        mediaSession?.let { session ->
            runCatching { session.isActive = false }
            runCatching { session.release() }
        }
        mediaSession = null
    }

    // ---------------------------------------------------------- notification

    private fun createNotificationChannel() {
        // minSdk is 26, so NotificationChannel is always available.
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: IntercomUiState): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            REQ_CONTENT,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, IntercomForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val muteIntent = PendingIntent.getService(
            this,
            REQ_MUTE,
            Intent(this, IntercomForegroundService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val muteTitle = if (state.micMuted) "Unmute mic" else "Mute mic"
        val muteIcon = if (state.micMuted) R.drawable.ic_stat_intercom else R.drawable.ic_stat_mute
        val muteAction = NotificationCompat.Action.Builder(
            IconCompat.createWithResource(this, muteIcon),
            muteTitle,
            muteIntent,
        ).build()
        val stopAction = NotificationCompat.Action.Builder(
            IconCompat.createWithResource(this, R.drawable.ic_stat_end),
            "End",
            stopIntent,
        ).build()

        val peerSummary = when {
            state.peers.isEmpty() -> "No riders yet"
            state.peers.size == 1 -> "1 rider · ${state.peers.first().name}"
            else -> "${state.peers.size} riders"
        }
        val title = "RideLink · ${state.mode.shortLabel}${if (state.relayHost) " RELAY" else ""}"
        val text = "${state.statusMessage} · $peerSummary"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_intercom)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(muteAction)
            .addAction(stopAction)
            .build()
    }

    private val MEDIA_BUTTON_KEYS = setOf(
        KeyEvent.KEYCODE_HEADSETHOOK,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
    )
}
