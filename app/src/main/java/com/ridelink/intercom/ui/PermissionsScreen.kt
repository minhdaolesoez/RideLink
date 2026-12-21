package com.ridelink.intercom.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ridelink.intercom.R
import com.ridelink.intercom.permissions.PermissionUtils
import com.ridelink.intercom.ui.components.PanelCard
import com.ridelink.intercom.ui.components.StatusChip
import com.ridelink.intercom.ui.theme.RideLinkPalette

/**
 * Routes between the permission onboarding and the main screen.
 * Re-checks permissions whenever the activity resumes (e.g. back from Settings).
 */
@Composable
fun PermissionGate(
    viewModel: IntercomViewModel,
    onOpenAppSettings: () -> Unit,
) {
    val context = LocalContext.current
    var refreshKey by remember { mutableIntStateOf(0) }
    var optionalSkipped by rememberSaveable { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val missing = remember(refreshKey) { PermissionUtils.missing(context) }
    val micGranted = remember(refreshKey) { PermissionUtils.hasMicrophone(context) }
    val groups = remember(refreshKey) {
        PermissionUtils.Group.entries.associateWith { PermissionUtils.groupGranted(context, it) }
    }

    if (micGranted && (missing.isEmpty() || optionalSkipped)) {
        MainScreen(viewModel = viewModel)
    } else {
        PermissionsScreen(
            context = context,
            missing = missing,
            micGranted = micGranted,
            groups = groups,
            onPermissionsChanged = { refreshKey++ },
            onOpenAppSettings = onOpenAppSettings,
            onContinueWithoutOptional = { optionalSkipped = true },
        )
    }
}

@Composable
private fun PermissionsScreen(
    context: Context,
    missing: List<String>,
    micGranted: Boolean,
    groups: Map<PermissionUtils.Group, Boolean>,
    onPermissionsChanged: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onContinueWithoutOptional: () -> Unit,
) {
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        onPermissionsChanged()
    }
    var autoRequested by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!autoRequested && missing.isNotEmpty()) {
            autoRequested = true
            launcher.launch(missing.toTypedArray())
        }
    }
    // After a denial Android may stop showing the prompt; route the primary action
    // to App Settings instead of launching a no-op permission request.
    val permanentlyDenied = autoRequested && missing.any { PermissionUtils.isPermanentlyDenied(context, it) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF101822), RideLinkPalette.Background),
                ),
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(RideLinkPalette.PanelHigh)
                        .border(1.dp, RideLinkPalette.Stroke, RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_launcher_foreground),
                        contentDescription = null,
                        modifier = Modifier.size(60.dp),
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text("RideLink", style = MaterialTheme.typography.displaySmall, color = RideLinkPalette.TextPrimary)
                    Text(
                        "HELMET INTERCOM · OFFLINE VOICE",
                        style = MaterialTheme.typography.labelSmall,
                        color = RideLinkPalette.Accent,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Talk without a network",
                    style = MaterialTheme.typography.headlineMedium,
                    color = RideLinkPalette.TextPrimary,
                )
                Text(
                    "RideLink streams low-latency voice directly between phones over Wi-Fi LAN, " +
                        "a mobile hotspot, or Bluetooth RFCOMM. Nothing leaves your group.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = RideLinkPalette.TextSecondary,
                )
            }

            PanelCard(contentPadding = PaddingValues(0.dp)) {
                val orderedGroups = groups.entries.toList()
                orderedGroups.forEachIndexed { index, (group, granted) ->
                    PermissionRow(group = group, granted = granted)
                    if (index != orderedGroups.lastIndex) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .height(1.dp)
                                .background(RideLinkPalette.Stroke.copy(alpha = 0.6f)),
                        )
                    }
                }
            }

            if (!micGranted) {
                Text(
                    "The microphone permission is required before the intercom can start. " +
                        "If Android no longer shows the prompt, enable it from app settings.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = RideLinkPalette.Warn,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        if (missing.isEmpty()) return@Button
                        if (permanentlyDenied) {
                            onOpenAppSettings()
                        } else {
                            launcher.launch(missing.toTypedArray())
                        }
                    },
                    enabled = missing.isNotEmpty(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = RideLinkPalette.Accent,
                        contentColor = Color(0xFF1B0C00),
                        disabledContainerColor = RideLinkPalette.PanelHigh,
                        disabledContentColor = RideLinkPalette.TextMuted,
                    ),
                ) {
                    Text(
                        when {
                            missing.isEmpty() -> "All permissions granted"
                            permanentlyDenied -> "Open app settings"
                            else -> "Grant permissions"
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }

                if (!micGranted) {
                    // Once permanently denied the primary button above already opens
                    // Settings, so avoid showing a second identical button.
                    if (!permanentlyDenied) {
                        OutlinedButton(
                            onClick = onOpenAppSettings,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Text("Open app settings", color = RideLinkPalette.TextPrimary)
                        }
                    }
                } else {
                    // Optional permissions are the only ones that can be skipped.
                    TextButton(
                        onClick = onContinueWithoutOptional,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "Continue without optional permissions",
                            color = RideLinkPalette.TextSecondary,
                        )
                    }
                }
            }

            Text(
                "No account, no cloud relay, no analytics. Voice is processed on-device and sent only " +
                    "to riders on your local link. Optional permissions can be granted later in Android Settings.",
                style = MaterialTheme.typography.bodySmall,
                color = RideLinkPalette.TextMuted,
            )
        }
    }
}

@Composable
private fun PermissionRow(group: PermissionUtils.Group, granted: Boolean) {
    val icon: ImageVector = when (group) {
        PermissionUtils.Group.MICROPHONE -> Icons.Rounded.Mic
        PermissionUtils.Group.NEARBY_WIFI -> Icons.Rounded.Wifi
        PermissionUtils.Group.NEARBY_DEVICES -> Icons.Rounded.Bluetooth
        PermissionUtils.Group.NOTIFICATIONS -> Icons.Rounded.Notifications
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(RideLinkPalette.PanelHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (granted) RideLinkPalette.Ok else RideLinkPalette.TextSecondary,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    group.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = RideLinkPalette.TextPrimary,
                    modifier = Modifier.weight(1f),
                )
                StatusChip(
                    text = if (group.required) "Required" else "Optional",
                    active = group.required,
                    color = if (group.required) RideLinkPalette.Accent else RideLinkPalette.TextMuted,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                group.reason,
                style = MaterialTheme.typography.bodySmall,
                color = RideLinkPalette.TextSecondary,
            )
        }
        Spacer(Modifier.width(10.dp))
        Icon(
            imageVector = if (granted) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = if (granted) "Granted" else "Not granted",
            tint = if (granted) RideLinkPalette.Ok else RideLinkPalette.TextMuted,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(22.dp),
        )
    }
}
