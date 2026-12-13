package io.github.belzenn.androidlinuxbridge.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.belzenn.androidlinuxbridge.BridgeState
import io.github.belzenn.androidlinuxbridge.R
import io.github.belzenn.androidlinuxbridge.connection.ConnectionStatus
import io.github.belzenn.androidlinuxbridge.discovery.DiscoveredComputer

@Composable
internal fun HomePage(
    phoneName: String,
    onReconnect: () -> Unit,
    onComputerSelected: (DiscoveredComputer) -> Unit,
    onSetupBluetooth: (() -> Unit)?,
    onOpenClipboard: () -> Unit,
) {
    var showComputers by rememberSaveable { mutableStateOf(false) }
    val status = BridgeState.connectionStatus.value
    val bluetooth = BridgeState.usingBluetooth.value
    val hasComputer = BridgeState.serverHost.value.isNotBlank()
    val canReconnect = hasComputer &&
        status != ConnectionStatus.CONNECTED && status != ConnectionStatus.CONNECTING
    val ready = BridgeState.bluetoothBackupReady.value
    val canSetUpBackup = onSetupBluetooth != null && BridgeState.bluetoothAvailable.value

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 12.dp, bottom = 24.dp),
    ) {
        BridgeCard(
            phoneName = phoneName,
            computerName = BridgeState.computerName.value.trim().ifBlank {
                if (hasComputer) "Linux computer" else "No computer selected"
            },
            status = status,
            bluetooth = bluetooth,
            reconnect = onReconnect.takeIf { canReconnect },
        )
        io.github.belzenn.androidlinuxbridge.features.files.FileTransferCard(
            status == ConnectionStatus.CONNECTED && !bluetooth,
        )
        io.github.belzenn.androidlinuxbridge.features.media.MediaCard()
        io.github.belzenn.androidlinuxbridge.features.commands.CommandCard()
        Spacer(Modifier.height(24.dp))
        Text("Quick actions", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = maxWidth >= 288.dp * LocalDensity.current.fontScale
            val findAction = if (showComputers) "Hide computers" else "Find computers"
            if (columns) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionTile(R.drawable.symbol_content_paste, "Clipboard history", onOpenClipboard, Modifier.weight(1f))
                    ActionTile(R.drawable.symbol_search, findAction, { showComputers = !showComputers }, Modifier.weight(1f))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionTile(R.drawable.symbol_content_paste, "Clipboard history", onOpenClipboard, Modifier.fillMaxWidth())
                    ActionTile(R.drawable.symbol_search, findAction, { showComputers = !showComputers }, Modifier.fillMaxWidth())
                }
            }
        }
        AnimatedVisibility(showComputers) {
            Column(Modifier.padding(top = 20.dp)) { NearbyComputers(onComputerSelected) }
        }
        AnimatedVisibility(status == ConnectionStatus.CONNECTED && !bluetooth && (ready || canSetUpBackup)) {
            BluetoothBackup(ready, onSetupBluetooth, Modifier.padding(top = 20.dp))
        }
    }
}

@Composable
private fun ActionTile(
    @DrawableRes icon: Int,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Card(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = colors.secondaryContainer,
            contentColor = colors.onSecondaryContainer,
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 100.dp).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            BridgeIcon(icon)
            Text(label, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun BluetoothBackup(ready: Boolean, onSetup: (() -> Unit)?, modifier: Modifier) {
    OutlinedCard(modifier.fillMaxWidth()) {
        if (ready) {
            ListItem(
                headlineContent = { Text("Bluetooth backup ready") },
                leadingContent = { BridgeIcon(R.drawable.symbol_bluetooth) },
            )
        } else if (onSetup != null) {
            val inProgress = BridgeState.bluetoothSetupInProgress.value
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                TextButton(onClick = onSetup, enabled = !inProgress) {
                    BridgeIcon(R.drawable.symbol_bluetooth, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (inProgress) "Waiting for Bluetooth pairing…" else "Enable Bluetooth backup")
                }
                BridgeState.bluetoothSetupMessage.value?.let { message ->
                    Text(
                        message,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun NearbyComputers(onSelected: (DiscoveredComputer) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Nearby computers", style = MaterialTheme.typography.titleMedium)
        OutlinedCard(Modifier.fillMaxWidth()) {
            if (BridgeState.computers.isEmpty()) {
                ListItem(
                    headlineContent = { Text("Looking for computers…") },
                    supportingContent = { Text("Open Android Linux Bridge on a computer on this network.") },
                    leadingContent = { BridgeIcon(R.drawable.symbol_search) },
                )
            }
            BridgeState.computers.forEachIndexed { index, computer ->
                if (index > 0) HorizontalDivider()
                ListItem(
                    headlineContent = {
                        Text(computer.computerName.ifBlank { "Linux computer" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    supportingContent = computer.distribution.takeIf(String::isNotBlank)?.let { name -> { Text(name) } },
                    modifier = Modifier.clickable(onClickLabel = "Connect") { onSelected(computer) },
                    leadingContent = { BridgeIcon(R.drawable.symbol_computer) },
                    trailingContent = { BridgeIcon(R.drawable.symbol_chevron_right) },
                )
            }
        }
    }
}
