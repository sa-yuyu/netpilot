package io.github.netpilot.root

import android.content.AttributionSource
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.FileObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteCallbackList
import android.util.Log
import com.topjohnwu.superuser.ipc.RootService
import io.github.netpilot.service.NotificationProvider
import io.github.netpilot.adapter.SfaAdapter
import io.github.netpilot.engine.AutomationConfig
import io.github.netpilot.engine.ConnectivityVpnParser
import io.github.netpilot.engine.DaemonStatusPayload
import io.github.netpilot.engine.DecisionLogEntry
import io.github.netpilot.engine.EngineState
import io.github.netpilot.engine.EnvSnapshot
import io.github.netpilot.engine.NotificationEvent
import io.github.netpilot.engine.NotifyLevel
import io.github.netpilot.engine.Reconciler
import io.github.netpilot.engine.ReconcilerState
import io.github.netpilot.engine.SavedWifiParser
import io.github.netpilot.engine.UnknownVpnStopper
import io.github.netpilot.engine.VpnAdapter
import io.github.netpilot.engine.VpnAdapterRegistry
import io.github.netpilot.engine.WifiStatusParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AutoVpnRootService : RootService() {
    companion object {
        private const val TAG = "AutoVpnRootService"
        private const val SFA_PACKAGE = SfaAdapter.PACKAGE_NAME
        private const val SFA_VPN_COMPONENT = "io.nekohasekai.sfa/.bg.VPNService"
        private const val SFA_ACTION_CLOSE = "io.nekohasekai.sfa.SERVICE_CLOSE"
        private const val DAEMON_CONFIG_FILE = "daemon_config.json"
        private const val DAEMON_LOGS_FILE = "daemon_logs.json"
        private const val KNOCK_FILE_NAME = "ui_knock"
        private const val MAX_LOGS = 200
        private const val MAX_PROBE_RETRIES = 3
        private const val PROBE_RETRY_DELAY_MS = 1_500L
        private val TUN_OR_WLAN_REGEX = Regex("""\b(tun\d+|wlan\d+)\b""")
    }

    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val daemonScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val callbacks = RemoteCallbackList<IRootEnvCallback>()
    private val broadcastLock = Any()
    private val stateLock = Any()
    private val refreshScheduler = Executors.newSingleThreadScheduledExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val consecutiveProbeFailures = AtomicInteger(0)

    private lateinit var registry: VpnAdapterRegistry
    private lateinit var reconciler: Reconciler

    @Volatile
    private var currentConfig = AutomationConfig()

    @Volatile
    private var cachedStatusJson: String = "{}"

    private var logsList: List<DecisionLogEntry> = emptyList()

    @Volatile
    private var cachedLogsJson: String = "[]"

    @Volatile
    private var monitorProcess: Process? = null
    private var monitorThread: Thread? = null
    private var knockObserver: FileObserver? = null
    private var pendingRefresh: ScheduledFuture<*>? = null
    private var pendingRunAtMs: Long = Long.MAX_VALUE
    private var pendingFollowUpRefresh: ScheduledFuture<*>? = null

    private val binder = object : IAutoVpnRoot.Stub() {
        override fun registerCallback(callback: IRootEnvCallback?) {
            if (callback != null) {
                callbacks.register(callback)
                scheduleRefresh(delayMs = 0L)
            }
        }

        override fun unregisterCallback(callback: IRootEnvCallback?) {
            if (callback != null) {
                callbacks.unregister(callback)
            }
        }

        override fun getStatusJson(): String = cachedStatusJson

        override fun getLogsJson(): String = cachedLogsJson

        override fun clearLogs() {
            synchronized(stateLock) {
                logsList = emptyList()
                cachedLogsJson = "[]"
                saveTextFile(DAEMON_LOGS_FILE, cachedLogsJson)
            }
            broadcastLogs()
        }

        override fun updateConfig(configJson: String?) {
            val parsed = parseConfig(configJson) ?: return
            val merged: AutomationConfig
            synchronized(stateLock) {
                merged = parsed.copy(automationEnabled = currentConfig.automationEnabled)
                currentConfig = merged
                saveTextFile(DAEMON_CONFIG_FILE, json.encodeToString(merged))
            }
            Log.d(
                TAG,
                "updateConfig applied: rules=${merged.rules.size}, debounces=${merged.rules.map { it.debounceSeconds }}, defaultDebounce=${merged.defaultDebounceSeconds}",
            )
            daemonScope.launch {
                val latest = synchronized(stateLock) { currentConfig }
                reconciler.onConfigChanged(latest)
            }
        }

        override fun startAutomation(configJson: String?) {
            stopping.set(false)
            val parsed = parseConfig(configJson)
            synchronized(stateLock) {
                val next = (parsed ?: currentConfig).copy(automationEnabled = true)
                currentConfig = next
                saveTextFile(DAEMON_CONFIG_FILE, json.encodeToString(next))
            }
            daemonScope.launch {
                val latest = synchronized(stateLock) { currentConfig }
                reconciler.onConfigChanged(latest)
                scheduleRefresh(delayMs = 0L)
            }
        }

        override fun stopAutomation() {
            synchronized(stateLock) {
                val next = currentConfig.copy(automationEnabled = false)
                currentConfig = next
                saveTextFile(DAEMON_CONFIG_FILE, json.encodeToString(next))
                cachedStatusJson = json.encodeToString(
                    DaemonStatusPayload.from(
                        state = reconciler.state.value.copy(engineState = EngineState.Paused),
                        automationEnabled = false,
                    ),
                )
            }
            daemonScope.launch {
                val latest = synchronized(stateLock) { currentConfig }
                reconciler.onConfigChanged(latest)
                updateAndBroadcastStatus(reconciler.state.value)
            }
        }

        override fun resumeFromOverride() {
            daemonScope.launch { reconciler.resumeFromOverride() }
        }

        override fun retryNow() {
            daemonScope.launch { reconciler.retryNow() }
        }

        override fun requestRefresh() {
            scheduleRefresh(delayMs = 150L)
        }

        override fun notifyUiClosed() {
            if (!currentConfig.automationEnabled) {
                requestStopSelfSafely()
            }
        }

        override fun getSavedWifiSsids(): List<String> {
            val res = runCmd("/system/bin/cmd", "wifi", "list-networks")
            return if (res.exitCode == 0) SavedWifiParser.parse(res.output) else emptyList()
        }

        override fun startSfa(): String = startSfaInternal()

        override fun stopSfa(): String = stopSfaInternal()
    }

    override fun onCreate() {
        super.onCreate()
        stopping.set(false)
        running.set(true)

        val sfaAdapter = object : VpnAdapter {
            override val id: String = SfaAdapter.ID
            override val displayName: String = "sing-box (SFA)"
            override val packageName: String = SfaAdapter.PACKAGE_NAME

            override suspend fun start(profile: String?): Result<Unit> = asResult(startSfaInternal())

            override suspend fun stop(): Result<Unit> = asResult(stopSfaInternal())
        }
        registry = VpnAdapterRegistry(listOf(sfaAdapter))

        val unknownStopper = object : UnknownVpnStopper {
            override suspend fun stopUnknown(packageName: String): Result<Unit> =
                asResult(stopUnknownVpnInternal(packageName))
        }

        loadPersistedFiles()

        reconciler = Reconciler(
            scope = daemonScope,
            registry = registry,
            unknownVpnStopper = unknownStopper,
            onRequestRefresh = { scheduleRefresh(delayMs = 0L) },
            onNotify = { event -> handleNotification(event) },
            onLog = { entry -> appendLog(entry) },
        )

        daemonScope.launch {
            reconciler.state.collect { st ->
                updateAndBroadcastStatus(st)
            }
        }

        val initialCfg = currentConfig
        if (initialCfg.automationEnabled) {
            daemonScope.launch {
                reconciler.onConfigChanged(initialCfg)
            }
        }
        updateAndBroadcastStatus(reconciler.state.value)

        startIpMonitorLoop()
        startKnockObserver()
        scheduleRefresh(delayMs = 0L)
        daemonScope.launch(Dispatchers.IO) {
            deliverBinderToApp()
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onUnbind(intent: Intent): Boolean {
        if (!currentConfig.automationEnabled) {
            requestStopSelfSafely()
        }
        return true
    }

    private fun requestStopSelfSafely() {
        if (stopping.compareAndSet(false, true)) {
            mainHandler.post {
                if (!currentConfig.automationEnabled) {
                    stopSelf()
                } else {
                    stopping.set(false)
                }
            }
        }
    }

    override fun onDestroy() {
        running.set(false)
        knockObserver?.stopWatching()
        knockObserver = null
        monitorProcess?.destroy()
        monitorProcess = null
        monitorThread?.interrupt()
        monitorThread = null
        pendingRefresh?.cancel(true)
        pendingFollowUpRefresh?.cancel(true)
        refreshScheduler.shutdownNow()
        daemonScope.cancel()
        callbacks.kill()
        super.onDestroy()
    }

    private fun loadPersistedFiles() {
        synchronized(stateLock) {
            runCatching {
                val cfgFile = File(filesDir, DAEMON_CONFIG_FILE)
                if (cfgFile.isFile) {
                    currentConfig = json.decodeFromString<AutomationConfig>(cfgFile.readText())
                }
            }.onFailure {
                Log.w(TAG, "Failed loading $DAEMON_CONFIG_FILE", it)
            }
            runCatching {
                val logsFile = File(filesDir, DAEMON_LOGS_FILE)
                if (logsFile.isFile) {
                    val text = logsFile.readText()
                    logsList = json.decodeFromString<List<DecisionLogEntry>>(text).take(MAX_LOGS)
                    cachedLogsJson = json.encodeToString(logsList)
                }
            }.onFailure {
                Log.w(TAG, "Failed loading $DAEMON_LOGS_FILE", it)
            }
        }
    }

    private fun saveTextFile(fileName: String, content: String) {
        runCatching {
            val target = File(filesDir, fileName)
            val tmp = File(filesDir, "$fileName.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(target)) {
                target.writeText(content)
                tmp.delete()
            }
        }.onFailure {
            Log.w(TAG, "Failed saving $fileName", it)
        }
    }

    private fun parseConfig(configJson: String?): AutomationConfig? {
        if (configJson.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<AutomationConfig>(configJson) }
            .onFailure { Log.w(TAG, "Invalid config JSON", it) }
            .getOrNull()
    }

    private fun updateAndBroadcastStatus(state: ReconcilerState) {
        val payload = DaemonStatusPayload.from(
            state = state,
            automationEnabled = currentConfig.automationEnabled,
        )
        val encoded = json.encodeToString(payload)
        cachedStatusJson = encoded
        synchronized(broadcastLock) {
            val count = callbacks.beginBroadcast()
            try {
                for (i in 0 until count) {
                    try {
                        callbacks.getBroadcastItem(i).onStatusChanged(encoded)
                    } catch (_: Throwable) {
                    }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
    }

    private fun appendLog(entry: DecisionLogEntry) {
        synchronized(stateLock) {
            logsList = (listOf(entry) + logsList).take(MAX_LOGS)
            cachedLogsJson = json.encodeToString(logsList)
            saveTextFile(DAEMON_LOGS_FILE, cachedLogsJson)
        }
        broadcastLogs()
    }

    private fun broadcastLogs() {
        val payload = cachedLogsJson
        synchronized(broadcastLock) {
            val count = callbacks.beginBroadcast()
            try {
                for (i in 0 until count) {
                    try {
                        callbacks.getBroadcastItem(i).onLogsChanged(payload)
                    } catch (_: Throwable) {
                    }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
    }

    private fun handleNotification(event: NotificationEvent) {
        if (!currentConfig.notificationsEnabled) return
        val isError = event.level == NotifyLevel.ERROR
        daemonScope.launch(Dispatchers.IO) {
            deliverViaContentProvider(event.title, event.body, isError)
        }
    }

    private fun deliverViaContentProvider(title: String, body: String, isError: Boolean) {
        runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawAm = getService.invoke(null, "activity") as? IBinder
                ?: error("activity service unavailable")
            val amStub = Class.forName("android.app.IActivityManager\$Stub")
            val am = amStub.getMethod("asInterface", IBinder::class.java).invoke(null, rawAm)
                ?: error("IActivityManager.asInterface returned null")

            val token = Binder()
            val getProvider = am.javaClass.getMethod(
                "getContentProviderExternal",
                String::class.java,
                Int::class.javaPrimitiveType,
                IBinder::class.java,
                String::class.java,
            )
            val holder = getProvider.invoke(am, NotificationProvider.AUTHORITY, 0, token, TAG)
                ?: error("getContentProviderExternal returned null")

            try {
                val provider = holder.javaClass.getField("provider").get(holder)
                    ?: error("ContentProviderHolder.provider is null")
                val attr = AttributionSource.Builder(0)
                    .setPackageName("root")
                    .build()
                val extras = Bundle().apply {
                    putString(NotificationProvider.EXTRA_TITLE, title)
                    putString(NotificationProvider.EXTRA_BODY, body)
                    putBoolean(NotificationProvider.EXTRA_IS_ERROR, isError)
                }
                val callMethod = provider.javaClass.getMethod(
                    "call",
                    AttributionSource::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Bundle::class.java,
                )
                callMethod.invoke(
                    provider,
                    attr,
                    NotificationProvider.AUTHORITY,
                    NotificationProvider.METHOD_POST,
                    null,
                    extras,
                )
            } finally {
                runCatching {
                    am.javaClass.getMethod(
                        "removeContentProviderExternalAsUser",
                        String::class.java,
                        IBinder::class.java,
                        Int::class.javaPrimitiveType,
                    ).invoke(am, NotificationProvider.AUTHORITY, token, 0)
                }
            }
            Log.d(TAG, "Delivered notification via ContentProvider: isError=$isError title=$title")
        }.onFailure { t ->
            val cause = t.cause ?: t
            Log.w(TAG, "deliverViaContentProvider failed: ${cause.javaClass.simpleName}: ${cause.message}")
        }
    }

    private fun startKnockObserver() {
        runCatching {
            filesDir.mkdirs()
            val observer = object : FileObserver(filesDir, CLOSE_WRITE or MOVED_TO) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == KNOCK_FILE_NAME && running.get()) {
                        daemonScope.launch(Dispatchers.IO) {
                            deliverBinderToApp()
                        }
                    }
                }
            }
            observer.startWatching()
            knockObserver = observer
        }.onFailure {
            Log.w(TAG, "Failed starting FileObserver on filesDir", it)
        }
    }

    private fun deliverBinderToApp() {
        runCatching {
            val nonce = File(filesDir, KNOCK_FILE_NAME)
                .takeIf { it.isFile }
                ?.readText()
                ?.trim()
                .orEmpty()
            val bundle = Bundle().apply {
                putBinder(DirectHandshake.EXTRA_BINDER, binder)
            }
            val intent = Intent(DirectHandshake.ACTION_DIRECT_BINDER).apply {
                setPackage(packageName)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                putExtra(DirectHandshake.EXTRA_NONCE, nonce)
                putExtra(DirectHandshake.EXTRA_BUNDLE, bundle)
            }
            sendBroadcast(intent)
            Log.d(TAG, "Sent direct foreground broadcast (nonce=${nonce.take(8)})")
        }.onFailure {
            Log.w(TAG, "deliverBinderToApp failed: ${it.message}")
        }
    }

    private fun startIpMonitorLoop() {
        val thread = Thread(
            {
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    try {
                        val proc = ProcessBuilder("/system/bin/ip", "monitor", "link", "addr")
                            .redirectErrorStream(true)
                            .start()
                        monitorProcess = proc
                        proc.inputStream.bufferedReader().use { reader ->
                            while (running.get()) {
                                val line = reader.readLine() ?: break
                                if (TUN_OR_WLAN_REGEX.containsMatchIn(line)) {
                                    scheduleRefresh(delayMs = 150L)
                                    scheduleFollowUpRefresh(delayMs = 1_200L)
                                }
                            }
                        }
                        proc.waitFor()
                    } catch (_: InterruptedException) {
                        break
                    } catch (e: Throwable) {
                        Log.w(TAG, "ip monitor error: ${e.message}")
                    } finally {
                        monitorProcess?.destroy()
                        monitorProcess = null
                    }
                    if (running.get()) {
                        try {
                            Thread.sleep(2_000L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            },
            "NetPilot-IpMonitor",
        )
        thread.isDaemon = true
        thread.start()
        monitorThread = thread
    }

    private fun scheduleRefresh(delayMs: Long) {
        synchronized(refreshScheduler) {
            val targetAt = System.currentTimeMillis() + delayMs
            if (pendingRefresh?.isDone == false && targetAt >= pendingRunAtMs) {
                return
            }
            pendingRefresh?.cancel(false)
            pendingRunAtMs = targetAt
            pendingRefresh = refreshScheduler.schedule(
                { performRefresh() },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun scheduleFollowUpRefresh(delayMs: Long) {
        synchronized(refreshScheduler) {
            pendingFollowUpRefresh?.cancel(false)
            pendingFollowUpRefresh = refreshScheduler.schedule(
                { performRefresh() },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun performRefresh() {
        synchronized(refreshScheduler) {
            pendingRunAtMs = Long.MAX_VALUE
        }
        try {
            val wifiRes = runCmd("/system/bin/cmd", "wifi", "status")
            val wifi = if (wifiRes.exitCode == 0) WifiStatusParser.parseOrNull(wifiRes.output) else null
            if (wifi == null) {
                handleProbeFailure("wifi", wifiRes)
                return
            }

            val connRes = runCmd("/system/bin/dumpsys", "connectivity")
            val netIfaces = File("/sys/class/net").list()?.toList().orEmpty()
            val vpn = if (connRes.exitCode == 0) {
                ConnectivityVpnParser.parseOrNull(connRes.output, netIfaces)
            } else {
                null
            }
            if (vpn == null) {
                handleProbeFailure("connectivity", connRes)
                return
            }

            consecutiveProbeFailures.set(0)
            val snapshot = EnvSnapshot(
                wifiEnabled = wifi.enabled,
                wifiConnected = wifi.connected,
                ssid = wifi.ssid,
                activeVpn = registry.classify(vpn.packageName, vpn.interfaceName),
                timestampMs = System.currentTimeMillis(),
            )
            daemonScope.launch {
                reconciler.onSnapshot(snapshot)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to refresh snapshot", t)
        }
    }

    private fun handleProbeFailure(probeName: String, res: CmdResult) {
        val snippet = res.output.lineSequence().firstOrNull().orEmpty().take(160)
        val attempts = consecutiveProbeFailures.incrementAndGet()
        Log.w(TAG, "Probe '$probeName' failed (exit=${res.exitCode}, attempt=$attempts): $snippet")
        if (attempts <= MAX_PROBE_RETRIES) {
            scheduleRefresh(delayMs = PROBE_RETRY_DELAY_MS)
        }
    }

    private fun startSfaInternal(): String {
        val res = runCmd("/system/bin/am", "start-foreground-service", "-n", SFA_VPN_COMPONENT)
        return if (res.exitCode == 0) "OK" else "ERR: exit=${res.exitCode} ${res.output.trim()}"
    }

    private fun stopSfaInternal(): String {
        val res = runCmd("/system/bin/am", "broadcast", "-a", SFA_ACTION_CLOSE, "-p", SFA_PACKAGE)
        return if (res.exitCode == 0) "OK" else "ERR: exit=${res.exitCode} ${res.output.trim()}"
    }

    private fun stopUnknownVpnInternal(packageName: String): String {
        return runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "vpn_management") as? IBinder
                ?: return "ERR: vpn_management service unavailable"
            val stubClass = Class.forName("android.net.IVpnManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val vpnManager = asInterface.invoke(null, rawBinder)
                ?: return "ERR: IVpnManager.asInterface returned null"
            val prepareVpn = vpnManager.javaClass.getMethod(
                "prepareVpn",
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
            )
            val ok = prepareVpn.invoke(vpnManager, packageName, "[Legacy VPN]", 0) as? Boolean ?: true
            if (ok) "OK" else "ERR: prepareVpn returned false"
        }.getOrElse { t ->
            val cause = t.cause ?: t
            "ERR: ${cause.javaClass.simpleName}: ${cause.message}"
        }
    }

    private fun asResult(reply: String): Result<Unit> =
        if (reply == "OK") Result.success(Unit) else Result.failure(IllegalStateException(reply))

    private data class CmdResult(val exitCode: Int, val output: String)

    private fun runCmd(vararg command: String, timeoutMs: Long = 5_000L): CmdResult {
        return try {
            val proc = ProcessBuilder(*command)
                .redirectErrorStream(true)
                .start()
            val outBuilder = StringBuilder()
            val readerThread = Thread {
                try {
                    proc.inputStream.bufferedReader().use { reader ->
                        outBuilder.append(reader.readText())
                    }
                } catch (_: Throwable) {
                }
            }
            readerThread.start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                readerThread.join(500)
                val out = if (readerThread.isAlive) "" else ": $outBuilder"
                CmdResult(-1, "timeout after ${timeoutMs}ms$out")
            } else {
                readerThread.join(2_000)
                if (readerThread.isAlive) {
                    CmdResult(-1, "reader thread did not finish")
                } else {
                    CmdResult(proc.exitValue(), outBuilder.toString())
                }
            }
        } catch (t: Throwable) {
            CmdResult(-1, t.message ?: t.javaClass.simpleName)
        }
    }
}
