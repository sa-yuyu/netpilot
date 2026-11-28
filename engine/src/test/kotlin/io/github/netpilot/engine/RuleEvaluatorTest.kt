package io.github.netpilot.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RuleEvaluatorTest {
    private fun snap(
        wifiEnabled: Boolean = true,
        wifiConnected: Boolean = true,
        ssid: String? = "Home",
    ) = EnvSnapshot(
        wifiEnabled = wifiEnabled,
        wifiConnected = wifiConnected,
        ssid = ssid,
        activeVpn = ActiveVpn.None,
        timestampMs = 1_000L,
    )

    @Test
    fun `matches rules in priority order and skips disabled rules`() {
        val config = AutomationConfig(
            rules = listOf(
                Rule(
                    id = "disabled_first",
                    name = "Disabled",
                    enabled = false,
                    condition = WifiCondition.SsidIn(listOf("Home")),
                    target = VpnTarget.Vpn("sfa"),
                    debounceSeconds = 1,
                ),
                Rule(
                    id = "home_off",
                    name = "Home Off",
                    enabled = true,
                    condition = WifiCondition.SsidIn(listOf(" Home ", "Home-5G")),
                    target = VpnTarget.None,
                    debounceSeconds = 2,
                ),
                Rule(
                    id = "any_wifi",
                    name = "Any WiFi Keep",
                    enabled = true,
                    condition = WifiCondition.AnyWifi,
                    target = VpnTarget.Keep,
                    debounceSeconds = 5,
                ),
            ),
            defaultTarget = VpnTarget.Vpn("sfa"),
        )

        val decision = RuleEvaluator.evaluate(snap(ssid = "Home"), config)
        assertEquals("home_off", decision.matchedRuleId)
        assertEquals("Home Off", decision.matchedRuleName)
        assertEquals(VpnTarget.None, decision.target)
        assertEquals(2_000L, decision.debounceMs)
    }

    @Test
    fun `matches AnyWifi when connected to unlisted SSID`() {
        val config = AutomationConfig(
            rules = listOf(
                Rule(
                    id = "home_off",
                    name = "Home",
                    condition = WifiCondition.SsidIn(listOf("Home")),
                    target = VpnTarget.None,
                ),
                Rule(
                    id = "other_wifi",
                    name = "Other WiFi",
                    condition = WifiCondition.AnyWifi,
                    target = VpnTarget.Vpn("sfa"),
                    debounceSeconds = 4,
                ),
            ),
            defaultTarget = VpnTarget.Keep,
        )

        val decision = RuleEvaluator.evaluate(snap(ssid = "Cafe-Guest"), config)
        assertEquals("other_wifi", decision.matchedRuleId)
        assertEquals(VpnTarget.Vpn("sfa"), decision.target)
        assertEquals(4_000L, decision.debounceMs)
    }

    @Test
    fun `matches NoWifi when wifi disabled or disconnected`() {
        val config = AutomationConfig(
            rules = listOf(
                Rule(
                    id = "no_wifi",
                    name = "Cellular",
                    condition = WifiCondition.NoWifi,
                    target = VpnTarget.Vpn("sfa"),
                    debounceSeconds = 5,
                ),
            ),
            defaultTarget = VpnTarget.None,
        )

        val d1 = RuleEvaluator.evaluate(snap(wifiEnabled = false, wifiConnected = false, ssid = null), config)
        assertEquals("no_wifi", d1.matchedRuleId)
        assertEquals(VpnTarget.Vpn("sfa"), d1.target)

        val d2 = RuleEvaluator.evaluate(snap(wifiEnabled = true, wifiConnected = false, ssid = null), config)
        assertEquals("no_wifi", d2.matchedRuleId)
        assertEquals(VpnTarget.Vpn("sfa"), d2.target)
    }

    @Test
    fun `falls back to defaultTarget when no rule matches`() {
        val config = AutomationConfig(
            rules = listOf(
                Rule(
                    id = "home",
                    name = "Home",
                    condition = WifiCondition.SsidIn(listOf("Home")),
                    target = VpnTarget.None,
                ),
            ),
            defaultTarget = VpnTarget.Vpn("sfa"),
        )

        val decision = RuleEvaluator.evaluate(snap(wifiEnabled = false, wifiConnected = false, ssid = null), config)
        assertNull(decision.matchedRuleId)
        assertEquals(VpnTarget.Vpn("sfa"), decision.target)
        assertEquals(3_000L, decision.debounceMs)
    }

    @Test
    fun `respects custom defaultDebounceSeconds including zero and clamps negative`() {
        val zeroConfig = AutomationConfig(
            defaultTarget = VpnTarget.Vpn("sfa"),
            defaultDebounceSeconds = 0,
        )
        assertEquals(0L, RuleEvaluator.evaluate(snap(), zeroConfig).debounceMs)

        val customConfig = AutomationConfig(
            defaultTarget = VpnTarget.Vpn("sfa"),
            defaultDebounceSeconds = 10,
        )
        assertEquals(10_000L, RuleEvaluator.evaluate(snap(), customConfig).debounceMs)

        val negativeConfig = AutomationConfig(
            defaultTarget = VpnTarget.Vpn("sfa"),
            defaultDebounceSeconds = -5,
        )
        assertEquals(0L, RuleEvaluator.evaluate(snap(), negativeConfig).debounceMs)
    }
}
