package io.github.belzenn.androidlinuxbridge.features.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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

internal data class MediaState(val player: String?, val title: String, val artist: String, val status: String) {
    companion object {
        fun from(data: JSONObject) = MediaState(
            data.optString("player").takeUnless { data.isNull("player") || it.isBlank() },
            data.optString("title"), data.optString("artist"), data.optString("status"),
        )
    }
}

internal object MediaControls {
    val state = mutableStateOf<MediaState?>(null)
    val error = mutableStateOf<String?>(null)
    var send: ((String) -> Unit)? = null

    fun clear() {
        state.value = null
        error.value = null
        send = null
    }
}

@Composable
internal fun MediaCard() {
    val state = MediaControls.state.value ?: return
    val player = state.player ?: return
    OutlinedCard(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text(player, style = MaterialTheme.typography.titleMedium)
            if (state.title.isNotBlank()) Text(state.title)
            if (state.artist.isNotBlank()) Text(state.artist, style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { MediaControls.send?.invoke("media.previous") }) { Text("Previous") }
                TextButton(onClick = { MediaControls.send?.invoke("media.play_pause") }) {
                    Text(if (state.status == "Playing") "Pause" else "Play")
                }
                TextButton(onClick = { MediaControls.send?.invoke("media.next") }) { Text("Next") }
            }
            MediaControls.error.value?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
