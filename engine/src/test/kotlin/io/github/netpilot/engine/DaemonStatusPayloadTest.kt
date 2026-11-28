package io.github.netpilot.engine

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonStatusPayloadTest {
    private val json = Json { ignoreUnknownKeys = true }

    private val registry = VpnAdapterRegistry(
        listOf(
            object : VpnAdapter {
                override val id: String = "sfa"
                override val displayName: String = "sing-box"
                override val packageName: String = "io.nekohasekai.sfa"
                override suspend fun start(profile: String?) = Result.success(Unit)
                override suspend fun stop() = Result.success(Unit)
            },
        ),
    )

    @Test
    fun `round trips all engine states and active vpn variants`() {
        val decision = RuleDecision("home", "Home", VpnTarget.None, 3_000L)
        val states = listOf(
            ReconcilerState(
                snapshot = EnvSnapshot(true, true, "HomeWifi_5G", ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0"), 1L),
                decision = decision,
                engineState = EngineState.Idle,
            ),
            ReconcilerState(
                snapshot = EnvSnapshot(true, false, null, ActiveVpn.None, 2L),
                decision = decision,
                engineState = EngineState.Debouncing(decision, 5_000L),
            ),
            ReconcilerState(
                snapshot = EnvSnapshot(false, false, null, ActiveVpn.Unknown("com.wireguard.android", "tun0"), 3L),
                decision = decision,
                engineState = EngineState.Applying(VpnTarget.Vpn("sfa"), "正在启动 sing-box"),
                yieldingToUnknownVpn = "com.wireguard.android",
            ),
            ReconcilerState(
                snapshot = EnvSnapshot(true, true, "HomeWifi_5G", ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0"), 4L),
                decision = decision,
                engineState = EngineState.Overridden("home", ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")),
            ),
            ReconcilerState(
                snapshot = null,
                decision = null,
                engineState = EngineState.Paused,
            ),
            ReconcilerState(
                snapshot = EnvSnapshot(false, false, null, ActiveVpn.None, 5L),
                decision = decision,
                engineState = EngineState.Backoff(VpnTarget.None, 2, 30_000L, "timeout"),
            ),
            ReconcilerState(
                snapshot = EnvSnapshot(false, false, null, ActiveVpn.None, 6L),
                decision = decision,
                engineState = EngineState.Error(VpnTarget.None, "failed 3 times"),
            ),
        )

        for (original in states) {
            val payload = DaemonStatusPayload.from(original, automationEnabled = true, runningSinceMs = 1234L)
            val encoded = json.encodeToString(payload)
            val decoded = json.decodeFromString<DaemonStatusPayload>(encoded)
            val restored = decoded.toReconcilerState(registry)

            assertEquals(original.snapshot?.wifiEnabled, restored.snapshot?.wifiEnabled)
            assertEquals(original.snapshot?.wifiConnected, restored.snapshot?.wifiConnected)
            assertEquals(original.snapshot?.ssid, restored.snapshot?.ssid)
            assertEquals(original.snapshot?.activeVpn, restored.snapshot?.activeVpn)
            assertEquals(original.decision, restored.decision)
            assertEquals(original.yieldingToUnknownVpn, restored.yieldingToUnknownVpn)
            assertTrue(restored.engineState::class == original.engineState::class)
            assertEquals(original.engineState, restored.engineState)
        }
    }
}
