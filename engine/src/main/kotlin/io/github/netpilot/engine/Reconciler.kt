package io.github.netpilot.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class Reconciler(
    private val scope: CoroutineScope,
    private val registry: VpnAdapterRegistry,
    private val unknownVpnStopper: UnknownVpnStopper,
    private val clock: () -> Long = System::currentTimeMillis,
    private val convergenceTimeoutMs: Long = 10_000L,
    private val convergencePollIntervalMs: Long = 600L,
    private val postCommandGraceMs: Long = 1_500L,
    private val retryDelaysMs: List<Long> = listOf(10_000L, 30_000L, 120_000L),
    private val onRequestRefresh: () -> Unit = {},
    private val onNotify: (NotificationEvent) -> Unit = {},
    private val onLog: (DecisionLogEntry) -> Unit = {},
) {
    private val stateLock = Mutex()
    private val snapshotsFlow = MutableStateFlow<EnvSnapshot?>(null)
    private val _state = MutableStateFlow(ReconcilerState())
    val state: StateFlow<ReconcilerState> = _state.asStateFlow()

    private var currentConfig = AutomationConfig()
    private var currentSnapshot: EnvSnapshot? = null
    private var lastDecision: RuleDecision? = null
    private var manuallyPaused = false

    private var debounceJob: Job? = null
    private var debouncingRuleId: String? = null
    private var debouncingTarget: VpnTarget? = null
    private var debouncingDurationMs: Long = -1L
    private var debouncingStartedAtMs: Long = 0L

    private var backoffJob: Job? = null
    private var backoffAttempt = 0

    private var applyJob: Job? = null
    private var pendingReevaluate = false
    private var lastCommandFinishedAtMs = Long.MIN_VALUE / 4

    suspend fun onConfigChanged(config: AutomationConfig) {
        stateLock.withLock {
            val prevConfig = currentConfig
            currentConfig = config
            if (!prevConfig.automationEnabled && config.automationEnabled) {
                backoffAttempt = 0
            }
            val snap = currentSnapshot
            if (snap != null) {
                val prevDecision = lastDecision
                val newDecision = RuleEvaluator.evaluate(snap, config)
                lastDecision = newDecision
                if (prevConfig.takeoverUnknownVpn != config.takeoverUnknownVpn ||
                    prevDecision?.target != newDecision.target ||
                    prevDecision.matchedRuleId != newDecision.matchedRuleId
                ) {
                    backoffAttempt = 0
                    cancelBackoffLocked()
                    if (config.automationEnabled && !manuallyPaused) {
                        val curEngine = _state.value.engineState
                        if (curEngine is EngineState.Error || curEngine is EngineState.Backoff) {
                            _state.value = _state.value.copy(engineState = EngineState.Idle)
                        }
                    }
                }
                if (config.automationEnabled && !manuallyPaused) {
                    val curEngine = _state.value.engineState
                    if (curEngine is EngineState.Overridden &&
                        (
                            newDecision.matchedRuleId != curEngine.overriddenRuleId ||
                                prevDecision?.target != newDecision.target ||
                                newDecision.target is VpnTarget.Keep ||
                                matchesTarget(snap.activeVpn, newDecision.target)
                            )
                    ) {
                        _state.value = _state.value.copy(engineState = EngineState.Idle)
                    }
                }
                reconcileLocked(skipDebounce = false)
            } else {
                val engineState = if (!config.automationEnabled || manuallyPaused) {
                    EngineState.Paused
                } else {
                    EngineState.Idle
                }
                _state.value = _state.value.copy(engineState = engineState)
            }
        }
    }

    suspend fun onSnapshot(snapshot: EnvSnapshot) {
        var overrideLog: DecisionLogEntry? = null
        var overrideNotify: NotificationEvent? = null
        stateLock.withLock {
            val prev = currentSnapshot
            val prevDecision = lastDecision
            currentSnapshot = snapshot
            snapshotsFlow.value = snapshot

            val newDecision = RuleEvaluator.evaluate(snapshot, currentConfig)
            lastDecision = newDecision

            val isApplying = applyJob?.isActive == true
            val isPaused = !currentConfig.automationEnabled || manuallyPaused
            val currentEngine = _state.value.engineState

            if (!isApplying && !isPaused && prev != null && snapshot.activeVpn != prev.activeVpn) {
                val outsideGrace = (clock() - lastCommandFinishedAtMs) > postCommandGraceMs
                val sameRuleAsPrev = newDecision.matchedRuleId == prevDecision?.matchedRuleId
                if (outsideGrace &&
                    sameRuleAsPrev &&
                    (currentEngine is EngineState.Idle || currentEngine is EngineState.Debouncing) &&
                    _state.value.yieldingToUnknownVpn == null &&
                    newDecision.target !is VpnTarget.Keep &&
                    !matchesTarget(snapshot.activeVpn, newDecision.target)
                ) {
                    cancelDebounceLocked()
                    val overridden = EngineState.Overridden(
                        overriddenRuleId = newDecision.matchedRuleId,
                        actualVpn = snapshot.activeVpn,
                    )
                    _state.value = ReconcilerState(
                        snapshot = snapshot,
                        decision = newDecision,
                        engineState = overridden,
                        yieldingToUnknownVpn = null,
                    )
                    overrideLog = DecisionLogEntry(
                        timestampMs = clock(),
                        wifiSummary = formatWifi(snapshot),
                        vpnSummary = formatVpn(snapshot.activeVpn),
                        matchedRule = newDecision.matchedRuleName,
                        action = "检测到手动操作",
                        outcome = "已暂停自动控制（直到规则变化）",
                    )
                    overrideNotify = NotificationEvent(
                        level = NotifyLevel.INFO,
                        title = "NetPilot 已暂停自动控制",
                        body = "检测到手动操作（当前：${formatVpn(snapshot.activeVpn)}），「${newDecision.matchedRuleName}」已暂时让路，规则变化后自动恢复",
                    )
                    return@withLock
                }
            }

            if (currentEngine is EngineState.Overridden) {
                if (newDecision.matchedRuleId != currentEngine.overriddenRuleId) {
                    _state.value = _state.value.copy(engineState = EngineState.Idle)
                    reconcileLocked(skipDebounce = false)
                } else {
                    _state.value = _state.value.copy(
                        snapshot = snapshot,
                        decision = newDecision,
                    )
                }
                return@withLock
            }

            if (currentEngine is EngineState.Error || currentEngine is EngineState.Backoff) {
                val envOrDecisionChanged = prev == null ||
                    wifiChanged(prev, snapshot) ||
                    newDecision.matchedRuleId != prevDecision?.matchedRuleId ||
                    newDecision.target != prevDecision?.target
                val targetSatisfied = newDecision.target is VpnTarget.Keep ||
                    matchesTarget(snapshot.activeVpn, newDecision.target)
                if (envOrDecisionChanged || targetSatisfied) {
                    cancelBackoffLocked()
                    backoffAttempt = 0
                    _state.value = _state.value.copy(engineState = EngineState.Idle)
                    reconcileLocked(skipDebounce = false)
                } else {
                    _state.value = _state.value.copy(
                        snapshot = snapshot,
                        decision = newDecision,
                    )
                }
                return@withLock
            }

            reconcileLocked(skipDebounce = false)
        }
        overrideLog?.let(onLog)
        overrideNotify?.let(onNotify)
    }

    suspend fun setPaused(paused: Boolean) {
        stateLock.withLock {
            manuallyPaused = paused
            if (!paused) {
                cancelBackoffLocked()
                backoffAttempt = 0
                if (_state.value.engineState is EngineState.Paused ||
                    _state.value.engineState is EngineState.Error ||
                    _state.value.engineState is EngineState.Backoff
                ) {
                    _state.value = _state.value.copy(engineState = EngineState.Idle)
                }
            }
            reconcileLocked(skipDebounce = true)
        }
    }

    suspend fun resumeFromOverride() {
        stateLock.withLock {
            if (_state.value.engineState is EngineState.Overridden) {
                _state.value = _state.value.copy(engineState = EngineState.Idle)
                reconcileLocked(skipDebounce = true)
            }
        }
    }

    suspend fun retryNow() {
        stateLock.withLock {
            val cur = _state.value.engineState
            if (cur is EngineState.Error || cur is EngineState.Backoff) {
                cancelBackoffLocked()
                backoffAttempt = 0
                _state.value = _state.value.copy(engineState = EngineState.Idle)
                reconcileLocked(skipDebounce = true)
            }
        }
    }

    private fun reconcileLocked(skipDebounce: Boolean) {
        val snapshot = currentSnapshot
        val decision = if (snapshot != null) RuleEvaluator.evaluate(snapshot, currentConfig) else null
        lastDecision = decision

        if (!currentConfig.automationEnabled || manuallyPaused) {
            cancelDebounceLocked()
            cancelBackoffLocked()
            applyJob?.cancel()
            applyJob = null
            pendingReevaluate = false
            _state.value = ReconcilerState(
                snapshot = snapshot,
                decision = decision,
                engineState = EngineState.Paused,
                yieldingToUnknownVpn = null,
            )
            return
        }

        if (snapshot == null || decision == null) {
            _state.value = ReconcilerState(
                snapshot = null,
                decision = null,
                engineState = EngineState.Idle,
                yieldingToUnknownVpn = null,
            )
            return
        }

        val currentEngine = _state.value.engineState
        if (currentEngine is EngineState.Overridden ||
            currentEngine is EngineState.Error ||
            currentEngine is EngineState.Backoff
        ) {
            _state.value = _state.value.copy(
                snapshot = snapshot,
                decision = decision,
            )
            return
        }

        if (applyJob?.isActive == true) {
            pendingReevaluate = true
            _state.value = _state.value.copy(
                snapshot = snapshot,
                decision = decision,
            )
            return
        }

        if (snapshot.activeVpn is ActiveVpn.Unknown && !currentConfig.takeoverUnknownVpn) {
            cancelDebounceLocked()
            _state.value = ReconcilerState(
                snapshot = snapshot,
                decision = decision,
                engineState = EngineState.Idle,
                yieldingToUnknownVpn = snapshot.activeVpn.packageName,
            )
            return
        }

        if (decision.target is VpnTarget.Keep || matchesTarget(snapshot.activeVpn, decision.target)) {
            cancelDebounceLocked()
            backoffAttempt = 0
            _state.value = ReconcilerState(
                snapshot = snapshot,
                decision = decision,
                engineState = EngineState.Idle,
                yieldingToUnknownVpn = null,
            )
            return
        }

        val effectiveDebounceMs = if (skipDebounce) 0L else decision.debounceMs
        if (effectiveDebounceMs > 0L) {
            val sameRuleAndTarget = debounceJob?.isActive == true &&
                debouncingRuleId == decision.matchedRuleId &&
                debouncingTarget == decision.target
            if (sameRuleAndTarget && debouncingDurationMs == effectiveDebounceMs) {
                _state.value = _state.value.copy(
                    snapshot = snapshot,
                    decision = decision,
                    yieldingToUnknownVpn = null,
                )
                return
            }

            val startedAt = if (sameRuleAndTarget) debouncingStartedAtMs else clock()
            val elapsed = (clock() - startedAt).coerceAtLeast(0L)
            val remainingMs = (effectiveDebounceMs - elapsed).coerceAtLeast(0L)
            if (sameRuleAndTarget && remainingMs <= 0L) {
                cancelDebounceLocked()
                startApplyLocked(snapshot, decision)
                return
            }

            cancelDebounceLocked()
            val executeAt = startedAt + effectiveDebounceMs
            debouncingRuleId = decision.matchedRuleId
            debouncingTarget = decision.target
            debouncingDurationMs = effectiveDebounceMs
            debouncingStartedAtMs = startedAt
            _state.value = ReconcilerState(
                snapshot = snapshot,
                decision = decision,
                engineState = EngineState.Debouncing(decision, executeAt),
                yieldingToUnknownVpn = null,
            )
            debounceJob = scope.launch {
                delay(remainingMs)
                onDebounceExpired()
            }
        } else {
            cancelDebounceLocked()
            startApplyLocked(snapshot, decision)
        }
    }

    private suspend fun onDebounceExpired() {
        stateLock.withLock {
            debouncingRuleId = null
            debouncingTarget = null
            debouncingDurationMs = -1L
            debouncingStartedAtMs = 0L
            debounceJob = null

            val snapshot = currentSnapshot ?: return
            if (!currentConfig.automationEnabled || manuallyPaused) return
            if (_state.value.engineState is EngineState.Overridden) return
            if (applyJob?.isActive == true) {
                pendingReevaluate = true
                return
            }
            val decision = RuleEvaluator.evaluate(snapshot, currentConfig)
            lastDecision = decision
            if (snapshot.activeVpn is ActiveVpn.Unknown && !currentConfig.takeoverUnknownVpn) {
                _state.value = ReconcilerState(snapshot, decision, EngineState.Idle, snapshot.activeVpn.packageName)
                return
            }
            if (decision.target is VpnTarget.Keep || matchesTarget(snapshot.activeVpn, decision.target)) {
                _state.value = ReconcilerState(snapshot, decision, EngineState.Idle, null)
                return
            }
            startApplyLocked(snapshot, decision)
        }
    }

    private suspend fun onBackoffExpired() {
        stateLock.withLock {
            backoffJob = null
            if (!currentConfig.automationEnabled || manuallyPaused) return
            val cur = _state.value.engineState
            if (cur !is EngineState.Backoff) return
            _state.value = _state.value.copy(engineState = EngineState.Idle)
            reconcileLocked(skipDebounce = true)
        }
    }

    private fun startApplyLocked(snapshot: EnvSnapshot, decision: RuleDecision) {
        pendingReevaluate = false
        _state.value = ReconcilerState(
            snapshot = snapshot,
            decision = decision,
            engineState = EngineState.Applying(decision.target, "准备切换"),
            yieldingToUnknownVpn = null,
        )
        applyJob = scope.launch {
            executeApply(decision)
        }
    }

    private suspend fun executeApply(decision: RuleDecision) {
        val startedAt = clock()
        var failureMessage: String? = null
        var snapshotForLog: EnvSnapshot? = null
        var actionLabel = formatTargetAction(decision.target)

        try {
            val initialSnap = stateLock.withLock { currentSnapshot }
            val cfg = stateLock.withLock { currentConfig }
            snapshotForLog = initialSnap
            if (initialSnap == null) return

            var workingSnap = initialSnap

            // 1. Stop unknown VPN if takeover is enabled
            val active = workingSnap.activeVpn
            if (active is ActiveVpn.Unknown) {
                if (!cfg.takeoverUnknownVpn) return
                actionLabel = "接管停止 ${active.packageName} -> ${formatTargetAction(decision.target)}"
                updateApplyStep(decision.target, "正在停止未知 VPN (${active.packageName})")
                val stopUnknownRes = unknownVpnStopper.stopUnknown(active.packageName)
                if (stopUnknownRes.isFailure) {
                    failureMessage = "停止未知 VPN 失败: ${stopUnknownRes.exceptionOrNull()?.message ?: "未知错误"}"
                } else {
                    val stopped = awaitCondition { it.activeVpn is ActiveVpn.None }
                    if (stopped == null) {
                        failureMessage = "等待未知 VPN (${active.packageName}) 断开超时"
                    } else {
                        workingSnap = stopped
                    }
                }
            }

            // 2. Stop existing Known VPN if target differs
            if (failureMessage == null) {
                val curActive = workingSnap.activeVpn
                if (curActive is ActiveVpn.Known && !matchesTarget(curActive, decision.target)) {
                    val oldAdapter = registry.byId(curActive.adapterId)
                    if (oldAdapter == null) {
                        failureMessage = "未找到适配器: ${curActive.adapterId}"
                    } else {
                        updateApplyStep(decision.target, "正在停止 ${oldAdapter.displayName}")
                        val stopRes = oldAdapter.stop()
                        if (stopRes.isFailure) {
                            failureMessage = "停止 ${oldAdapter.displayName} 失败: ${stopRes.exceptionOrNull()?.message ?: "未知错误"}"
                        } else {
                            val stopped = awaitCondition { it.activeVpn is ActiveVpn.None }
                            if (stopped == null) {
                                failureMessage = "等待 ${oldAdapter.displayName} 断开超时"
                            } else {
                                workingSnap = stopped
                            }
                        }
                    }
                }
            }

            // 3. Start target VPN if needed
            if (failureMessage == null && decision.target is VpnTarget.Vpn) {
                val targetVpn = decision.target
                if (!matchesTarget(workingSnap.activeVpn, targetVpn)) {
                    val newAdapter = registry.byId(targetVpn.adapterId)
                    if (newAdapter == null) {
                        failureMessage = "未找到适配器: ${targetVpn.adapterId}"
                    } else {
                        updateApplyStep(targetVpn, "正在启动 ${newAdapter.displayName}")
                        val startRes = newAdapter.start(targetVpn.profile)
                        if (startRes.isFailure) {
                            failureMessage = "启动 ${newAdapter.displayName} 失败: ${startRes.exceptionOrNull()?.message ?: "未知错误"}"
                        } else {
                            val started = awaitCondition { matchesTarget(it.activeVpn, targetVpn) }
                            if (started == null) {
                                failureMessage = "等待 ${newAdapter.displayName} 连接超时"
                            }
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            failureMessage = t.message ?: t::class.simpleName ?: "执行异常"
        }

        val durationMs = (clock() - startedAt).coerceAtLeast(0L)
        var notifyToSend: NotificationEvent? = null
        var logEntry: DecisionLogEntry? = null

        stateLock.withLock {
            lastCommandFinishedAtMs = clock()
            applyJob = null
            val latestSnap = currentSnapshot ?: snapshotForLog
            val wifiSummary = latestSnap?.let(::formatWifi) ?: "未知"
            val vpnSummary = latestSnap?.let { formatVpn(it.activeVpn) } ?: "未知"

            if (failureMessage == null) {
                backoffAttempt = 0
                logEntry = DecisionLogEntry(
                    timestampMs = clock(),
                    wifiSummary = wifiSummary,
                    vpnSummary = vpnSummary,
                    matchedRule = decision.matchedRuleName,
                    action = actionLabel,
                    outcome = "成功",
                    durationMs = durationMs,
                )
                notifyToSend = NotificationEvent(
                    level = NotifyLevel.INFO,
                    title = "NetPilot 已切换",
                    body = "命中「${decision.matchedRuleName}」（$wifiSummary），已执行：$actionLabel",
                )
                if (pendingReevaluate) {
                    pendingReevaluate = false
                    _state.value = _state.value.copy(engineState = EngineState.Idle)
                    reconcileLocked(skipDebounce = false)
                } else {
                    _state.value = _state.value.copy(
                        snapshot = latestSnap,
                        decision = lastDecision ?: decision,
                        engineState = EngineState.Idle,
                        yieldingToUnknownVpn = null,
                    )
                }
            } else {
                val err = failureMessage
                logEntry = DecisionLogEntry(
                    timestampMs = clock(),
                    wifiSummary = wifiSummary,
                    vpnSummary = vpnSummary,
                    matchedRule = decision.matchedRuleName,
                    action = actionLabel,
                    outcome = "失败: $err",
                    durationMs = durationMs,
                )

                val latestDecision = latestSnap?.let { RuleEvaluator.evaluate(it, currentConfig) }
                if (pendingReevaluate && latestDecision != null && latestDecision.target != decision.target) {
                    pendingReevaluate = false
                    backoffAttempt = 0
                    _state.value = _state.value.copy(engineState = EngineState.Idle)
                    reconcileLocked(skipDebounce = false)
                } else {
                    pendingReevaluate = false
                    if (backoffAttempt < retryDelaysMs.size) {
                        val delayMs = retryDelaysMs[backoffAttempt]
                        backoffAttempt += 1
                        val nextAt = clock() + delayMs
                        _state.value = _state.value.copy(
                            snapshot = latestSnap,
                            decision = latestDecision ?: decision,
                            engineState = EngineState.Backoff(
                                target = decision.target,
                                attempt = backoffAttempt,
                                nextRetryAtMs = nextAt,
                                lastError = err,
                            ),
                        )
                        backoffJob = scope.launch {
                            delay(delayMs)
                            onBackoffExpired()
                        }
                    } else {
                        _state.value = _state.value.copy(
                            snapshot = latestSnap,
                            decision = latestDecision ?: decision,
                            engineState = EngineState.Error(decision.target, err),
                        )
                        notifyToSend = NotificationEvent(
                            level = NotifyLevel.ERROR,
                            title = "NetPilot 切换失败",
                            body = "${formatTargetAction(decision.target)} 失败（已重试 ${retryDelaysMs.size} 次）：$err",
                        )
                    }
                }
            }
        }

        logEntry?.let(onLog)
        notifyToSend?.let(onNotify)
    }

    private suspend fun updateApplyStep(target: VpnTarget, step: String) {
        stateLock.withLock {
            _state.value = _state.value.copy(
                engineState = EngineState.Applying(target, step),
            )
        }
    }

    private suspend fun awaitCondition(predicate: (EnvSnapshot) -> Boolean): EnvSnapshot? {
        return withTimeoutOrNull(convergenceTimeoutMs) {
            val pollJob = if (convergencePollIntervalMs > 0L) {
                launch {
                    while (true) {
                        delay(convergencePollIntervalMs)
                        onRequestRefresh()
                    }
                }
            } else {
                null
            }
            try {
                snapshotsFlow
                    .filterNotNull()
                    .first { predicate(it) }
            } finally {
                pollJob?.cancel()
            }
        }
    }

    private fun cancelDebounceLocked() {
        debounceJob?.cancel()
        debounceJob = null
        debouncingRuleId = null
        debouncingTarget = null
        debouncingDurationMs = -1L
        debouncingStartedAtMs = 0L
    }

    private fun cancelBackoffLocked() {
        backoffJob?.cancel()
        backoffJob = null
    }

    private fun wifiChanged(a: EnvSnapshot, b: EnvSnapshot): Boolean =
        a.wifiEnabled != b.wifiEnabled ||
            a.wifiConnected != b.wifiConnected ||
            a.ssid != b.ssid

    private fun matchesTarget(active: ActiveVpn, target: VpnTarget): Boolean = when (target) {
        VpnTarget.None -> active is ActiveVpn.None
        is VpnTarget.Vpn -> active is ActiveVpn.Known && active.adapterId == target.adapterId
        VpnTarget.Keep -> true
    }

    private fun formatWifi(snapshot: EnvSnapshot): String = when {
        !snapshot.wifiEnabled -> "Wi-Fi 已关闭"
        snapshot.wifiConnected && !snapshot.ssid.isNullOrBlank() -> "Wi-Fi: ${snapshot.ssid}"
        else -> "Wi-Fi 未连接"
    }

    private fun formatVpn(active: ActiveVpn): String = when (active) {
        ActiveVpn.None -> "无 VPN"
        is ActiveVpn.Known -> "${active.adapterId} (${active.interfaceName ?: active.packageName})"
        is ActiveVpn.Unknown -> "未知 VPN: ${active.packageName}"
    }

    private fun formatTargetAction(target: VpnTarget): String = when (target) {
        VpnTarget.None -> "关闭 VPN"
        is VpnTarget.Vpn -> "开启 ${target.adapterId}"
        VpnTarget.Keep -> "保持现状"
    }
}
