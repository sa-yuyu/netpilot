package io.github.netpilot.engine

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReconcilerTest {
    private class FakeAdapter(
        override val id: String,
        override val packageName: String,
        override val displayName: String = id,
    ) : VpnAdapter {
        var startCalls = 0
        var stopCalls = 0
        var startResult: Result<Unit> = Result.success(Unit)
        var stopResult: Result<Unit> = Result.success(Unit)
        var onStart: (() -> Unit)? = null
        var onStop: (() -> Unit)? = null

        override suspend fun start(profile: String?): Result<Unit> {
            startCalls++
            onStart?.invoke()
            return startResult
        }

        override suspend fun stop(): Result<Unit> {
            stopCalls++
            onStop?.invoke()
            return stopResult
        }
    }

    private class FakeUnknownStopper : UnknownVpnStopper {
        val stoppedPackages = mutableListOf<String>()
        var result: Result<Unit> = Result.success(Unit)
        var onStop: ((String) -> Unit)? = null

        override suspend fun stopUnknown(packageName: String): Result<Unit> {
            stoppedPackages.add(packageName)
            onStop?.invoke(packageName)
            return result
        }
    }

    private fun snap(
        timeMs: Long,
        wifiEnabled: Boolean = true,
        wifiConnected: Boolean = true,
        ssid: String? = "Home",
        vpn: ActiveVpn = ActiveVpn.None,
    ) = EnvSnapshot(wifiEnabled, wifiConnected, ssid, vpn, timeMs)

    @Test
    fun `default AutomationConfig is stopped and stays Paused until enabled`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
        )

        reconciler.onConfigChanged(AutomationConfig())
        reconciler.onSnapshot(snap(0L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.None))
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(EngineState.Paused, reconciler.state.value.engineState)
        assertEquals(0, sfa.startCalls)
    }

    @Test
    fun `basic start and stop convergence with debounce and logging`() = runTest {
        val logs = mutableListOf<DecisionLogEntry>()
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val stopper = FakeUnknownStopper()
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = stopper,
            clock = { testScheduler.currentTime },
            onLog = { logs.add(it) },
        )

        val config = AutomationConfig(
            rules = listOf(
                Rule("home", "Home", true, WifiCondition.SsidIn(listOf("Home")), VpnTarget.None, debounceSeconds = 3),
                Rule("mobile", "Mobile", true, WifiCondition.NoWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 5),
            ),
            defaultTarget = VpnTarget.Vpn("sfa"),
            automationEnabled = true,
        )
        reconciler.onConfigChanged(config)
        reconciler.onSnapshot(snap(0L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.None))
        runCurrent()

        assertTrue(reconciler.state.value.engineState is EngineState.Debouncing)
        assertEquals(0, sfa.startCalls)

        advanceTimeBy(4_999)
        runCurrent()
        assertEquals(0, sfa.startCalls)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, sfa.startCalls)
        assertTrue(reconciler.state.value.engineState is EngineState.Applying)

        reconciler.onSnapshot(
            snap(
                testScheduler.currentTime,
                wifiEnabled = false,
                wifiConnected = false,
                ssid = null,
                vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0"),
            ),
        )
        runCurrent()

        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
        assertEquals(1, logs.size)
        assertEquals("成功", logs.last().outcome)
    }

    @Test
    fun `debounce cancels when wifi bounces back before timer expires`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(
                    Rule("home", "Home", true, WifiCondition.SsidIn(listOf("Home")), VpnTarget.None, debounceSeconds = 3),
                    Rule("mobile", "Mobile", true, WifiCondition.NoWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 5),
                ),
                automationEnabled = true,
            ),
        )

        reconciler.onSnapshot(snap(0L, ssid = "Home", vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)

        reconciler.onSnapshot(snap(1_000L, wifiEnabled = true, wifiConnected = false, ssid = null, vpn = ActiveVpn.None))
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Debouncing)

        advanceTimeBy(2_000)
        reconciler.onSnapshot(snap(3_000L, ssid = "Home", vpn = ActiveVpn.None))
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(0, sfa.startCalls)
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
    }

    @Test
    fun `manual override detected outside grace window and cleared when matched rule changes`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
            postCommandGraceMs = 1_500L,
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(
                    Rule("home", "Home", true, WifiCondition.SsidIn(listOf("Home")), VpnTarget.None, debounceSeconds = 0),
                    Rule("mobile", "Mobile", true, WifiCondition.NoWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 0),
                ),
                automationEnabled = true,
            ),
        )

        reconciler.onSnapshot(snap(0L, ssid = "Home", vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)

        advanceTimeBy(5_000)
        reconciler.onSnapshot(snap(5_000L, ssid = "Home", vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")))
        runCurrent()

        val stateAfterOverride = reconciler.state.value.engineState
        assertTrue(stateAfterOverride is EngineState.Overridden)
        assertEquals("home", (stateAfterOverride as EngineState.Overridden).overriddenRuleId)
        assertEquals(0, sfa.stopCalls)

        advanceTimeBy(5_000)
        reconciler.onSnapshot(
            snap(10_000L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")),
        )
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
    }

    @Test
    fun `override NOT triggered inside post-command grace window`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
            postCommandGraceMs = 1_500L,
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("home", "Home", true, WifiCondition.SsidIn(listOf("Home")), VpnTarget.None, debounceSeconds = 0)),
                automationEnabled = true,
            ),
        )
        reconciler.onSnapshot(snap(0L, ssid = "Home", vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")))
        runCurrent()
        assertEquals(1, sfa.stopCalls)
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Backoff)

        reconciler.setPaused(true)
        reconciler.setPaused(false)
        runCurrent()
        reconciler.onSnapshot(snap(testScheduler.currentTime, ssid = "Home", vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)

        advanceTimeBy(500)
        reconciler.onSnapshot(snap(testScheduler.currentTime, ssid = "Home", vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")))
        runCurrent()
        assertTrue(reconciler.state.value.engineState !is EngineState.Overridden)
    }

    @Test
    fun `unknown VPN yields when takeover is false and is stopped when takeover is true`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val stopper = FakeUnknownStopper()
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = stopper,
            clock = { testScheduler.currentTime },
        )
        val baseConfig = AutomationConfig(
            rules = listOf(Rule("mobile", "Mobile", true, WifiCondition.NoWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 0)),
            takeoverUnknownVpn = false,
            automationEnabled = true,
        )
        reconciler.onConfigChanged(baseConfig)
        reconciler.onSnapshot(
            snap(0L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.Unknown("com.wireguard.android", "tun0")),
        )
        runCurrent()

        assertEquals("com.wireguard.android", reconciler.state.value.yieldingToUnknownVpn)
        assertEquals(0, stopper.stoppedPackages.size)
        assertEquals(0, sfa.startCalls)

        reconciler.onConfigChanged(baseConfig.copy(takeoverUnknownVpn = true))
        runCurrent()
        assertEquals(listOf("com.wireguard.android"), stopper.stoppedPackages)
        assertNull(reconciler.state.value.yieldingToUnknownVpn)

        reconciler.onSnapshot(snap(testScheduler.currentTime, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(1, sfa.startCalls)

        reconciler.onSnapshot(
            snap(testScheduler.currentTime, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")),
        )
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
    }

    @Test
    fun `failure retries only target VPN with 10s 30s 120s backoff then stops in Error and fires alert`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val other = FakeAdapter("other", "com.other.vpn")
        val notifications = mutableListOf<NotificationEvent>()
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa, other)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
            convergenceTimeoutMs = 1_000L,
            retryDelaysMs = listOf(10_000L, 30_000L, 120_000L),
            onNotify = { notifications.add(it) },
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("mobile", "Mobile", true, WifiCondition.NoWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 0)),
                automationEnabled = true,
            ),
        )
        reconciler.onSnapshot(snap(0L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(1, sfa.startCalls)

        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, (reconciler.state.value.engineState as EngineState.Backoff).attempt)
        assertEquals(0, notifications.size)

        advanceTimeBy(10_000); runCurrent()
        assertEquals(2, sfa.startCalls)

        advanceTimeBy(1_000); runCurrent()
        assertEquals(2, (reconciler.state.value.engineState as EngineState.Backoff).attempt)
        assertEquals(0, notifications.size)

        advanceTimeBy(30_000); runCurrent()
        assertEquals(3, sfa.startCalls)

        advanceTimeBy(1_000); runCurrent()
        assertEquals(3, (reconciler.state.value.engineState as EngineState.Backoff).attempt)
        assertEquals(0, notifications.size)

        advanceTimeBy(120_000); runCurrent()
        assertEquals(4, sfa.startCalls)

        advanceTimeBy(1_000); runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Error)
        assertEquals(1, notifications.size)
        assertEquals(NotifyLevel.ERROR, notifications.single().level)
        assertEquals(0, other.startCalls)

        reconciler.retryNow()
        runCurrent()
        assertEquals(5, sfa.startCalls)
    }

    @Test
    fun `multi-VPN switch stops old adapter, waits for None, then starts new adapter`() = runTest {
        val events = mutableListOf<String>()
        val a = FakeAdapter("a", "pkg.a").apply { onStop = { events.add("stop_a") } }
        val b = FakeAdapter("b", "pkg.b").apply { onStart = { events.add("start_b") } }
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(a, b)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("use_b", "Use B", true, WifiCondition.AnyWifi, VpnTarget.Vpn("b"), debounceSeconds = 0)),
                automationEnabled = true,
            ),
        )
        reconciler.onSnapshot(snap(0L, ssid = "Office", vpn = ActiveVpn.Known("a", "pkg.a", "tun0")))
        runCurrent()

        assertEquals(listOf("stop_a"), events)
        assertEquals(0, b.startCalls)

        reconciler.onSnapshot(snap(100L, ssid = "Office", vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(listOf("stop_a", "start_b"), events)

        reconciler.onSnapshot(snap(200L, ssid = "Office", vpn = ActiveVpn.Known("b", "pkg.b", "tun0")))
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
    }

    @Test
    fun `Keep target and Paused suppress actions cleanly`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("keep", "Keep", true, WifiCondition.AnyWifi, VpnTarget.Keep, debounceSeconds = 0)),
                automationEnabled = true,
            ),
        )
        reconciler.onSnapshot(snap(0L, ssid = "Cafe", vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
        assertEquals(0, sfa.startCalls)

        reconciler.setPaused(true)
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("on", "On", true, WifiCondition.AnyWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 0)),
                automationEnabled = true,
            ),
        )
        runCurrent()
        assertEquals(EngineState.Paused, reconciler.state.value.engineState)
        assertEquals(0, sfa.startCalls)

        reconciler.setPaused(false)
        runCurrent()
        assertEquals(1, sfa.startCalls)
    }

    @Test
    fun `editing debounce mid-countdown shortens remaining time`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("r1", "Any", true, WifiCondition.AnyWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 10)),
                automationEnabled = true,
            ),
        )
        reconciler.onSnapshot(snap(0L, ssid = "Cafe", vpn = ActiveVpn.None))
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Debouncing)

        advanceTimeBy(3_000); runCurrent()
        assertEquals(0, sfa.startCalls)

        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("r1", "Any", true, WifiCondition.AnyWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 5)),
                automationEnabled = true,
            ),
        )
        runCurrent()
        assertEquals(0, sfa.startCalls)

        advanceTimeBy(1_000); runCurrent()
        assertEquals(0, sfa.startCalls)

        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, sfa.startCalls)
    }

    @Test
    fun `editing debounce mid-countdown below elapsed applies immediately`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("r1", "Any", true, WifiCondition.AnyWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 10)),
                automationEnabled = true,
            ),
        )
        reconciler.onSnapshot(snap(0L, ssid = "Cafe", vpn = ActiveVpn.None))
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Debouncing)

        advanceTimeBy(4_000); runCurrent()
        assertEquals(0, sfa.startCalls)

        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("r1", "Any", true, WifiCondition.AnyWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 2)),
                automationEnabled = true,
            ),
        )
        runCurrent()
        assertEquals(1, sfa.startCalls)
    }

    @Test
    fun `emits INFO notification on switch success and strictly once on manual override`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val notifications = mutableListOf<NotificationEvent>()
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
            postCommandGraceMs = 1_000L,
            onNotify = { notifications.add(it) },
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(
                    Rule("home", "Home", true, WifiCondition.SsidIn(listOf("Home")), VpnTarget.None, debounceSeconds = 0),
                ),
                defaultTarget = VpnTarget.Vpn("sfa"),
                defaultDebounceSeconds = 0,
                automationEnabled = true,
            ),
        )

        // 1. Switch success on cellular -> start sfa
        reconciler.onSnapshot(snap(0L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.None))
        runCurrent()
        reconciler.onSnapshot(snap(100L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")))
        runCurrent()
        assertEquals(1, notifications.size)
        assertEquals(NotifyLevel.INFO, notifications[0].level)
        assertEquals("NetPilot 已切换", notifications[0].title)

        // 2. Connect to Home Wi-Fi -> stop sfa succeeds -> second INFO notification
        advanceTimeBy(2_000)
        reconciler.onSnapshot(snap(2_000L, ssid = "Home", vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")))
        runCurrent()
        reconciler.onSnapshot(snap(2_100L, ssid = "Home", vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(2, notifications.size)
        assertEquals(NotifyLevel.INFO, notifications[1].level)
        assertEquals("NetPilot 已切换", notifications[1].title)

        // 3. Outside grace period, user manually enables VPN on Home -> Overridden + 1 INFO notification
        advanceTimeBy(3_000)
        reconciler.onSnapshot(snap(5_000L, ssid = "Home", vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")))
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Overridden)
        assertEquals(3, notifications.size)
        assertEquals(NotifyLevel.INFO, notifications[2].level)
        assertEquals("NetPilot 已暂停自动控制", notifications[2].title)

        // 4. Repeated manual OFF and manual ON while still overridden on same rule -> NO duplicate notification
        advanceTimeBy(2_000)
        reconciler.onSnapshot(snap(7_000L, ssid = "Home", vpn = ActiveVpn.None))
        runCurrent()
        advanceTimeBy(2_000)
        reconciler.onSnapshot(snap(9_000L, ssid = "Home", vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")))
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Overridden)
        assertEquals(3, notifications.size)
    }

    @Test
    fun `awaitCondition polls refresh at configured interval and stops once converged`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val notifications = mutableListOf<NotificationEvent>()
        var refreshRequests = 0
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
            convergenceTimeoutMs = 3_000L,
            convergencePollIntervalMs = 500L,
            onRequestRefresh = { refreshRequests++ },
            onNotify = { notifications.add(it) },
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = emptyList(),
                defaultTarget = VpnTarget.Vpn("sfa"),
                defaultDebounceSeconds = 0,
                automationEnabled = true,
            ),
        )
        reconciler.onSnapshot(snap(0L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(1, sfa.startCalls)
        assertTrue(reconciler.state.value.engineState is EngineState.Applying)
        assertEquals(0, refreshRequests)

        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, refreshRequests)

        advanceTimeBy(500)
        runCurrent()
        assertEquals(2, refreshRequests)

        reconciler.onSnapshot(
            snap(
                testScheduler.currentTime,
                wifiEnabled = false,
                wifiConnected = false,
                ssid = null,
                vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0"),
            ),
        )
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
        assertEquals(1, notifications.size)
        assertEquals("NetPilot 已切换", notifications.single().title)

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, refreshRequests)
    }

    @Test
    fun `changing rule target during Backoff clears Backoff and cancels retry`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
            convergenceTimeoutMs = 1_000L,
            retryDelaysMs = listOf(10_000L),
        )
        val initialRule = Rule("home", "Home", true, WifiCondition.SsidIn(listOf("Home")), VpnTarget.Vpn("sfa"), debounceSeconds = 0)
        reconciler.onConfigChanged(AutomationConfig(rules = listOf(initialRule), automationEnabled = true))
        reconciler.onSnapshot(snap(0L, ssid = "Home", vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(1, sfa.startCalls)

        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Backoff)

        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(initialRule.copy(target = VpnTarget.None)),
                automationEnabled = true,
            ),
        )
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)

        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(1, sfa.startCalls)
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
    }

    @Test
    fun `deleting or editing overridden rule clears Overridden immediately while unrelated edit keeps it`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
            postCommandGraceMs = 1_000L,
        )
        val homeRule = Rule("home", "Home", true, WifiCondition.SsidIn(listOf("Home")), VpnTarget.None, debounceSeconds = 0)
        val workRule = Rule("work", "Work", true, WifiCondition.SsidIn(listOf("Work")), VpnTarget.Vpn("sfa"), debounceSeconds = 0)
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(homeRule),
                defaultTarget = VpnTarget.None,
                defaultDebounceSeconds = 0,
                automationEnabled = true,
            ),
        )
        reconciler.onSnapshot(snap(0L, ssid = "Home", vpn = ActiveVpn.None))
        runCurrent()

        advanceTimeBy(3_000)
        reconciler.onSnapshot(snap(3_000L, ssid = "Home", vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")))
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Overridden)

        // Editing an unrelated rule must preserve Overridden
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(homeRule, workRule),
                defaultTarget = VpnTarget.None,
                defaultDebounceSeconds = 0,
                automationEnabled = true,
            ),
        )
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Overridden)

        // Deleting the overridden rule must clear Overridden without waiting for another network event
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(workRule),
                defaultTarget = VpnTarget.None,
                defaultDebounceSeconds = 0,
                automationEnabled = true,
            ),
        )
        runCurrent()
        assertTrue(reconciler.state.value.engineState !is EngineState.Overridden)
        assertEquals(1, sfa.stopCalls)

        // Re-establish Overridden, then change the overridden rule's target directly
        reconciler.onSnapshot(snap(4_000L, ssid = "Home", vpn = ActiveVpn.None))
        runCurrent()
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(homeRule, workRule),
                defaultTarget = VpnTarget.None,
                defaultDebounceSeconds = 0,
                automationEnabled = true,
            ),
        )
        runCurrent()
        advanceTimeBy(2_000)
        reconciler.onSnapshot(snap(6_000L, ssid = "Home", vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")))
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Overridden)

        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(homeRule.copy(target = VpnTarget.Vpn("sfa")), workRule),
                defaultTarget = VpnTarget.None,
                defaultDebounceSeconds = 0,
                automationEnabled = true,
            ),
        )
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
    }

    @Test
    fun `late VPN convergence matching target clears Backoff and Error without Wi-Fi changes`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
            convergenceTimeoutMs = 1_000L,
            retryDelaysMs = listOf(10_000L),
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("mobile", "Mobile", true, WifiCondition.NoWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 0)),
                automationEnabled = true,
            ),
        )

        // 1. Timeout once -> Backoff, then late VPN connection clears Backoff and cancels retry
        reconciler.onSnapshot(snap(0L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.None))
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(reconciler.state.value.engineState is EngineState.Backoff)

        reconciler.onSnapshot(
            snap(1_500L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")),
        )
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(1, sfa.startCalls)

        // 2. Exhaust retries -> Error, then late VPN connection clears Error
        advanceTimeBy(2_000)
        reconciler.setPaused(true)
        reconciler.onSnapshot(snap(19_000L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.None))
        runCurrent()
        reconciler.setPaused(false)
        runCurrent()
        assertEquals(2, sfa.startCalls)

        advanceTimeBy(1_000); runCurrent() // -> Backoff(attempt=1)
        advanceTimeBy(10_000); runCurrent() // -> retry startCalls=3
        advanceTimeBy(1_000); runCurrent() // -> Error
        assertEquals(3, sfa.startCalls)
        assertTrue(reconciler.state.value.engineState is EngineState.Error)

        reconciler.onSnapshot(
            snap(32_000L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")),
        )
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)
    }

    @Test
    fun `opening unknown VPN on unchanged rule pauses in Overridden even with takeover enabled and resumes when rule changes`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val stopper = FakeUnknownStopper()
        val notifications = mutableListOf<NotificationEvent>()
        val logs = mutableListOf<DecisionLogEntry>()
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = stopper,
            clock = { testScheduler.currentTime },
            postCommandGraceMs = 1_500L,
            onNotify = { notifications.add(it) },
            onLog = { logs.add(it) },
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(
                    Rule("home", "Home", true, WifiCondition.SsidIn(listOf("Home")), VpnTarget.None, debounceSeconds = 0),
                    Rule("mobile", "Mobile", true, WifiCondition.NoWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 0),
                ),
                takeoverUnknownVpn = true,
                automationEnabled = true,
            ),
        )

        reconciler.onSnapshot(snap(0L, ssid = "Home", vpn = ActiveVpn.None))
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)

        // Manually opening another VPN while staying on Home Wi-Fi must pause instead of killing it
        advanceTimeBy(5_000)
        val otherVpn = ActiveVpn.Unknown("com.wireguard.android", "tun0")
        reconciler.onSnapshot(snap(5_000L, ssid = "Home", vpn = otherVpn))
        runCurrent()

        val stateAfterOpen = reconciler.state.value.engineState
        assertTrue(stateAfterOpen is EngineState.Overridden)
        assertEquals("home", (stateAfterOpen as EngineState.Overridden).overriddenRuleId)
        assertEquals(otherVpn, stateAfterOpen.actualVpn)
        assertTrue(stopper.stoppedPackages.isEmpty())
        assertEquals(1, notifications.size)
        assertEquals("NetPilot 已暂停自动控制", notifications.single().title)
        assertEquals("检测到手动操作", logs.single().action)

        // Once Wi-Fi changes and another rule matches, takeoverUnknownVpn = true takes over
        advanceTimeBy(5_000)
        reconciler.onSnapshot(
            snap(10_000L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = otherVpn),
        )
        runCurrent()
        assertEquals(listOf("com.wireguard.android"), stopper.stoppedPackages)
    }

    @Test
    fun `switching directly from known VPN to unknown VPN on unchanged rule pauses in Overridden`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val stopper = FakeUnknownStopper()
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = stopper,
            clock = { testScheduler.currentTime },
            postCommandGraceMs = 1_500L,
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("mobile", "Mobile", true, WifiCondition.NoWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 0)),
                takeoverUnknownVpn = true,
                automationEnabled = true,
            ),
        )

        reconciler.onSnapshot(
            snap(0L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.Known("sfa", "io.nekohasekai.sfa", "tun0")),
        )
        runCurrent()
        assertEquals(EngineState.Idle, reconciler.state.value.engineState)

        advanceTimeBy(5_000)
        reconciler.onSnapshot(
            snap(5_000L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.Unknown("com.wireguard.android", "tun0")),
        )
        runCurrent()

        assertTrue(reconciler.state.value.engineState is EngineState.Overridden)
        assertTrue(stopper.stoppedPackages.isEmpty())
        assertEquals(0, sfa.startCalls)
    }

    @Test
    fun `closing unknown VPN while yielding resumes automation instead of entering Overridden`() = runTest {
        val sfa = FakeAdapter("sfa", "io.nekohasekai.sfa")
        val reconciler = Reconciler(
            scope = backgroundScope,
            registry = VpnAdapterRegistry(listOf(sfa)),
            unknownVpnStopper = FakeUnknownStopper(),
            clock = { testScheduler.currentTime },
            postCommandGraceMs = 1_500L,
        )
        reconciler.onConfigChanged(
            AutomationConfig(
                rules = listOf(Rule("mobile", "Mobile", true, WifiCondition.NoWifi, VpnTarget.Vpn("sfa"), debounceSeconds = 0)),
                takeoverUnknownVpn = false,
                automationEnabled = true,
            ),
        )

        reconciler.onSnapshot(
            snap(0L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.Unknown("com.wireguard.android", "tun0")),
        )
        runCurrent()
        assertEquals("com.wireguard.android", reconciler.state.value.yieldingToUnknownVpn)
        assertEquals(0, sfa.startCalls)

        advanceTimeBy(5_000)
        reconciler.onSnapshot(
            snap(5_000L, wifiEnabled = false, wifiConnected = false, ssid = null, vpn = ActiveVpn.None),
        )
        runCurrent()
        assertTrue(reconciler.state.value.engineState !is EngineState.Overridden)
        assertEquals(1, sfa.startCalls)
    }
}
