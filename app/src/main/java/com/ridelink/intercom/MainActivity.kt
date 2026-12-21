package com.ridelink.intercom

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.ridelink.intercom.audio.TalkMode
import com.ridelink.intercom.service.SessionStatus
import com.ridelink.intercom.ui.IntercomViewModel
import com.ridelink.intercom.ui.PermissionGate
import com.ridelink.intercom.ui.theme.RideLinkTheme

class MainActivity : ComponentActivity() {

    private val viewModel: IntercomViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            RideLinkTheme {
                PermissionGate(
                    viewModel = viewModel,
                    onOpenAppSettings = ::openAppSettings,
                )
            }
        }
    }

    /**
     * Hardware Volume Up/Down as a PTT trigger while RideLink is on screen:
     *  - PTT mode: hold Volume Up or Down to talk, release to stop.
     *  - Latch mode: press once to toggle talk.
     *  - VOX mode: keys adjust the media volume as usual.
     * When the screen is off, the foreground service MediaSession handles a
     * paired headset's media button instead.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val controller = (application as RideLinkApp).controller
            val state = controller.uiState.value
            if (state.isActive && state.status == SessionStatus.RUNNING && state.talkMode != TalkMode.VOX) {
                if (event.repeatCount == 0) {
                    when (state.talkMode) {
                        TalkMode.PTT -> controller.setPttPressed(true)
                        TalkMode.LATCH -> controller.toggleLatch()
                        TalkMode.VOX -> Unit
                    }
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val controller = (application as RideLinkApp).controller
            val state = controller.uiState.value
            if (state.isActive && state.status == SessionStatus.RUNNING && state.talkMode != TalkMode.VOX) {
                if (state.talkMode == TalkMode.PTT) controller.setPttPressed(false)
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        runCatching { startActivity(intent) }
    }
}
