package io.github.netpilot.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import io.github.netpilot.AutoVpnApp

class BootReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "BootReceiver"
        private const val PREFS_NAME = "netpilot_boot_state"
        private const val KEY_LAST_BOOT_COUNT = "last_boot_count"

        fun currentBootCount(context: Context): Int =
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

        fun recordCurrentBootCount(context: Context) {
            val count = currentBootCount(context)
            if (count >= 0) {
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_LAST_BOOT_COUNT, count)
                    .apply()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? AutoVpnApp ?: return
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                val bootCount = currentBootCount(context)
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val lastBootCount = prefs.getInt(KEY_LAST_BOOT_COUNT, Int.MIN_VALUE)
                if (bootCount >= 0 && bootCount == lastBootCount) {
                    Log.d(TAG, "Ignoring replayed BOOT_COMPLETED for bootCount=$bootCount")
                    return
                }
                if (bootCount >= 0) {
                    prefs.edit().putInt(KEY_LAST_BOOT_COUNT, bootCount).apply()
                }
                val cfg = app.configRepository.config.value
                if (cfg.startOnBoot || cfg.automationEnabled) {
                    app.startAutomation()
                }
            }

            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                recordCurrentBootCount(context)
                if (app.configRepository.config.value.automationEnabled) {
                    app.startAutomation()
                }
            }
        }
    }
}
