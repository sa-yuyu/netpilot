package io.github.netpilot.engine

import kotlinx.serialization.Serializable

@Serializable
data class DaemonStatusPayload(
    val automationEnabled: Boolean = false,
    val runningSinceMs: Long? = null,
    val hasSnapshot: Boolean = false,
    val wifiEnabled: Boolean = false,
    val wifiConnected: Boolean = false,
    val ssid: String? = null,
    val vpnPackage: String? = null,
    val vpnInterface: String? = null,
    val matchedRuleId: String? = null,
    val matchedRuleName: String? = null,
    val target: VpnTarget? = null,
    val debounceMs: Long = 0L,
    val engineKind: String = KIND_PAUSED,
    val engineDetail: String? = null,
    val engineTarget: VpnTarget? = null,
    val executeAtMs: Long = 0L,
    val backoffAttempt: Int = 0,
    val overriddenRuleId: String? = null,
    val yieldingToUnknownVpn: String? = null,
) {
    fun toReconcilerState(registry: VpnAdapterRegistry): ReconcilerState {
        val activeVpn = registry.classify(vpnPackage, vpnInterface)
        val snapshot = if (hasSnapshot) {
            EnvSnapshot(
                wifiEnabled = wifiEnabled,
                wifiConnected = wifiConnected,
                ssid = ssid,
                activeVpn = activeVpn,
                timestampMs = System.currentTimeMillis(),
            )
        } else {
            null
        }
        val decision = if (matchedRuleName != null && target != null) {
            RuleDecision(
                matchedRuleId = matchedRuleId,
                matchedRuleName = matchedRuleName,
                target = target,
                debounceMs = debounceMs,
            )
        } else {
            null
        }
        val effectiveTarget = engineTarget ?: target ?: VpnTarget.Keep
        val engineState = when (engineKind) {
            KIND_IDLE -> EngineState.Idle
            KIND_DEBOUNCING -> EngineState.Debouncing(
                decision = decision ?: RuleDecision(matchedRuleId, matchedRuleName ?: "默认规则", effectiveTarget, debounceMs),
                executeAtMs = executeAtMs,
            )
            KIND_APPLYING -> EngineState.Applying(
                target = effectiveTarget,
                step = engineDetail ?: "正在切换",
            )
            KIND_OVERRIDDEN -> EngineState.Overridden(
                overriddenRuleId = overriddenRuleId,
                actualVpn = activeVpn,
            )
            KIND_BACKOFF -> EngineState.Backoff(
                target = effectiveTarget,
                attempt = backoffAttempt,
                nextRetryAtMs = executeAtMs,
                lastError = engineDetail ?: "切换失败",
            )
            KIND_ERROR -> EngineState.Error(
                target = effectiveTarget,
                message = engineDetail ?: "切换失败",
            )
            else -> EngineState.Paused
        }
        return ReconcilerState(
            snapshot = snapshot,
            decision = decision,
            engineState = engineState,
            yieldingToUnknownVpn = yieldingToUnknownVpn,
        )
    }

    companion object {
        const val KIND_IDLE = "IDLE"
        const val KIND_DEBOUNCING = "DEBOUNCING"
        const val KIND_APPLYING = "APPLYING"
        const val KIND_OVERRIDDEN = "OVERRIDDEN"
        const val KIND_PAUSED = "PAUSED"
        const val KIND_BACKOFF = "BACKOFF"
        const val KIND_ERROR = "ERROR"

        fun from(
            state: ReconcilerState,
            automationEnabled: Boolean,
            runningSinceMs: Long?,
        ): DaemonStatusPayload {
            val snap = state.snapshot
            val decision = state.decision
            val activeVpn = snap?.activeVpn
            val vpnPkg = when (activeVpn) {
                is ActiveVpn.Known -> activeVpn.packageName
                is ActiveVpn.Unknown -> activeVpn.packageName
                else -> null
            }
            val vpnIface = when (activeVpn) {
                is ActiveVpn.Known -> activeVpn.interfaceName
                is ActiveVpn.Unknown -> activeVpn.interfaceName
                else -> null
            }
            var kind = KIND_PAUSED
            var detail: String? = null
            var engTarget: VpnTarget? = null
            var execAt = 0L
            var attempt = 0
            var overriddenId: String? = null
            when (val eng = state.engineState) {
                EngineState.Idle -> kind = KIND_IDLE
                is EngineState.Debouncing -> {
                    kind = KIND_DEBOUNCING
                    execAt = eng.executeAtMs
                }
                is EngineState.Applying -> {
                    kind = KIND_APPLYING
                    engTarget = eng.target
                    detail = eng.step
                }
                is EngineState.Overridden -> {
                    kind = KIND_OVERRIDDEN
                    overriddenId = eng.overriddenRuleId
                }
                EngineState.Paused -> kind = KIND_PAUSED
                is EngineState.Backoff -> {
                    kind = KIND_BACKOFF
                    engTarget = eng.target
                    attempt = eng.attempt
                    execAt = eng.nextRetryAtMs
                    detail = eng.lastError
                }
                is EngineState.Error -> {
                    kind = KIND_ERROR
                    engTarget = eng.target
                    detail = eng.message
                }
            }
            return DaemonStatusPayload(
                automationEnabled = automationEnabled,
                runningSinceMs = runningSinceMs,
                hasSnapshot = snap != null,
                wifiEnabled = snap?.wifiEnabled ?: false,
                wifiConnected = snap?.wifiConnected ?: false,
                ssid = snap?.ssid,
                vpnPackage = vpnPkg,
                vpnInterface = vpnIface,
                matchedRuleId = decision?.matchedRuleId,
                matchedRuleName = decision?.matchedRuleName,
                target = decision?.target,
                debounceMs = decision?.debounceMs ?: 0L,
                engineKind = kind,
                engineDetail = detail,
                engineTarget = engTarget,
                executeAtMs = execAt,
                backoffAttempt = attempt,
                overriddenRuleId = overriddenId,
                yieldingToUnknownVpn = state.yieldingToUnknownVpn,
            )
        }
    }
}
