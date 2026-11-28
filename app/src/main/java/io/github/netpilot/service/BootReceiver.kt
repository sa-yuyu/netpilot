package io.github.netpilot.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.netpilot.AutoVpnApp

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> {
                val app = context.applicationContext as? AutoVpnApp ?: return
                val cfg = app.configRepository.config.value
                if (cfg.startOnBoot || cfg.automationEnabled) {
                    app.startAutomation()
                }
            }
        }
    }
}
