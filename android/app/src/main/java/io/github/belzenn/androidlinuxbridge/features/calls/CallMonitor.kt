package io.github.belzenn.androidlinuxbridge.features.calls

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager

internal object CallPausePreference {
    const val KEY = "pause_media_on_calls"
    fun prefs(context: Context) = context.getSharedPreferences("bridge_calls", Context.MODE_PRIVATE)
    fun granted(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
    fun enabled(context: Context): Boolean = granted(context) && prefs(context).getBoolean(KEY, false)
    fun set(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY, enabled).apply()
    }
}

internal class CallMonitor(private val context: Context, private val changed: (Boolean) -> Unit) {
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private var unregister: (() -> Unit)? = null
    var active: Boolean? = null
        private set

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun refresh() {
        if (!CallPausePreference.enabled(context)) {
            close()
            return
        }
        if (unregister != null || telephony == null) return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val callback = CallStateCallback(::update)
                telephony.registerTelephonyCallback(context.mainExecutor, callback)
                unregister = { telephony.unregisterTelephonyCallback(callback) }
            } else {
                val listener = object : PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, unused: String?) { update(state) }
                }
                telephony.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                unregister = { telephony.listen(listener, PhoneStateListener.LISTEN_NONE) }
            }
        } catch (_: SecurityException) {
            close()
        }
    }

    private fun update(state: Int) {
        if (!CallPausePreference.enabled(context)) return
        val value = state != TelephonyManager.CALL_STATE_IDLE
        if (active != value) {
            active = value
            changed(value)
        }
    }

    fun close() {
        unregister?.let { runCatching(it) }
        unregister = null
        active = null
    }

    @android.annotation.TargetApi(31)
    private class CallStateCallback(private val changed: (Int) -> Unit) :
        TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) = changed(state)
    }
}
