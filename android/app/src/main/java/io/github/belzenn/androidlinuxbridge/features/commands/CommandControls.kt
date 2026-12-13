package io.github.belzenn.androidlinuxbridge.features.commands

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject

internal data class Command(val id: String, val label: String)

internal object CommandControls {
    val catalog = mutableStateOf<List<Command>?>(null)
    val pending = mutableStateOf<Set<String>>(emptySet())
    val message = mutableStateOf<String?>(null)
    var run: ((Command) -> Unit)? = null

    fun update(data: JSONObject) {
        val rows = data.optJSONArray("commands") ?: return
        catalog.value = (0 until rows.length()).mapNotNull { index ->
            rows.optJSONObject(index)?.let { row ->
                Command(row.optString("id"), row.optString("label")).takeIf { it.id.isNotBlank() && it.label.isNotBlank() }
            }
        }
    }

    fun clear() {
        catalog.value = null
        pending.value = emptySet()
        message.value = null
        run = null
    }
}

@Composable
internal fun CommandCard() {
    val commands = CommandControls.catalog.value.orEmpty()
    if (commands.isEmpty()) return
    OutlinedCard(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text("Computer commands", style = MaterialTheme.typography.titleMedium)
            commands.forEach { command ->
                TextButton(
                    onClick = { CommandControls.run?.invoke(command) },
                    enabled = command.id !in CommandControls.pending.value,
                ) { Text(command.label) }
            }
            CommandControls.message.value?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
