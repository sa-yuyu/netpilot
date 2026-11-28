package io.github.netpilot

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import com.topjohnwu.superuser.Shell
import io.github.netpilot.adapter.SfaAdapter
import io.github.netpilot.data.ConfigRepository
import io.github.netpilot.engine.VpnAdapterRegistry
import io.github.netpilot.root.RootBridge
import io.github.netpilot.service.AutoVpnTileService
import io.github.netpilot.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class AutoVpnApp : Application() {
    companion object {
        private const val CHANNEL_ALERTS = "netpilot_alerts"
        private const val NOTIF_ALERT_ID = 1002
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var configRepository: ConfigRepository
        private set
    lateinit var adapterRegistry: VpnAdapterRegistry
        private set
    lateinit var rootBridge: RootBridge
        private set

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        Shell.enableVerboseLogging = BuildConfig.DEBUG
        Shell.setDefaultBuilder(
            Shell.Builder.create()
                .setTimeout(10),
        )
    }

    override fun onCreate() {
        super.onCreate()
        configRepository = ConfigRepository(this)
        adapterRegistry = VpnAdapterRegistry(listOf(SfaAdapter()))
        rootBridge = RootBridge(
            context = this,
            scope = appScope,
            registry = adapterRegistry,
            configRepository = configRepository,
            onDaemonActiveDetected = {
                configRepository.setAutomationEnabled(true)
                requestTileUpdate()
            },
            onAlert = { title, body -> postAlertNotification(title, body) },
        )

        createAlertChannel()

        appScope.launch {
            configRepository.config.collectLatest { cfg ->
                rootBridge.syncConfig(cfg)
            }
        }
    }

    fun startAutomation() {
        configRepository.setAutomationEnabled(true)
        val cfg = configRepository.config.value
        appScope.launch {
            rootBridge.startAutomation(cfg)
            requestTileUpdate()
        }
    }

    suspend fun startAutomationAndWait() {
        configRepository.setAutomationEnabled(true)
        val cfg = configRepository.config.value
        rootBridge.startAutomation(cfg)
        requestTileUpdate()
    }

    fun stopAutomation(fromExternal: Boolean = false) {
        configRepository.setAutomationEnabled(false)
        appScope.launch {
            rootBridge.stopAutomation(stopDaemonImmediately = fromExternal)
            requestTileUpdate()
        }
    }

    suspend fun stopAutomationAndWait(fromExternal: Boolean = false) {
        configRepository.setAutomationEnabled(false)
        rootBridge.stopAutomation(stopDaemonImmediately = fromExternal)
        requestTileUpdate()
    }

    fun toggleAutomation(fromExternal: Boolean = false) {
        if (configRepository.config.value.automationEnabled) {
            stopAutomation(fromExternal = fromExternal)
        } else {
            startAutomation()
        }
    }

    private fun requestTileUpdate() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, AutoVpnTileService::class.java),
            )
        }
    }

    private fun createAlertChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS,
            "切换异常告警",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "VPN 启停重试失败后的通知告警"
        }
        nm.createNotificationChannel(alertChannel)
    }

    private fun postAlertNotification(title: String, body: String) {
        if (!configRepository.config.value.notificationsEnabled) return
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ALERT_ID, notification)
    }
}
