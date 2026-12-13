package io.github.belzenn.androidlinuxbridge.features.proximity

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.unit.dp
import java.security.SecureRandom

private class BleExperiment(private val context: Context) {
    val code = mutableStateOf<String?>(null)
    val starting = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)

    private val handler = Handler(Looper.getMainLooper())
    private val expiration = Runnable(::stop)
    private var advertiser: BluetoothLeAdvertiser? = null
    private var callback: AdvertiseCallback? = null

    fun permitted() = Build.VERSION.SDK_INT < 31 ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (callback != null || !permitted()) return
        error.value = null
        val device = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeAdvertiser
        if (device == null) {
            error.value = "Enable Bluetooth and check that this phone supports BLE advertising."
            return
        }
        val marker = ByteArray(4).also(SecureRandom()::nextBytes)
        val current = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                if (callback === this) {
                    starting.value = false
                    code.value = marker.joinToString("") { "%02x".format(it) }
                    handler.postDelayed(expiration, 300_000)
                }
            }

            override fun onStartFailure(errorCode: Int) {
                if (callback === this) {
                    stop()
                    error.value = "Could not start BLE advertising (error $errorCode)."
                }
            }
        }
        val data = AdvertiseData.Builder()
            .addServiceData(ParcelUuid.fromString("bccd30dd-0d2a-4066-81c0-8c516de63077"), marker)
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()
        val settings = AdvertiseSettings.Builder()
            .setConnectable(false)
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()
        advertiser = device
        callback = current
        starting.value = true
        try {
            device.startAdvertising(settings, data, current)
        } catch (_: SecurityException) {
            stop()
            error.value = "Nearby devices permission is required."
        } catch (_: IllegalStateException) {
            stop()
            error.value = "Bluetooth is unavailable."
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val current = callback
        callback = null
        handler.removeCallbacks(expiration)
        if (current != null && permitted()) runCatching { advertiser?.stopAdvertising(current) }
        advertiser = null
        code.value = null
        starting.value = false
    }
}

@Composable
internal fun BleExperimentControls() {
    val context = LocalContext.current
    val experiment = remember(context) { BleExperiment(context.applicationContext) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) experiment.start() else experiment.error.value = "Nearby devices permission is required."
    }
    DisposableEffect(experiment) { onDispose(experiment::stop) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        val code = experiment.code.value
        if (code != null) {
            Text("Broadcasting for up to five minutes")
            Text("Run on the computer", style = MaterialTheme.typography.bodySmall)
            SelectionContainer {
                Text(
                    "android-linux-bridge-daemon --ble-rssi $code",
                    fontFamily = FontFamily.Monospace,
                    overflow = TextOverflow.Clip,
                )
            }
        }
        TextButton(onClick = {
            if (code != null || experiment.starting.value) experiment.stop()
            else if (experiment.permitted()) experiment.start()
            else permission.launch(Manifest.permission.BLUETOOTH_ADVERTISE)
        }) { Text(if (code == null && !experiment.starting.value) "Start RSSI test" else "Stop RSSI test") }
        experiment.error.value?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
