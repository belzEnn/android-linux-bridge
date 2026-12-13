package io.github.belzenn.androidlinuxbridge.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import io.github.belzenn.androidlinuxbridge.BridgeState
import io.github.belzenn.androidlinuxbridge.R
import io.github.belzenn.androidlinuxbridge.discovery.DiscoveredComputer
import io.github.belzenn.androidlinuxbridge.ui.theme.AndroidLinuxBridgeTheme
import io.github.belzenn.androidlinuxbridge.ui.theme.appearancePreferences
import io.github.belzenn.androidlinuxbridge.ui.theme.useDarkTheme

data class SetupStatus(
    val notificationAccess: Boolean = false,
    val notifications: Boolean = false,
    val localNetwork: Boolean = true,
    val background: Boolean = false,
) {
    val permissionsGranted: Boolean get() = notificationAccess && notifications && localNetwork
    val complete: Boolean get() = permissionsGranted && background
}

private enum class Page(val label: String, @param:DrawableRes val icon: Int) {
    HOME("Home", R.drawable.symbol_home),
    LOGS("Logs", R.drawable.symbol_description),
    SETTINGS("Settings", R.drawable.symbol_settings);

    val title: String get() = if (this == HOME) "Android Linux Bridge" else label
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BridgeApp(
    setup: SetupStatus,
    phoneName: String,
    onNotificationAccess: () -> Unit,
    onPermissions: () -> Unit,
    onAppSettings: () -> Unit,
    onNotificationSettings: () -> Unit,
    onBatterySettings: () -> Unit,
    onComputerSelected: (DiscoveredComputer) -> Unit,
    onReconnect: () -> Unit,
    onAddClipboardTile: () -> Unit,
    onSetupBluetooth: (() -> Unit)? = null,
    onOpenClipboard: () -> Unit,
) {
    val context = LocalContext.current
    val preferences = remember(context) { appearancePreferences(context) }
    var theme by remember(preferences) { mutableStateOf(preferences.getString("theme", "system") ?: "system") }
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    val pageState = rememberSaveableStateHolder()
    var setupDismissed by rememberSaveable { mutableStateOf(false) }
    var showSetup by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(setup.complete) {
        if (setup.complete) showSetup = false
    }
    BackHandler(page != Page.HOME) { page = Page.HOME }

    AndroidLinuxBridgeTheme(darkTheme = useDarkTheme(theme)) {
        val railWidth = with(LocalDensity.current) { 840.dp.roundToPx() }
        val wide = LocalWindowInfo.current.containerSize.width >= railWidth
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                NavigationRail(modifier = Modifier.fillMaxHeight().testTag("navigation-rail")) {
                    Page.entries.forEach { destination ->
                        NavigationRailItem(
                            selected = page == destination,
                            onClick = { page = destination },
                            icon = { BridgeIcon(destination.icon) },
                            label = { Text(destination.label) },
                            modifier = Modifier.testTag("nav-${destination.label}"),
                        )
                    }
                }
            }
            Scaffold(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                topBar = {
                    TopAppBar(
                        title = {
                            Crossfade(page.title, animationSpec = tween(180), label = "Page title") { title ->
                                Text(title, style = MaterialTheme.typography.titleLarge)
                            }
                        },
                    )
                },
                bottomBar = {
                    if (!wide) {
                        NavigationBar(modifier = Modifier.testTag("navigation-bar")) {
                            Page.entries.forEach { destination ->
                                NavigationBarItem(
                                    selected = page == destination,
                                    onClick = { page = destination },
                                    icon = { BridgeIcon(destination.icon) },
                                    label = { Text(destination.label) },
                                    modifier = Modifier.testTag("nav-${destination.label}"),
                                )
                            }
                        }
                    }
                },
            ) { padding ->
                Box(
                    Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Crossfade(
                        targetState = page,
                        modifier = Modifier.widthIn(max = 680.dp).fillMaxSize().padding(horizontal = 20.dp),
                        animationSpec = tween(220),
                        label = "Page",
                    ) { destination ->
                        pageState.SaveableStateProvider(destination.name) {
                            when (destination) {
                                Page.HOME -> HomePage(
                                    phoneName, onReconnect, onComputerSelected, onSetupBluetooth, onOpenClipboard,
                                )
                                Page.LOGS -> LogsPage()
                                Page.SETTINGS -> SettingsPage(
                                    setup = setup,
                                    theme = theme,
                                    onTheme = {
                                        theme = it
                                        preferences.edit { putString("theme", it) }
                                    },
                                    onSetup = { showSetup = true },
                                    onAddClipboardTile = onAddClipboardTile,
                                )
                            }
                        }
                    }
                }
            }
        }

        BridgeDialogs()
        if (!setup.complete && (showSetup || (!setupDismissed && !setup.permissionsGranted))) {
            PermissionDialog(
                setup = setup,
                onDismiss = { setupDismissed = true; showSetup = false },
                onNotificationAccess = onNotificationAccess,
                onPermissions = onPermissions,
                onAppSettings = onAppSettings,
                onNotificationSettings = onNotificationSettings,
                onBattery = onBatterySettings,
            )
        }
    }
}

@Composable
internal fun BridgeIcon(
    @DrawableRes resource: Int,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    Icon(painterResource(resource), contentDescription, modifier)
}

@Composable
private fun BridgeDialogs() {
    if (BridgeState.findingPhone.value) {
        AlertDialog(
            onDismissRequest = { BridgeState.stopFindingPhone?.invoke() },
            title = { Text("Find phone") },
            text = { Text("Your computer is ringing this phone.") },
            confirmButton = {
                Button(onClick = { BridgeState.stopFindingPhone?.invoke() }) { Text("Stop ringing") }
            },
        )
    }
    BridgeState.pairingFingerprint.value?.let { fingerprint ->
        AlertDialog(
            onDismissRequest = { BridgeState.confirmFingerprint?.invoke(false) },
            title = { Text("Verify computer key") },
            text = {
                Text(
                    "Compare every group with the fingerprint shown on your Linux computer.\n\n" +
                        fingerprint.chunked(4).joinToString(" "),
                    fontFamily = FontFamily.Monospace,
                )
            },
            confirmButton = {
                TextButton(onClick = { BridgeState.confirmFingerprint?.invoke(true) }) { Text("Fingerprints match") }
            },
            dismissButton = {
                TextButton(onClick = { BridgeState.confirmFingerprint?.invoke(false) }) { Text("Cancel") }
            },
        )
    }
}
