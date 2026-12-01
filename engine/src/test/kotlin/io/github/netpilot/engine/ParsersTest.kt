package io.github.netpilot.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParsersTest {
    @Test
    fun `parses real Android 16 cmd wifi status output`() {
        val output = """
            Wifi is enabled
            Wifi scanning is always available
            ==== ClientModeManager instance: ConcreteClientModeManager{id=18894 iface=wlan0 role=ROLE_CLIENT_PRIMARY} ====
            Wifi is connected to "HomeWifi_5G"
            WifiInfo: SSID: "HomeWifi_5G", BSSID: 02:00:00:00:00:01, MAC: 02:00:00:00:00:02, IP: /192.0.2.10, Security type: 4, Supplicant state: COMPLETED
        """.trimIndent()

        val parsed = WifiStatusParser.parse(output)
        assertTrue(parsed.enabled)
        assertTrue(parsed.connected)
        assertEquals("HomeWifi_5G", parsed.ssid)
    }

    @Test
    fun `parses disabled and disconnected wifi status`() {
        val disabled = WifiStatusParser.parse("Wifi is disabled\nWifi scanning is always available")
        assertFalse(disabled.enabled)
        assertFalse(disabled.connected)
        assertNull(disabled.ssid)

        val disconnected = WifiStatusParser.parse(
            """
            Wifi is enabled
            Wifi is not connected
            WifiInfo: SSID: "<unknown ssid>", Supplicant state: DISCONNECTED
            """.trimIndent(),
        )
        assertTrue(disconnected.enabled)
        assertFalse(disconnected.connected)
        assertNull(disconnected.ssid)
    }

    @Test
    fun `parses real Android 16 cmd wifi list-networks output without crashing on special chars`() {
        val output = """
            Network Id      SSID                         Security type
            0            *                                wpa2-psk
            0            *                                wpa3-sae^
            1            Office                           wpa2-psk
            1            Office                           wpa3-sae^
            2            Office-5G                        wpa2-psk
            23           My Home WiFi                     wpa3-sae^
        """.trimIndent()

        val ssids = SavedWifiParser.parse(output)
        assertEquals(listOf("*", "My Home WiFi", "Office", "Office-5G"), ssids)
    }

    @Test
    fun `parses real Android 16 dumpsys connectivity and ignores tunl0`() {
        val dumpsys = """
              NetworkAgentInfo{network{102}  handle{441492361229}  ni{WIFI CONNECTED extra: } lp{{InterfaceName: wlan0 LinkAddresses: []}}}
              NetworkAgentInfo{network{114}  handle{493031968781}  ni{VPN CONNECTED extra: VPN:io.nekohasekai.sfa} created=2026-11-28T05:59:15.234Z lp{{InterfaceName: tun0 LinkAddresses: [ 172.18.0.1/30 ]}}}
        """.trimIndent()

        val vpn = ConnectivityVpnParser.parse(dumpsys, listOf("tun0", "tunl0", "wlan0"))
        assertEquals("io.nekohasekai.sfa", vpn.packageName)
        assertEquals("tun0", vpn.interfaceName)

        val noVpn = ConnectivityVpnParser.parse(
            "NetworkAgentInfo{network{102} ni{WIFI CONNECTED extra: } lp{{InterfaceName: wlan0}}}",
            listOf("tunl0", "wlan0"),
        )
        assertNull(noVpn.packageName)
        assertNull(noVpn.interfaceName)

        val noIfaceInDumpsys = ConnectivityVpnParser.parse(
            "NetworkAgentInfo{network{114} ni{VPN CONNECTED extra: VPN:io.nekohasekai.sfa}}",
            listOf("tunl0", "tun1", "wlan0"),
        )
        assertEquals("io.nekohasekai.sfa", noIfaceInDumpsys.packageName)
        assertEquals("tun1", noIfaceInDumpsys.interfaceName)
    }

    @Test
    fun `parseOrNull distinguishes probe failures from real disconnects`() {
        assertNull(WifiStatusParser.parseOrNull(""))
        assertNull(WifiStatusParser.parseOrNull("timeout after 5000ms: "))
        assertNull(WifiStatusParser.parseOrNull("cmd: Failure calling service wifi: Broken pipe"))
        assertEquals(
            ParsedWifiStatus(enabled = false, connected = false, ssid = null),
            WifiStatusParser.parseOrNull("Wifi is disabled"),
        )

        assertNull(ConnectivityVpnParser.parseOrNull("", emptyList()))
        assertNull(ConnectivityVpnParser.parseOrNull("   \n ", listOf("tun0")))
        assertNull(ConnectivityVpnParser.parseOrNull("Can't find service: connectivity", listOf("tun0")))
        assertNull(ConnectivityVpnParser.parseOrNull("Error dumping service info: (Unknown error -1)", listOf("tun0")))
        assertNull(
            ConnectivityVpnParser.parseOrNull(
                "NetworkAgentInfo{ni{VPN CONNECTED extra: VPN:io.nekohasekai.sfa}}\n*** SERVICE 'connectivity' DUMP TIMEOUT (5000ms) ***",
                listOf("tun0"),
            ),
        )
        assertEquals(
            ParsedVpnState(packageName = null, interfaceName = null),
            ConnectivityVpnParser.parseOrNull("Current Networks:\nNetworkAgentInfo{ni{WIFI CONNECTED}}", listOf("wlan0")),
        )
    }
}
