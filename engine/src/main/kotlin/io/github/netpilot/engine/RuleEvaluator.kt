package io.github.netpilot.engine

/**
 * Pure rule evaluator. Rules are evaluated in list order (first enabled match wins).
 */
object RuleEvaluator {
    private const val DEFAULT_RULE_NAME = "默认规则"
    private const val DEFAULT_DEBOUNCE_MS = 3_000L

    fun evaluate(snapshot: EnvSnapshot, config: AutomationConfig): RuleDecision {
        for (rule in config.rules) {
            if (!rule.enabled) continue
            if (matches(rule.condition, snapshot)) {
                return RuleDecision(
                    matchedRuleId = rule.id,
                    matchedRuleName = rule.name,
                    target = rule.target,
                    debounceMs = rule.debounceSeconds.coerceAtLeast(0) * 1_000L,
                )
            }
        }
        return RuleDecision(
            matchedRuleId = null,
            matchedRuleName = DEFAULT_RULE_NAME,
            target = config.defaultTarget,
            debounceMs = DEFAULT_DEBOUNCE_MS,
        )
    }

    fun matches(condition: WifiCondition, snapshot: EnvSnapshot): Boolean = when (condition) {
        is WifiCondition.SsidIn -> {
            val currentSsid = snapshot.ssid?.trim()
            snapshot.wifiEnabled &&
                snapshot.wifiConnected &&
                !currentSsid.isNullOrEmpty() &&
                condition.ssids.any { it.trim() == currentSsid }
        }

        WifiCondition.AnyWifi -> snapshot.wifiEnabled && snapshot.wifiConnected

        WifiCondition.NoWifi -> !snapshot.wifiEnabled || !snapshot.wifiConnected
    }
}
