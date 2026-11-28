package io.github.netpilot.data

import android.content.Context
import android.util.Log
import io.github.netpilot.engine.AutomationConfig
import io.github.netpilot.engine.Rule
import io.github.netpilot.engine.VpnTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class ConfigRepository(context: Context) {
    companion object {
        private const val TAG = "ConfigRepository"
        private const val FILE_NAME = "config.json"
    }

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val file = File(context.filesDir, FILE_NAME)
    private val writeLock = Any()

    private val _config = MutableStateFlow(loadInitial())
    val config: StateFlow<AutomationConfig> = _config.asStateFlow()

    private fun loadInitial(): AutomationConfig {
        synchronized(writeLock) {
            if (!file.exists()) {
                val initial = AutomationConfig(
                    rules = emptyList(),
                    defaultTarget = VpnTarget.Vpn("sfa"),
                    takeoverUnknownVpn = false,
                    automationEnabled = false,
                    startOnBoot = false,
                    notificationsEnabled = false,
                )
                writeFileLocked(initial)
                return initial
            }
            return runCatching {
                json.decodeFromString<AutomationConfig>(file.readText())
            }.onFailure {
                Log.e(TAG, "Failed parsing config.json, using defaults", it)
            }.getOrElse {
                AutomationConfig()
            }
        }
    }

    private fun update(transform: (AutomationConfig) -> AutomationConfig) {
        synchronized(writeLock) {
            val next = transform(_config.value)
            _config.value = next
            writeFileLocked(next)
        }
    }

    private fun writeFileLocked(cfg: AutomationConfig) {
        runCatching {
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(cfg))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }.onFailure {
            Log.e(TAG, "Failed saving config.json", it)
        }
    }

    fun upsertRule(rule: Rule) = update { cfg ->
        val idx = cfg.rules.indexOfFirst { it.id == rule.id }
        val nextRules = if (idx >= 0) {
            cfg.rules.toMutableList().apply { set(idx, rule) }
        } else {
            cfg.rules + rule
        }
        cfg.copy(rules = nextRules)
    }

    fun deleteRule(ruleId: String) = update { cfg ->
        cfg.copy(rules = cfg.rules.filterNot { it.id == ruleId })
    }

    fun toggleRuleEnabled(ruleId: String, enabled: Boolean) = update { cfg ->
        cfg.copy(rules = cfg.rules.map { if (it.id == ruleId) it.copy(enabled = enabled) else it })
    }

    fun moveRule(ruleId: String, delta: Int) = update { cfg ->
        val idx = cfg.rules.indexOfFirst { it.id == ruleId }
        val targetIdx = idx + delta
        if (idx < 0 || targetIdx !in cfg.rules.indices) return@update cfg
        val list = cfg.rules.toMutableList()
        val item = list.removeAt(idx)
        list.add(targetIdx, item)
        cfg.copy(rules = list)
    }

    fun setDefaultTarget(target: VpnTarget) = update { it.copy(defaultTarget = target) }

    fun setDefaultDebounceSeconds(seconds: Int) =
        update { it.copy(defaultDebounceSeconds = seconds.coerceAtLeast(0)) }

    fun setTakeoverUnknownVpn(takeover: Boolean) = update { it.copy(takeoverUnknownVpn = takeover) }

    fun setAutomationEnabled(enabled: Boolean) = update { it.copy(automationEnabled = enabled) }

    fun setStartOnBoot(enabled: Boolean) = update { it.copy(startOnBoot = enabled) }

    fun setNotificationsEnabled(enabled: Boolean) = update { it.copy(notificationsEnabled = enabled) }
}
