package io.github.belzenn.androidlinuxbridge.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.belzenn.androidlinuxbridge.R
import io.github.belzenn.androidlinuxbridge.connection.ConnectionStatus

@Composable
internal fun BridgeCard(
    phoneName: String,
    computerName: String,
    status: ConnectionStatus,
    bluetooth: Boolean,
    reconnect: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val connected = status == ConnectionStatus.CONNECTED
    val symbol = when (status) {
        ConnectionStatus.CONNECTED -> if (bluetooth) R.drawable.symbol_bluetooth else R.drawable.symbol_wifi
        ConnectionStatus.CONNECTING -> R.drawable.symbol_sync
        ConnectionStatus.AWAITING_APPROVAL -> R.drawable.symbol_hourglass_top
        ConnectionStatus.RECONNECT_REQUIRED -> R.drawable.symbol_error
        ConnectionStatus.DISCONNECTED -> R.drawable.symbol_link_off
    }
    val label = when (status) {
        ConnectionStatus.CONNECTED -> if (bluetooth) "Connected via Bluetooth" else "Connected via Wi-Fi"
        ConnectionStatus.CONNECTING -> if (bluetooth) "Connecting via Bluetooth…" else "Connecting…"
        ConnectionStatus.AWAITING_APPROVAL -> "Waiting for confirmation"
        ConnectionStatus.RECONNECT_REQUIRED -> "Reconnect required"
        ConnectionStatus.DISCONNECTED -> "Disconnected"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = colors.primaryContainer,
            contentColor = colors.onPrimaryContainer,
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().animateContentSize().padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Crossfade(
                        targetState = symbol,
                        modifier = Modifier.fillMaxWidth(0.5f),
                        animationSpec = tween(220),
                        label = "Bridge link",
                    ) { icon ->
                        BridgeLink(icon, connected = icon == R.drawable.symbol_bluetooth || icon == R.drawable.symbol_wifi)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            EndpointIcon(R.drawable.symbol_smartphone, active = true)
                        }
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            EndpointIcon(R.drawable.symbol_computer, active = connected)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    EndpointLabel("Android", phoneName, Modifier.weight(1f))
                    EndpointLabel("Linux", computerName, Modifier.weight(1f))
                }
            }

            Surface(
                color = colors.surfaceContainerLow,
                contentColor = colors.onSurface,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Crossfade(label, animationSpec = tween(220), label = "Connection status") { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
                            .padding(horizontal = 12.dp, vertical = 14.dp),
                    )
                }
            }
            if (reconnect != null) {
                Button(onClick = reconnect, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    BridgeIcon(R.drawable.symbol_sync, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Reconnect")
                }
            }
        }
    }
}

@Composable
private fun EndpointLabel(platform: String, name: String, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(platform, style = MaterialTheme.typography.labelMedium)
        Text(
            name,
            style = MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun EndpointIcon(@DrawableRes icon: Int, active: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = if (active) colors.primary else colors.surfaceContainerHigh,
        contentColor = if (active) colors.onPrimary else colors.onSurfaceVariant,
    ) {
        Box(Modifier.size(68.dp), contentAlignment = Alignment.Center) {
            BridgeIcon(icon, Modifier.size(32.dp))
        }
    }
}

@Composable
private fun BridgeLink(@DrawableRes icon: Int, connected: Boolean) {
    val colors = MaterialTheme.colorScheme
    val lineColor = if (connected) colors.onPrimaryContainer else colors.outline
    Box(
        Modifier.fillMaxWidth().height(52.dp).drawBehind {
            drawLine(
                color = lineColor,
                start = Offset(0f, center.y),
                end = Offset(size.width, center.y),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
                pathEffect = if (connected) null else PathEffect.dashPathEffect(
                    floatArrayOf(4.dp.toPx(), 6.dp.toPx()),
                ),
            )
        },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = colors.primaryContainer,
            contentColor = colors.onPrimaryContainer,
        ) {
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                if (icon == R.drawable.symbol_sync) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = colors.onPrimaryContainer)
                } else {
                    BridgeIcon(icon, Modifier.size(24.dp))
                }
            }
        }
    }
}
