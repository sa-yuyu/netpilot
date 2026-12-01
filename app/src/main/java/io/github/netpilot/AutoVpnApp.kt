package io.github.netpilot

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import com.topjohnwu.superuser.Shell
import io.github.netpilot.adapter.SfaAdapter
import io.github.netpilot.data.ConfigRepository
import io.github.netpilot.engine.VpnAdapterRegistry
import io.github.netpilot.root.RootBridge
import io.github.netpilot.service.AutoVpnTileService
import io.github.netpilot.service.BootReceiver
import io.github.netpilot.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

class AutoVpnApp : Application() {
    companion object {
        private const val CHANNEL_ALERTS = "netpilot_alerts"
        private const val CHANNEL_STATUS = "netpilot_status"
        private const val NOTIF_ALERT_ID = 1002
        private const val NOTIF_STATUS_ID = 1003
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val channelsLock = Any()

    @Volatile
    private var channelsInitialized = false

    val configRepository: ConfigRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ConfigRepository(this)
    }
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
        val repo = configRepository
        adapterRegistry = VpnAdapterRegistry(listOf(SfaAdapter()))
        rootBridge = RootBridge(
            context = this,
            scope = appScope,
            registry = adapterRegistry,
            configRepository = repo,
            onDaemonActiveDetected = {
                configRepository.setAutomationEnabled(true)
                requestTileUpdate()
            },
        )

        ensureNotificationChannels()

        appScope.launch {
            configRepository.config.drop(1).collectLatest { cfg ->
                rootBridge.syncConfig(cfg)
            }
        }
    }

    fun startAutomation() {
        val epoch = rootBridge.markStartRequested()
        configRepository.setAutomationEnabled(true)
        val cfg = configRepository.config.value
        appScope.launch {
            rootBridge.startAutomation(cfg, requestEpoch = epoch)
            requestTileUpdate()
        }
    }

    suspend fun startAutomationAndWait() {
        val epoch = rootBridge.markStartRequested()
        configRepository.setAutomationEnabled(true)
        val cfg = configRepository.config.value
        rootBridge.startAutomation(cfg, requestEpoch = epoch)
        requestTileUpdate()
    }

    fun stopAutomation(fromExternal: Boolean = false) {
        val epoch = rootBridge.markStopRequested()
        BootReceiver.recordCurrentBootCount(this)
        configRepository.setAutomationEnabled(false)
        appScope.launch {
            rootBridge.stopAutomation(stopDaemonImmediately = fromExternal, requestEpoch = epoch)
            requestTileUpdate()
        }
    }

    suspend fun stopAutomationAndWait(fromExternal: Boolean = false) {
        val epoch = rootBridge.markStopRequested()
        BootReceiver.recordCurrentBootCount(this)
        configRepository.setAutomationEnabled(false)
        rootBridge.stopAutomation(stopDaemonImmediately = fromExternal, requestEpoch = epoch)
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

    private fun ensureNotificationChannels() {
        if (channelsInitialized) return
        synchronized(channelsLock) {
            if (channelsInitialized) return
            val nm = getSystemService(NotificationManager::class.java)
            val statusChannel = NotificationChannel(
                CHANNEL_STATUS,
                "切换与状态通知",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "自动切换成功或手动操作暂停时的状态通知"
            }
            val alertChannel = NotificationChannel(
                CHANNEL_ALERTS,
                "切换异常告警",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "VPN 启停重试失败后的通知告警"
            }
            nm.createNotificationChannels(listOf(statusChannel, alertChannel))
            channelsInitialized = true
        }
    }

    fun postNotification(title: String, body: String, isError: Boolean) {
        if (!configRepository.config.value.notificationsEnabled) return
        ensureNotificationChannels()
        val channelId = if (isError) CHANNEL_ALERTS else CHANNEL_STATUS
        val notifId = if (isError) NOTIF_ALERT_ID else NOTIF_STATUS_ID
        val priority = if (isError) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT
        val openIntent = PendingIntent.getActivity(
            this,
            notifId,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setOnlyAlertOnce(false)
            .setAutoCancel(true)
            .setPriority(priority)
            .setContentIntent(openIntent)
            .build()
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.cancel(notifId)
            nm.notify(notifId, notification)
            Log.d("AutoVpnApp", "Posted notification id=$notifId isError=$isError title=$title")
        }.onFailure {
            Log.w("AutoVpnApp", "postNotification failed", it)
        }
    }
}
