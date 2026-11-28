package io.github.netpilot.engine

interface VpnAdapter {
    val id: String
    val displayName: String
    val packageName: String

    suspend fun start(profile: String? = null): Result<Unit>

    suspend fun stop(): Result<Unit>
}

interface UnknownVpnStopper {
    suspend fun stopUnknown(packageName: String): Result<Unit>
}

class VpnAdapterRegistry(adapters: List<VpnAdapter>) {
    private val byIdMap = adapters.associateBy { it.id }
    private val byPackageMap = adapters.associateBy { it.packageName }
    private val orderedAdapters = adapters.toList()

    fun byId(id: String): VpnAdapter? = byIdMap[id]

    fun byPackage(packageName: String): VpnAdapter? = byPackageMap[packageName]

    fun all(): List<VpnAdapter> = orderedAdapters

    fun classify(packageName: String?, interfaceName: String?): ActiveVpn {
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: return ActiveVpn.None
        val adapter = byPackageMap[pkg]
        return if (adapter != null) {
            ActiveVpn.Known(
                adapterId = adapter.id,
                packageName = pkg,
                interfaceName = interfaceName,
            )
        } else {
            ActiveVpn.Unknown(
                packageName = pkg,
                interfaceName = interfaceName,
            )
        }
    }
}
