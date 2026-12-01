package io.github.netpilot.root

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import io.github.netpilot.data.ConfigRepository
import io.github.netpilot.engine.AutomationConfig
import io.github.netpilot.engine.DaemonStatusPayload
import io.github.netpilot.engine.DecisionLogEntry
import io.github.netpilot.engine.EngineState
import io.github.netpilot.engine.ReconcilerState
import io.github.netpilot.engine.VpnAdapterRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

enum class RootAvailability {
    Checking,
    Connected,
    RootDenied,
    Disconnected,
}

class RootBridge(
    private val context: Context,
    private val scope: CoroutineScope,
    private val registry: VpnAdapterRegistry,
    private val configRepository: ConfigRepository,
    private val onDaemonActiveDetected: () -> Unit,
) {
    companion object {
        private const val TAG = "RootBridge"
        private const val KNOCK_FILE_NAME = "ui_knock"
        private const val KNOCK_TIMEOUT_MS = 250L
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _availability = MutableStateFlow(RootAvailability.Disconnected)
    val availability: StateFlow<RootAvailability> = _availability.asStateFlow()

    private val _reconcilerState = MutableStateFlow(ReconcilerState())
    val reconcilerState: StateFlow<ReconcilerState> = _reconcilerState.asStateFlow()

    private val _logs = MutableStateFlow<List<DecisionLogEntry>>(emptyList())
    val logs: StateFlow<List<DecisionLogEntry>> = _logs.asStateFlow()

    private val lock = Any()
    private val syncCoordinator = DaemonSyncCoordinator()
    private var uiBoundWanted = false
    private var bindInFlight = false
    private var libsuBound = false
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private var knockDeferred: CompletableDeferred<IAutoVpnRoot?>? = null
    private var pendingKnockNonce: String? = null
    private var connectWaiters = mutableListOf<CompletableDeferred<IAutoVpnRoot?>>()
    private var activeRawBinder: IBinder? = null
    private var activeDeathRecipient: IBinder.DeathRecipient? = null

    @Volatile
    private var rootService: IAutoVpnRoot? = null

    private val directReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != DirectHandshake.ACTION_DIRECT_BINDER) return
            val expected = synchronized(lock) { pendingKnockNonce }
            val gotNonce = intent.getStringExtra(DirectHandshake.EXTRA_NONCE)
            if (expected != null && gotNonce != expected) {
                Log.w(TAG, "Ignored direct binder broadcast with mismatched nonce")
                return
            }
            val bundle = intent.getBundleExtra(DirectHandshake.EXTRA_BUNDLE)
            val rawBinder = bundle?.getBinder(DirectHandshake.EXTRA_BINDER) ?: return
            onDirectBinderDelivered(rawBinder)
        }
    }

    init {
        ContextCompat.registerReceiver(
            context,
            directReceiver,
            IntentFilter(DirectHandshake.ACTION_DIRECT_BINDER),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun daemonIntent(): Intent =
        Intent(context, AutoVpnRootService::class.java).addCategory(RootService.CATEGORY_DAEMON_MODE)

    private val envCallback = object : IRootEnvCallback.Stub() {
        override fun onStatusChanged(statusJson: String?) {
            applyStatusJson(statusJson)
        }

        override fun onLogsChanged(logsJson: String?) {
            applyLogsJson(logsJson)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service != null) {
                handleBinderConnected(service, fromLibsu = true)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            val deadBinder: IBinder?
            synchronized(lock) {
                libsuBound = false
                deadBinder = activeRawBinder
            }
            if (deadBinder != null) {
                handleBinderDied(deadBinder)
            }
        }
    }

    fun onDirectBinderDelivered(rawBinder: IBinder) {
        handleBinderConnected(rawBinder, fromLibsu = false)
    }

    private fun handleBinderConnected(rawBinder: IBinder, fromLibsu: Boolean) {
        val iface = IAutoVpnRoot.Stub.asInterface(rawBinder)
        val waiters: List<CompletableDeferred<IAutoVpnRoot?>>
        val knockWaiter: CompletableDeferred<IAutoVpnRoot?>?

        synchronized(lock) {
            if (rootService?.asBinder() === rawBinder) {
                if (fromLibsu) libsuBound = true
                return
            }
            val oldBinder = activeRawBinder
            val oldRecipient = activeDeathRecipient
            if (oldBinder != null && oldRecipient != null) {
                runCatching { oldBinder.unlinkToDeath(oldRecipient, 0) }
            }

            val recipient = IBinder.DeathRecipient { handleBinderDied(rawBinder) }
            runCatching { rawBinder.linkToDeath(recipient, 0) }

            activeRawBinder = rawBinder
            activeDeathRecipient = recipient
            rootService = iface
            bindInFlight = false
            reconnectAttempt = 0
            reconnectJob?.cancel()
            reconnectJob = null
            if (fromLibsu) {
                libsuBound = true
            }
            knockWaiter = knockDeferred
            knockDeferred = null
            pendingKnockNonce = null
            waiters = connectWaiters.toList()
            connectWaiters.clear()
        }

        _availability.value = RootAvailability.Connected
        Log.d(TAG, "Daemon connected via ${if (fromLibsu) "libsu" else "direct-broadcast"}")
        knockWaiter?.complete(iface)
        waiters.forEach { it.complete(iface) }

        scope.launch(Dispatchers.IO) {
            runCatching {
                if (synchronized(lock) { uiBoundWanted }) {
                    iface.registerCallback(envCallback)
                    if (!synchronized(lock) { uiBoundWanted }) {
                        runCatching { iface.unregisterCallback(envCallback) }
                    }
                }
                val rawStatus = iface.statusJson
                applyStatusJson(rawStatus)
                if (synchronized(lock) { uiBoundWanted }) {
                    applyLogsJson(iface.logsJson)
                }
                val daemonRunning = parseAutomationEnabled(rawStatus)
                val appConfig = configRepository.config.value
                val cfgJson = json.encodeToString(appConfig)
                when (syncCoordinator.decideOnConnect(daemonRunning, appConfig.automationEnabled)) {
                    DaemonConnectAction.STOP_DAEMON -> iface.stopAutomation()
                    DaemonConnectAction.START_DAEMON -> iface.startAutomation(cfgJson)
                    DaemonConnectAction.UPDATE_CONFIG -> iface.updateConfig(cfgJson)
                }
                if (synchronized(lock) { uiBoundWanted }) {
                    iface.requestRefresh()
                }
            }.onFailure {
                Log.w(TAG, "Failed syncing with daemon on connect", it)
            }
        }
    }

    private fun handleBinderDied(deadBinder: IBinder) {
        val shouldReconnect: Boolean
        val waiters: List<CompletableDeferred<IAutoVpnRoot?>>
        synchronized(lock) {
            if (activeRawBinder !== deadBinder) return
            activeRawBinder = null
            activeDeathRecipient = null
            rootService = null
            bindInFlight = false
            libsuBound = false
            shouldReconnect = uiBoundWanted
            waiters = connectWaiters.toList()
            connectWaiters.clear()
        }
        waiters.forEach { it.complete(null) }
        _availability.value = RootAvailability.Disconnected
        if (shouldReconnect) {
            scheduleReconnect()
        }
    }

    fun bindForUi(forceRecheckRoot: Boolean = false) {
        synchronized(lock) {
            uiBoundWanted = true
        }
        ensureBound(forceRecheckRoot = forceRecheckRoot)
    }

    fun unbindForUi(stopDaemonIfIdle: Boolean) {
        val svc: IAutoVpnRoot?
        val rawBinder: IBinder?
        val recipient: IBinder.DeathRecipient?
        val wasLibsuBound: Boolean
        synchronized(lock) {
            uiBoundWanted = false
            reconnectJob?.cancel()
            reconnectJob = null
            reconnectAttempt = 0
            svc = rootService
            rawBinder = activeRawBinder
            recipient = activeDeathRecipient
            wasLibsuBound = libsuBound
            rootService = null
            activeRawBinder = null
            activeDeathRecipient = null
            bindInFlight = false
            libsuBound = false
        }
        if (rawBinder != null && recipient != null) {
            runCatching { rawBinder.unlinkToDeath(recipient, 0) }
        }
        _availability.value = RootAvailability.Disconnected

        scope.launch(Dispatchers.IO) {
            if (svc != null) {
                runCatching { svc.updateConfig(json.encodeToString(configRepository.config.value)) }
                runCatching { svc.unregisterCallback(envCallback) }
                if (stopDaemonIfIdle) {
                    runCatching { svc.notifyUiClosed() }
                }
            }
            withContext(Dispatchers.Main.immediate) {
                if (wasLibsuBound) {
                    runCatching { RootService.unbind(serviceConnection) }
                        .onFailure { Log.w(TAG, "RootService.unbind failed", it) }
                }
                if (stopDaemonIfIdle && svc == null) {
                    runCatching { RootService.stop(daemonIntent()) }
                        .onFailure { Log.w(TAG, "RootService.stop failed", it) }
                }
            }
        }
    }

    private fun ensureBound(forceRecheckRoot: Boolean = false) {
        synchronized(lock) {
            if (rootService?.asBinder()?.isBinderAlive == true || bindInFlight) return
            bindInFlight = true
        }

        val wasRootDenied = _availability.value == RootAvailability.RootDenied

        scope.launch {
            _availability.value = RootAvailability.Checking

            if (!(forceRecheckRoot && wasRootDenied)) {
                val nonce = UUID.randomUUID().toString()
                val knockWaiter = CompletableDeferred<IAutoVpnRoot?>()
                synchronized(lock) {
                    if (rootService?.asBinder()?.isBinderAlive == true) {
                        bindInFlight = false
                        return@launch
                    }
                    pendingKnockNonce = nonce
                    knockDeferred = knockWaiter
                }
                withContext(Dispatchers.IO) {
                    runCatching {
                        context.filesDir.mkdirs()
                        File(context.filesDir, KNOCK_FILE_NAME).writeText(nonce)
                    }
                }
                val delivered = withTimeoutOrNull(KNOCK_TIMEOUT_MS) { knockWaiter.await() }
                synchronized(lock) {
                    if (knockDeferred === knockWaiter) {
                        knockDeferred = null
                        pendingKnockNonce = null
                    }
                }
                if (delivered != null) {
                    return@launch
                }
            }

            val hasRoot = withContext(Dispatchers.IO) {
                runCatching {
                    if (forceRecheckRoot) {
                        Shell.getCachedShell()?.let {
                            if (!it.isRoot) it.close()
                        }
                    }
                    Shell.getShell().isRoot
                }.getOrDefault(false)
            }
            if (!hasRoot) {
                val waiters: List<CompletableDeferred<IAutoVpnRoot?>>
                synchronized(lock) {
                    bindInFlight = false
                    waiters = connectWaiters.toList()
                    connectWaiters.clear()
                }
                _availability.value = RootAvailability.RootDenied
                waiters.forEach { it.complete(null) }
                return@launch
            }
            withContext(Dispatchers.Main) {
                val stillNeedBind = synchronized(lock) {
                    rootService?.asBinder()?.isBinderAlive != true && (uiBoundWanted || connectWaiters.isNotEmpty())
                }
                if (!stillNeedBind) {
                    synchronized(lock) { bindInFlight = false }
                    return@withContext
                }
                synchronized(lock) { libsuBound = true }
                runCatching {
                    RootService.bind(daemonIntent(), serviceConnection)
                }.onFailure {
                    val waiters: List<CompletableDeferred<IAutoVpnRoot?>>
                    synchronized(lock) {
                        bindInFlight = false
                        libsuBound = false
                        waiters = connectWaiters.toList()
                        connectWaiters.clear()
                    }
                    waiters.forEach { w -> w.complete(null) }
                    _availability.value = RootAvailability.Disconnected
                    Log.e(TAG, "RootService.bind failed", it)
                    if (synchronized(lock) { uiBoundWanted }) {
                        scheduleReconnect()
                    }
                }
            }
        }
    }

    private suspend fun awaitService(timeoutMs: Long = 10_000L): IAutoVpnRoot? {
        rootService?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        val deferred = CompletableDeferred<IAutoVpnRoot?>()
        synchronized(lock) {
            rootService?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
            connectWaiters.add(deferred)
        }
        ensureBound(forceRecheckRoot = false)
        return withTimeoutOrNull(timeoutMs) { deferred.await() }
    }

    private fun scheduleReconnect() {
        val shouldSchedule = synchronized(lock) {
            uiBoundWanted && reconnectJob?.isActive != true
        }
        if (!shouldSchedule) return
        reconnectJob = scope.launch {
            val delayMs = (1_000L shl reconnectAttempt.coerceAtMost(4)).coerceAtMost(15_000L)
            reconnectAttempt++
            delay(delayMs)
            if (synchronized(lock) { uiBoundWanted }) {
                ensureBound(forceRecheckRoot = false)
            }
        }
    }

    fun markStartRequested(): Long = syncCoordinator.markStartRequested()

    fun markStopRequested(): Long = syncCoordinator.markStopRequested()

    suspend fun startAutomation(config: AutomationConfig, requestEpoch: Long? = null): Result<Unit> {
        val epoch = requestEpoch ?: syncCoordinator.markStartRequested()
        if (!syncCoordinator.isCurrentEpoch(epoch)) return Result.success(Unit)
        return withContext(Dispatchers.IO) {
            val svc = awaitService() ?: return@withContext Result.failure(IllegalStateException("Root 服务连接失败"))
            if (!syncCoordinator.isCurrentEpoch(epoch)) {
                releaseHeadlessBinderIfUnwanted(svc)
                return@withContext Result.success(Unit)
            }
            val res = runCatching {
                svc.startAutomation(json.encodeToString(config))
            }
            releaseHeadlessBinderIfUnwanted(svc)
            res
        }
    }

    suspend fun stopAutomation(stopDaemonImmediately: Boolean, requestEpoch: Long? = null): Result<Unit> {
        val epoch = requestEpoch ?: syncCoordinator.markStopRequested()
        if (!syncCoordinator.isCurrentEpoch(epoch)) return Result.success(Unit)
        return withContext(Dispatchers.IO) {
            val svc = rootService ?: if (stopDaemonImmediately) awaitService(timeoutMs = 1_500L) else null
            if (!syncCoordinator.isCurrentEpoch(epoch)) {
                if (svc != null) {
                    releaseHeadlessBinderIfUnwanted(svc)
                }
                return@withContext Result.success(Unit)
            }
            val res = if (svc != null) {
                runCatching { svc.stopAutomation() }
            } else {
                Result.success(Unit)
            }
            if (stopDaemonImmediately && syncCoordinator.isCurrentEpoch(epoch)) {
                var oldRaw: IBinder? = null
                var oldRecipient: IBinder.DeathRecipient? = null
                val wasLibsu = synchronized(lock) {
                    if (!syncCoordinator.isCurrentEpoch(epoch)) {
                        false
                    } else {
                        val prev = libsuBound
                        if (!uiBoundWanted) {
                            oldRaw = activeRawBinder
                            oldRecipient = activeDeathRecipient
                            activeRawBinder = null
                            activeDeathRecipient = null
                            libsuBound = false
                            rootService = null
                        }
                        prev
                    }
                }
                val raw = oldRaw
                val recipient = oldRecipient
                if (raw != null && recipient != null) {
                    runCatching { raw.unlinkToDeath(recipient, 0) }
                }
                withContext(Dispatchers.Main) {
                    if (!synchronized(lock) { uiBoundWanted } && syncCoordinator.isCurrentEpoch(epoch)) {
                        runCatching { svc?.unregisterCallback(envCallback) }
                        runCatching { svc?.notifyUiClosed() }
                        if (wasLibsu) {
                            runCatching { RootService.unbind(serviceConnection) }
                        }
                        if (svc == null) {
                            runCatching { RootService.stop(daemonIntent()) }
                        }
                    }
                }
            }
            res
        }
    }

    suspend fun syncConfig(config: AutomationConfig) = withContext(Dispatchers.IO) {
        val hadBinder = rootService?.asBinder()?.isBinderAlive == true
        val svc = rootService?.takeIf { it.asBinder().isBinderAlive }
            ?: if (config.automationEnabled) awaitService(timeoutMs = 2_000L) else null
        if (svc == null) return@withContext
        runCatching { svc.updateConfig(json.encodeToString(config)) }
            .onFailure { Log.w(TAG, "syncConfig failed", it) }
        if (!hadBinder) {
            releaseHeadlessBinderIfUnwanted(svc)
        }
    }

    suspend fun refreshStatusOnce() = withContext(Dispatchers.IO) {
        val hadBinder = rootService?.asBinder()?.isBinderAlive == true
        val svc = rootService?.takeIf { it.asBinder().isBinderAlive }
            ?: awaitService(timeoutMs = 1_000L)
            ?: return@withContext
        runCatching { applyStatusJson(svc.statusJson) }
            .onFailure { Log.w(TAG, "refreshStatusOnce failed", it) }
        if (!hadBinder) {
            releaseHeadlessBinderIfUnwanted(svc)
        }
    }

    private suspend fun releaseHeadlessBinderIfUnwanted(svc: IAutoVpnRoot) {
        if (synchronized(lock) { uiBoundWanted }) return
        var oldRaw: IBinder? = null
        var oldRecipient: IBinder.DeathRecipient? = null
        val wasLibsu = synchronized(lock) {
            if (uiBoundWanted) {
                false
            } else {
                oldRaw = activeRawBinder
                oldRecipient = activeDeathRecipient
                activeRawBinder = null
                activeDeathRecipient = null
                val prev = libsuBound
                libsuBound = false
                rootService = null
                prev
            }
        }
        val raw = oldRaw
        val recipient = oldRecipient
        if (raw != null && recipient != null) {
            runCatching { raw.unlinkToDeath(recipient, 0) }
        }
        withContext(Dispatchers.Main) {
            if (!synchronized(lock) { uiBoundWanted }) {
                runCatching { svc.unregisterCallback(envCallback) }
                if (wasLibsu) {
                    runCatching { RootService.unbind(serviceConnection) }
                }
            }
        }
    }

    fun resumeFromOverride() {
        scope.launch(Dispatchers.IO) {
            runCatching { rootService?.resumeFromOverride() }
        }
    }

    fun retryNow() {
        scope.launch(Dispatchers.IO) {
            runCatching { rootService?.retryNow() }
        }
    }

    fun clearLogs() {
        scope.launch(Dispatchers.IO) {
            runCatching { rootService?.clearLogs() }
        }
    }

    fun requestRefresh() {
        scope.launch(Dispatchers.IO) {
            val svc = rootService
            if (svc == null) {
                if (synchronized(lock) { uiBoundWanted }) {
                    ensureBound()
                }
            } else {
                runCatching { svc.requestRefresh() }
                    .onFailure { Log.w(TAG, "requestRefresh failed", it) }
            }
        }
    }

    suspend fun getSavedWifiSsids(): Result<List<String>> = withContext(Dispatchers.IO) {
        val svc = rootService ?: return@withContext Result.failure(IllegalStateException("Root 服务未连接"))
        runCatching { svc.savedWifiSsids.orEmpty() }
    }

    suspend fun startSfa(): Result<Unit> = executeRootCommand { it.startSfa() }

    suspend fun stopSfa(): Result<Unit> = executeRootCommand { it.stopSfa() }

    private suspend fun executeRootCommand(block: (IAutoVpnRoot) -> String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val svc = rootService ?: return@withContext Result.failure(IllegalStateException("Root 服务未连接"))
            runCatching {
                val reply = block(svc)
                if (reply == "OK") {
                    Unit
                } else {
                    throw IllegalStateException(reply)
                }
            }
        }

    private fun parseAutomationEnabled(statusJson: String?): Boolean {
        if (statusJson.isNullOrBlank() || statusJson == "{}") return false
        return runCatching {
            json.decodeFromString<DaemonStatusPayload>(statusJson).automationEnabled
        }.getOrDefault(false)
    }

    private fun applyStatusJson(statusJson: String?) {
        if (statusJson.isNullOrBlank() || statusJson == "{}") return
        runCatching {
            val payload = json.decodeFromString<DaemonStatusPayload>(statusJson)
            val parsedState = payload.toReconcilerState(registry)
            _reconcilerState.value = if (syncCoordinator.isStopRequested() && payload.automationEnabled) {
                parsedState.copy(engineState = EngineState.Paused)
            } else {
                parsedState
            }
            if (syncCoordinator.shouldAdoptDaemonActive(
                    daemonRunning = payload.automationEnabled,
                    localAutomationEnabled = configRepository.config.value.automationEnabled,
                )
            ) {
                onDaemonActiveDetected()
            }
        }.onFailure {
            Log.w(TAG, "Failed parsing status JSON", it)
        }
    }

    private fun applyLogsJson(logsJson: String?) {
        if (logsJson.isNullOrBlank()) return
        runCatching {
            _logs.value = json.decodeFromString<List<DecisionLogEntry>>(logsJson)
        }.onFailure {
            Log.w(TAG, "Failed parsing logs JSON", it)
        }
    }
}
