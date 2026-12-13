package io.github.belzenn.androidlinuxbridge.features.files

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import io.github.belzenn.androidlinuxbridge.connection.ConnectionManager
import io.github.belzenn.androidlinuxbridge.connection.LanSessionConnection
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

internal data class FileProgress(
    val id: String, val name: String, val size: Long, val incoming: Boolean,
    val state: String, val bytes: Long = 0, val error: String? = null,
) {
    val active get() = state in setOf("Preparing", "Offered", "Waiting", "Transferring", "Verifying")
}

internal object FileTransferUi {
    val files = MutableStateFlow<List<FileProgress>>(emptyList())
    val error = MutableStateFlow<String?>(null)
    @Volatile var current: AndroidFileTransfers? = null
}

internal class AndroidFileTransfers(
    private val context: Context,
    private val manager: () -> ConnectionManager,
) {
    private class Transfer(
        var progress: FileProgress,
        var sha256: String = "",
        val source: Uri? = null,
        var socket: LanSessionConnection? = null,
        var timer: Job? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transfers = LinkedHashMap<String, Transfer>()
    private val resolver = context.contentResolver

    @Synchronized private fun add(transfer: Transfer) {
        check(transfer.progress.id !in transfers && transfers.values.count { it.progress.active } < 32) {
            "Too many transfers or transfer already exists"
        }
        while (transfers.size >= 64) {
            transfers.remove(transfers.values.first { !it.progress.active }.progress.id)
        }
        transfers[transfer.progress.id] = transfer
        publish()
    }

    @Synchronized fun publish() {
        if (FileTransferUi.current === this) FileTransferUi.files.value = transfers.values.map { it.progress }.reversed()
    }

    @Synchronized private fun find(id: String): Transfer =
        transfers[id] ?: throw IOException("Unknown transfer")

    @Synchronized private fun update(transfer: Transfer, state: String, bytes: Long = transfer.progress.bytes,
                                     error: String? = null) {
        if (!transfer.progress.active) return
        transfer.progress = transfer.progress.copy(state = state, bytes = bytes, error = error)
        publish()
    }

    @Synchronized private fun close(transfer: Transfer, state: String, error: String? = null) {
        update(transfer, state, error = error)
        transfer.timer?.cancel()
        closeSocket(transfer.socket)
        transfer.socket = null
    }

    @Synchronized fun disconnected() {
        transfers.values.filter { it.progress.active }.forEach { close(it, "Failed", "Computer disconnected") }
    }

    @Synchronized private fun expire(transfer: Transfer, millis: Long) {
        transfer.timer?.cancel()
        transfer.timer = scope.launch {
            delay(millis)
            close(transfer, "Failed", "Transfer timed out")
        }
    }

    fun share(uris: List<Uri>) {
        scope.launch {
            for (uri in uris) {
                runCatching { offer(uri) }.onFailure {
                    FileTransferUi.error.value = it.message ?: "Could not read shared file"
                }
            }
        }
    }

    private suspend fun offer(uri: Uri) {
        val display = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        val name = fileName(display ?: uri.lastPathSegment.orEmpty())
        val id = UUID.randomUUID().toString()
        val transfer = Transfer(FileProgress(id, name, 0, false, "Preparing"), source = uri)
        add(transfer)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(CHUNK)
            var size = 0L
            resolver.openInputStream(uri)?.use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    require(size <= MAX_SIZE) { "File exceeds 8 GiB" }
                    digest.update(buffer, 0, count)
                    synchronized(this) { check(transfer.progress.active) { "Transfer cancelled" } }
                }
            } ?: throw IOException("Could not open file")
            synchronized(this) {
                check(transfer.progress.active) { "Transfer cancelled" }
                transfer.sha256 = digest.hex()
                transfer.progress = transfer.progress.copy(size = size)
                update(transfer, "Offered")
                expire(transfer, 300_000)
            }
            manager().request("file.offer", idParams(id).put("name", name).put("size", size).put("sha256", transfer.sha256))
        } catch (error: Exception) {
            close(transfer, "Failed", error.message)
        }
    }

    @Synchronized fun receiveOffer(params: JSONObject): JSONObject {
        check(Build.VERSION.SDK_INT >= 29) { "Receiving files requires Android 10 or newer" }
        val id = params.getString("transfer_id")
        val size = params.getLong("size")
        val hash = params.getString("sha256")
        require(id.matches(Regex("[A-Za-z0-9_-]{1,64}")) && size in 0..MAX_SIZE &&
            hash.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid file offer" }
        val transfer = Transfer(FileProgress(id, fileName(params.getString("name")), size, true, "Offered"), hash.lowercase())
        add(transfer)
        expire(transfer, 300_000)
        return JSONObject().put("queued", true)
    }

    fun accept(id: String) {
        scope.launch {
            val transfer = find(id)
            try {
                val token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
                synchronized(this@AndroidFileTransfers) {
                    if (!transfer.progress.incoming || transfer.progress.state != "Offered") return@launch
                    val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    val free = android.os.StatFs(root.takeIf { it.exists() }?.path ?: Environment.getExternalStorageDirectory().path)
                        .availableBytes
                    val reserved = transfers.values.filter {
                        it.progress.incoming && it.progress.state in setOf("Waiting", "Transferring")
                    }.sumOf { it.progress.size - it.progress.bytes }
                    check(free >= reserved + transfer.progress.size) { "Not enough space in Downloads" }
                    update(transfer, "Waiting")
                    expire(transfer, 60_000)
                }
                manager().request("file.accept", idParams(id).put("stream_token", token))
                stream(transfer, token)
            } catch (error: Exception) {
                close(transfer, "Failed", error.message)
                runCatching { manager().request("file.cancel", idParams(id)) }
            }
        }
    }

    @Synchronized fun accepted(params: JSONObject): JSONObject {
        val transfer = find(params.getString("transfer_id"))
        val token = params.getString("stream_token")
        check(!transfer.progress.incoming && transfer.progress.state == "Offered")
        require(token.matches(Regex("[A-Za-z0-9_-]{32,128}")))
        update(transfer, "Waiting")
        expire(transfer, 60_000)
        scope.launch { stream(transfer, token) }
        return JSONObject().put("ok", true)
    }

    fun cancel(id: String) {
        val transfer = find(id)
        close(transfer, "Cancelled")
        scope.launch { runCatching { manager().request("file.cancel", idParams(id)) } }
    }

    fun cancelled(params: JSONObject): JSONObject {
        close(find(params.getString("transfer_id")), "Cancelled")
        return JSONObject().put("ok", true)
    }

    @Synchronized fun done(params: JSONObject): JSONObject {
        val transfer = find(params.getString("transfer_id"))
        check(!transfer.progress.incoming)
        if (params.getBoolean("ok")) close(transfer, "Done")
        else close(transfer, "Failed", params.optString("error").ifBlank { "Computer could not verify or save file" })
        return JSONObject().put("ok", true)
    }

    private suspend fun stream(transfer: Transfer, token: String) {
        val progress = synchronized(this) { transfer.progress }
        try {
            val socket = synchronized(this) {
                if (transfer.progress.state != "Waiting") return
                manager().fileStream().also { transfer.socket = it }
            }
            socket.use {
                manager().authenticateFileStream(it, idParams(progress.id).put("stream_token", token))
                synchronized(this) {
                    check(transfer.progress.active)
                    update(transfer, "Transferring")
                    expire(transfer, 60_000)
                }
                if (progress.incoming) receive(transfer, it) else send(transfer, it)
            }
            if (progress.incoming) {
                close(transfer, "Done")
                runCatching { manager().request("file.done", idParams(progress.id).put("ok", true)) }
            } else synchronized(this) {
                if (transfer.progress.active) {
                    update(transfer, "Verifying")
                    expire(transfer, 45_000)
                }
            }
        } catch (error: Exception) {
            val report = synchronized(this) {
                val active = transfer.progress.active
                close(transfer, "Failed", error.message)
                active
            }
            if (report) runCatching {
                if (progress.incoming) manager().request("file.done", idParams(progress.id).put("ok", false))
                else manager().request("file.cancel", idParams(progress.id))
            }
        }
    }

    private fun send(transfer: Transfer, socket: LanSessionConnection) {
        resolver.openInputStream(requireNotNull(transfer.source))?.use { input ->
            copy(transfer, input, socket.output, null)
            socket.output.flush()
        } ?: throw IOException("Could not reopen shared file")
    }

    @android.annotation.TargetApi(29)
    private fun receive(transfer: Transfer, socket: LanSessionConnection) {
        val progress = synchronized(this) { transfer.progress }
        val digest = MessageDigest.getInstance("SHA-256")
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, progress.name)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create file in Downloads")
        var saved = false
        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                copy(transfer, socket.input, output, digest)
            } ?: throw IOException("Could not open destination")
            if (digest.hex() != transfer.sha256) throw IOException("SHA-256 mismatch")
            synchronized(this) {
                check(transfer.progress.active) { "Transfer cancelled" }
                check(resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) == 1) {
                    "Could not publish file"
                }
                saved = true
                close(transfer, "Done")
            }
        } finally {
            if (!saved) resolver.delete(uri, null, null)
        }
    }

    private fun copy(transfer: Transfer, input: java.io.InputStream, output: java.io.OutputStream, digest: MessageDigest?) {
        val size = synchronized(this) { transfer.progress.size }
        val buffer = ByteArray(CHUNK)
        var bytes = 0L
        var lastUpdate = 0L
        while (bytes < size) {
            synchronized(this) { check(transfer.progress.active) { "Transfer cancelled" } }
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), size - bytes).toInt())
            if (count < 0) throw EOFException("File ended before expected size")
            output.write(buffer, 0, count)
            digest?.update(buffer, 0, count)
            bytes += count
            val time = android.os.SystemClock.elapsedRealtime()
            if (time - lastUpdate >= 250 || bytes == size) synchronized(this) {
                if (transfer.progress.active) {
                    update(transfer, "Transferring", bytes)
                    expire(transfer, 60_000)
                }
                lastUpdate = time
            }
        }
    }

    private companion object {
        const val CHUNK = 256 * 1024
        const val MAX_SIZE = 8L * 1024 * 1024 * 1024
        fun idParams(id: String) = JSONObject().put("transfer_id", id)
        fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
        fun fileName(name: String): String = name.substringAfterLast('/').substringAfterLast('\\').also {
            require(it.isNotBlank() && it != "." && it != ".." && '\u0000' !in it && it.toByteArray().size <= 255) {
                "Invalid file name"
            }
        }
        fun closeSocket(socket: Closeable?) { runCatching { socket?.close() } }
    }
}
