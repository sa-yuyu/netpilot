package io.github.netpilot.engine

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface VpnTarget {
    @Serializable
    @SerialName("none")
    data object None : VpnTarget

    @Serializable
    @SerialName("vpn")
    data class Vpn(
        val adapterId: String,
        val profile: String? = null,
    ) : VpnTarget

    @Serializable
    @SerialName("keep")
    data object Keep : VpnTarget
}

sealed interface ActiveVpn {
    data object None : ActiveVpn

    data class Known(
        val adapterId: String,
        val packageName: String,
        val interfaceName: String? = null,
    ) : ActiveVpn

    data class Unknown(
        val packageName: String,
        val interfaceName: String? = null,
    ) : ActiveVpn
}

@Serializable
sealed interface WifiCondition {
    @Serializable
    @SerialName("ssid_in")
    data class SsidIn(val ssids: List<String>) : WifiCondition

    @Serializable
    @SerialName("any_wifi")
    data object AnyWifi : WifiCondition

    @Serializable
    @SerialName("no_wifi")
    data object NoWifi : WifiCondition
}

@Serializable
data class Rule(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val condition: WifiCondition,
    val target: VpnTarget,
    val debounceSeconds: Int = 3,
)

@Serializable
data class AutomationConfig(
    val rules: List<Rule> = emptyList(),
    val defaultTarget: VpnTarget = VpnTarget.Vpn("sfa"),
    val defaultDebounceSeconds: Int = 3,
    val takeoverUnknownVpn: Boolean = false,
    val automationEnabled: Boolean = false,
    val startOnBoot: Boolean = false,
    val notificationsEnabled: Boolean = false,
)

data class EnvSnapshot(
    val wifiEnabled: Boolean,
    val wifiConnected: Boolean,
    val ssid: String?,
    val activeVpn: ActiveVpn,
    val timestampMs: Long,
)

data class RuleDecision(
    val matchedRuleId: String?,
    val matchedRuleName: String,
    val target: VpnTarget,
    val debounceMs: Long,
)

sealed interface EngineState {
    data object Idle : EngineState

    data class Debouncing(
        val decision: RuleDecision,
        val executeAtMs: Long,
    ) : EngineState

    data class Applying(
        val target: VpnTarget,
        val step: String,
    ) : EngineState

    data class Overridden(
        val overriddenRuleId: String?,
        val actualVpn: ActiveVpn,
    ) : EngineState

    data object Paused : EngineState

    data class Backoff(
        val target: VpnTarget,
        val attempt: Int,
        val nextRetryAtMs: Long,
        val lastError: String,
    ) : EngineState

    data class Error(
        val target: VpnTarget,
        val message: String,
    ) : EngineState
}

@Serializable
data class DecisionLogEntry(
    val timestampMs: Long,
    val wifiSummary: String,
    val vpnSummary: String,
    val matchedRule: String,
    val action: String,
    val outcome: String,
    val durationMs: Long? = null,
)

enum class NotifyLevel {
    INFO,
    ERROR,
}

data class NotificationEvent(
    val level: NotifyLevel,
    val title: String,
    val body: String,
)

data class ReconcilerState(
    val snapshot: EnvSnapshot? = null,
    val decision: RuleDecision? = null,
    val engineState: EngineState = EngineState.Idle,
    val yieldingToUnknownVpn: String? = null,
)
