package io.github.netpilot.adapter

import io.github.netpilot.engine.VpnAdapter

class SfaAdapter : VpnAdapter {
    override val id: String = ID
    override val displayName: String = "sing-box (SFA)"
    override val packageName: String = PACKAGE_NAME

    override suspend fun start(profile: String?): Result<Unit> =
        Result.failure(UnsupportedOperationException("Handled by AutoVpnRootService"))

    override suspend fun stop(): Result<Unit> =
        Result.failure(UnsupportedOperationException("Handled by AutoVpnRootService"))

    companion object {
        const val ID = "sfa"
        const val PACKAGE_NAME = "io.nekohasekai.sfa"
    }
}
