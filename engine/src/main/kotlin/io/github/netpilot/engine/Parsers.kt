package io.github.netpilot.engine

data class ParsedWifiStatus(
    val enabled: Boolean,
    val connected: Boolean,
    val ssid: String?,
)

object WifiStatusParser {
    private val CONNECTED_TO_REGEX = Regex("""Wifi is connected to "(.+)"""")
    private val WIFI_INFO_SSID_REGEX = Regex("""WifiInfo:\s*SSID:\s*"([^"]+)"""")

    fun parse(output: String): ParsedWifiStatus =
        parseOrNull(output) ?: ParsedWifiStatus(enabled = false, connected = false, ssid = null)

    fun parseOrNull(output: String): ParsedWifiStatus? {
        val enabled = when {
            output.contains("Wifi is disabled") -> false
            output.contains("Wifi is enabled") -> true
            else -> return null
        }
        if (!enabled) {
            return ParsedWifiStatus(enabled = false, connected = false, ssid = null)
        }

        val primarySection = extractPrimarySection(output)
        val connectedSsid = CONNECTED_TO_REGEX.find(primarySection)?.groupValues?.get(1)
            ?: CONNECTED_TO_REGEX.find(output)?.groupValues?.get(1)
            ?: extractCompletedWifiInfoSsid(primarySection)
            ?: extractCompletedWifiInfoSsid(output)

        val cleanSsid = connectedSsid
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }

        return if (cleanSsid != null) {
            ParsedWifiStatus(enabled = true, connected = true, ssid = cleanSsid)
        } else {
            ParsedWifiStatus(enabled = true, connected = false, ssid = null)
        }
    }

    private fun extractPrimarySection(output: String): String {
        val idx = output.indexOf("ROLE_CLIENT_PRIMARY")
        if (idx < 0) return output
        val nextHeader = output.indexOf("==== ClientModeManager", startIndex = idx + 1)
        return if (nextHeader > idx) output.substring(idx, nextHeader) else output.substring(idx)
    }

    private fun extractCompletedWifiInfoSsid(text: String): String? {
        if (!text.contains("Supplicant state: COMPLETED")) return null
        return WIFI_INFO_SSID_REGEX.find(text)?.groupValues?.get(1)
    }
}

object SavedWifiParser {
    private val LINE_REGEX = Regex("""^\s*\d+\s+(.+?)\s+\S+\s*$""")

    fun parse(output: String): List<String> {
        val result = linkedSetOf<String>()
        for (rawLine in output.lineSequence()) {
            val line = rawLine.trimEnd()
            if (line.isBlank() || line.startsWith("Network Id")) continue
            val match = LINE_REGEX.matchEntire(line) ?: continue
            val ssid = match.groupValues[1].trim()
            if (ssid.isNotEmpty()) {
                result.add(ssid)
            }
        }
        return result.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }
}

data class ParsedVpnState(
    val packageName: String?,
    val interfaceName: String?,
)

object ConnectivityVpnParser {
    private val VPN_CONNECTED_REGEX = Regex("""ni\{VPN CONNECTED(?:\s+extra:\s*VPN:([^}\s]+))?[^}]*\}""")
    private val IFACE_REGEX = Regex("""InterfaceName:\s*([^\s,}]+)""")
    private val TUN_IFACE_REGEX = Regex("""^tun\d+$""")

    fun parse(dumpsysOutput: String, netInterfaces: List<String>): ParsedVpnState =
        parseOrNull(dumpsysOutput, netInterfaces) ?: ParsedVpnState(packageName = null, interfaceName = null)

    fun parseOrNull(dumpsysOutput: String, netInterfaces: List<String>): ParsedVpnState? {
        if (dumpsysOutput.isBlank()) return null
        val fallbackTun = netInterfaces.firstOrNull { TUN_IFACE_REGEX.matches(it) }
        var detected: ParsedVpnState? = null
        for (rawLine in dumpsysOutput.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("Can't find service:") ||
                trimmed.startsWith("Error dumping service info:") ||
                (trimmed.startsWith("*** SERVICE") && trimmed.contains("DUMP TIMEOUT"))
            ) {
                return null
            }
            if (detected == null) {
                val match = VPN_CONNECTED_REGEX.find(rawLine)
                if (match != null) {
                    val pkg = match.groupValues[1].trim().takeIf { it.isNotEmpty() }
                    val dumpsysIface = IFACE_REGEX.find(rawLine)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
                    detected = ParsedVpnState(
                        packageName = pkg,
                        interfaceName = dumpsysIface ?: fallbackTun,
                    )
                }
            }
        }
        return detected ?: ParsedVpnState(packageName = null, interfaceName = null)
    }
}
