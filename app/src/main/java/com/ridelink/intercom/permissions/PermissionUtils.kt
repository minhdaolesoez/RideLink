package com.ridelink.intercom.permissions

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/** Runtime permission helpers for microphone, notifications, Nearby Wi-Fi, and Bluetooth. */
@Suppress("InlinedApi") // Newer permission constants are only requested behind SDK_INT checks.
object PermissionUtils {

    const val MICROPHONE = Manifest.permission.RECORD_AUDIO
    const val NOTIFICATIONS = Manifest.permission.POST_NOTIFICATIONS

    /**
     * Android 17 (API 37) gates LAN sockets and local broadcasts behind this
     * dangerous runtime permission. It is not in the compileSdk 36 constants,
     * so keep the platform string explicit. Without it the OS silently drops
     * discovery beacons and the session finds zero riders.
     */
    const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    private const val SDK_ANDROID_17 = 37

    /** All permissions RideLink may request, in a stable display order. */
    fun allRuntimePermissions(): List<String> = buildList {
        add(MICROPHONE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (Build.VERSION.SDK_INT >= SDK_ANDROID_17) {
            add(LOCAL_NETWORK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(NOTIFICATIONS)
        }
    }

    fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun hasMicrophone(context: Context): Boolean = isGranted(context, MICROPHONE)

    /**
     * True when Android will no longer show a runtime prompt for this permission
     * (the user chose "Don't allow" with don't-ask-again, or denied it repeatedly).
     * Only meaningful after at least one request has been made for the permission.
     */
    fun isPermanentlyDenied(context: Context, permission: String): Boolean =
        !isGranted(context, permission) && !shouldShowRationale(context, permission)

    private fun shouldShowRationale(context: Context, permission: String): Boolean {
        val activity = context.findActivity() ?: return true
        return ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
    }

    private fun Context.findActivity(): Activity? {
        var current: Context? = this
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }

    fun missing(context: Context): List<String> = allRuntimePermissions().filterNot { isGranted(context, it) }

    /** Permission groups shown on the onboarding screen. */
    enum class Group(val title: String, val reason: String, val required: Boolean) {
        MICROPHONE("Microphone", "Captures your voice for the intercom and enables hardware echo cancellation.", true),
        NEARBY_WIFI(
            "Nearby Wi-Fi devices",
            "Discovers riders on the same Wi-Fi LAN or hotspot via UDP beacons and NSD. " +
                "Android 17+ also requires Local Network access for LAN sockets and broadcasts.",
            false,
        ),
        NEARBY_DEVICES("Nearby devices (Bluetooth)", "Lists paired phones and opens an RFCOMM link or routes to a Bluetooth helmet headset.", false),
        NOTIFICATIONS("Notifications", "Shows the ongoing intercom notification with Mute and End controls.", false),
    }

    fun groupGranted(context: Context, group: Group): Boolean = when (group) {
        Group.MICROPHONE -> isGranted(context, MICROPHONE)
        Group.NEARBY_WIFI -> when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> true
            Build.VERSION.SDK_INT >= SDK_ANDROID_17 ->
                isGranted(context, Manifest.permission.NEARBY_WIFI_DEVICES) && isGranted(context, LOCAL_NETWORK)

            else -> isGranted(context, Manifest.permission.NEARBY_WIFI_DEVICES)
        }

        Group.NEARBY_DEVICES ->
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || (
                isGranted(context, Manifest.permission.BLUETOOTH_CONNECT) &&
                    isGranted(context, Manifest.permission.BLUETOOTH_SCAN) &&
                    isGranted(context, Manifest.permission.BLUETOOTH_ADVERTISE)
                )

        Group.NOTIFICATIONS ->
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || isGranted(context, NOTIFICATIONS)
    }
}
