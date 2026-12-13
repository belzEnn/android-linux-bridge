package io.github.belzenn.androidlinuxbridge.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.belzenn.androidlinuxbridge.BridgeState
import io.github.belzenn.androidlinuxbridge.R
import io.github.belzenn.androidlinuxbridge.connection.ConnectionStatus
import io.github.belzenn.androidlinuxbridge.service.BridgeService

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import io.github.belzenn.androidlinuxbridge.features.calls.CallPausePreference

@Composable
internal fun SettingsPage(
    setup: SetupStatus,
    theme: String,
    onTheme: (String) -> Unit,
    onSetup: () -> Unit,
    onAddClipboardTile: () -> Unit,
) {
    val context = LocalContext.current
    var forget by rememberSaveable { mutableStateOf(false) }
    val status = BridgeState.connectionStatus.value
    val canForget = BridgeState.serverHost.value.isNotBlank() &&
        status != ConnectionStatus.CONNECTED && status != ConnectionStatus.CONNECTING

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 12.dp, bottom = 24.dp)
            .testTag("settings-page"),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        SettingsGroup("Appearance") {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                ThemeSelector(theme, onTheme)
            }
        }
        SettingsGroup("Permissions") {
            SettingItem(
                title = "Permissions & background",
                description = when {
                    setup.complete -> "All permissions enabled"
                    setup.permissionsGranted -> "Background access is optional"
                    else -> "Setup required"
                },
                icon = R.drawable.symbol_notifications,
                onClick = onSetup.takeUnless { setup.complete },
            )
        }
        SettingsGroup("Media") {
            var pauseOnCalls by remember { mutableStateOf(CallPausePreference.enabled(context)) }
            val phonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                CallPausePreference.set(context, granted)
                pauseOnCalls = granted
            }
            ListItem(
                headlineContent = { Text("Pause computer media on calls") },
                supportingContent = { Text("Requires phone state access") },
                trailingContent = {
                    Switch(checked = pauseOnCalls, onCheckedChange = { enabled ->
                        if (enabled && !CallPausePreference.granted(context)) {
                            phonePermission.launch(Manifest.permission.READ_PHONE_STATE)
                        } else {
                            CallPausePreference.set(context, enabled)
                            pauseOnCalls = enabled
                        }
                    })
                },
            )
        }
        SettingsGroup("Quick Settings") {
            SettingItem(
                title = "Add clipboard tile",
                description = "History and clipboard sync",
                icon = R.drawable.symbol_content_paste,
                onClick = onAddClipboardTile,
            )
        }
        SettingsGroup("Bluetooth proximity experiment") {
            io.github.belzenn.androidlinuxbridge.features.proximity.BleExperimentControls()
        }
        SettingsGroup("Pairing") {
            val serverSelected = BridgeState.serverHost.value.isNotBlank()
            SettingItem(
                title = "Forget pairing",
                description = when {
                    !serverSelected -> "No computer selected"
                    !canForget -> "Available when disconnected"
                    else -> "Verify the computer key again on reconnect"
                },
                icon = R.drawable.symbol_link_off,
                onClick = { forget = true },
                enabled = canForget,
            )
        }
    }

    if (forget) {
        AlertDialog(
            onDismissRequest = { forget = false },
            title = { Text("Forget computer key?") },
            text = {
                Text("A new pairing will require comparing fingerprints on both devices. Continue only if you intended to reset trust.")
            },
            confirmButton = {
                TextButton(onClick = {
                    BridgeService.forgetPairing(context)
                    forget = false
                }) { Text("Forget and pair again", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { forget = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ThemeSelector(theme: String, onTheme: (String) -> Unit) {
    val themes = listOf("system" to "System", "light" to "Light", "dark" to "Dark")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 244.dp * LocalDensity.current.fontScale) {
            Column(Modifier.selectableGroup()) {
                themes.forEach { (value, title) ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = theme == value,
                            onClick = { onTheme(value) },
                            role = Role.RadioButton,
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = theme == value, onClick = null)
                        Text(title)
                    }
                }
            }
        } else {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                themes.forEachIndexed { index, (value, title) ->
                    SegmentedButton(
                        selected = theme == value,
                        onClick = { onTheme(value) },
                        shape = SegmentedButtonDefaults.itemShape(index, themes.size),
                    ) { Text(title) }
                }
            }
        }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Card(
            Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            content = content,
        )
    }
}

@Composable
private fun SettingItem(
    title: String,
    description: String,
    @DrawableRes icon: Int,
    onClick: (() -> Unit)?,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(description) },
        leadingContent = { BridgeIcon(icon) },
        trailingContent = {
            if (onClick != null && enabled) BridgeIcon(R.drawable.symbol_chevron_right)
        },
        colors = ListItemDefaults.colors(
            containerColor = colors.surfaceContainerLow,
            headlineColor = if (enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.65f),
        ),
        modifier = if (onClick == null) Modifier else Modifier.clickable(enabled = enabled, onClick = onClick),
    )
}

@Composable
internal fun PermissionDialog(
    setup: SetupStatus,
    onDismiss: () -> Unit,
    onNotificationAccess: () -> Unit,
    onPermissions: () -> Unit,
    onAppSettings: () -> Unit,
    onNotificationSettings: () -> Unit,
    onBattery: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set up your bridge") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Enable access for notification forwarding and a reliable connection. Background access is optional.")
                if (!setup.notificationAccess) {
                    PermissionOption("Notification access", "Forward notifications to your computer.", onNotificationAccess)
                }
                if (!setup.notifications) {
                    PermissionOption("App notifications", "Display connection status on this device.", onNotificationSettings)
                }
                if (!setup.localNetwork) {
                    PermissionOption("Local network", "Discover and connect to computers on your Wi-Fi.", onPermissions)
                    TextButton(onClick = onAppSettings) { Text("Open app settings if permission was denied") }
                }
                if (!setup.background) {
                    PermissionOption("Background activity", "Allow unrestricted battery use.", onBattery)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Continue") } },
    )
}

@Composable
private fun PermissionOption(title: String, description: String, onClick: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(description, style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onClick) { Text("Enable") }
        }
    }
}
