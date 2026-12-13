package io.github.belzenn.androidlinuxbridge.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.belzenn.androidlinuxbridge.BridgeState
import io.github.belzenn.androidlinuxbridge.R

@Composable
internal fun LogsPage() {
    val logs = BridgeState.logs
    val state = rememberLazyListState()
    var lastSeen by rememberSaveable { mutableStateOf<String?>(null) }
    val latest = logs.lastOrNull()
    LaunchedEffect(latest, logs.size) {
        if (latest != null && latest != lastSeen && logs.isNotEmpty()) {
            state.animateScrollToItem(logs.lastIndex)
        }
        lastSeen = latest
    }

    Column(Modifier.fillMaxSize().padding(top = 12.dp, bottom = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Connection activity", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = BridgeState::clearLogs, enabled = logs.isNotEmpty()) { Text("Clear") }
        }
        Card(
            modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            if (logs.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 40.dp, horizontal = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BridgeIcon(R.drawable.symbol_description, Modifier.size(32.dp))
                    Text("No activity yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(Modifier.fillMaxWidth(), state = state) {
                    itemsIndexed(logs) { index, entry ->
                        val timestamp = entry.substringBefore("] ", "")
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (timestamp.isNotEmpty()) {
                                Text(
                                    timestamp.removePrefix("["),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(entry.substringAfter("] "), style = MaterialTheme.typography.bodyMedium)
                        }
                        if (index < logs.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
    }
}
