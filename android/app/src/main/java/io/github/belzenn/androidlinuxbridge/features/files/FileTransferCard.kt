package io.github.belzenn.androidlinuxbridge.features.files

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow

internal object SharedFiles {
    val uris = MutableStateFlow<List<Uri>>(emptyList())
}

@Composable
internal fun FileTransferCard(wifi: Boolean) {
    val pending by SharedFiles.uris.collectAsState()
    val files by FileTransferUi.files.collectAsState()
    val error by FileTransferUi.error.collectAsState()
    if (pending.isEmpty() && files.isEmpty() && error == null) return

    OutlinedCard(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text("File transfers", style = MaterialTheme.typography.titleMedium)
            if (pending.isNotEmpty()) {
                Text("${pending.size} shared file(s)")
                if (!wifi) Text("Connect over Wi-Fi to send")
                Row {
                    TextButton(enabled = wifi, onClick = {
                        FileTransferUi.current?.let {
                            it.share(pending)
                            SharedFiles.uris.value = emptyList()
                        }
                    }) { Text("Send to computer") }
                    TextButton(onClick = { SharedFiles.uris.value = emptyList() }) { Text("Dismiss") }
                }
            }
            error?.let {
                Text(it)
                TextButton(onClick = { FileTransferUi.error.value = null }) { Text("Dismiss error") }
            }
            files.take(16).forEach { file ->
                Text(file.name, modifier = Modifier.padding(top = 8.dp))
                Text(file.error ?: file.state, style = MaterialTheme.typography.bodySmall)
                if (file.active && file.size > 0) {
                    LinearProgressIndicator(
                        progress = { (file.bytes.toDouble() / file.size).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (file.active && wifi) Row {
                    if (file.incoming && file.state == "Offered") {
                        TextButton(onClick = { FileTransferUi.current?.accept(file.id) }) { Text("Save to Downloads") }
                    }
                    TextButton(onClick = { FileTransferUi.current?.cancel(file.id) }) { Text("Cancel") }
                }
            }
        }
    }
}
