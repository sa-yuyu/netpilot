package io.github.netpilot.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.netpilot.AutoVpnApp
import io.github.netpilot.engine.EngineState
import io.github.netpilot.root.RootAvailability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AutoVpnTileService : TileService() {
    @Volatile
    private var listening = false

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        updateTile()

        val app = application as? AutoVpnApp ?: return
        if (app.configRepository.config.value.automationEnabled &&
            app.rootBridge.availability.value != RootAvailability.Connected
        ) {
            app.appScope.launch {
                app.rootBridge.refreshStatusOnce()
                if (listening) {
                    withContext(Dispatchers.Main.immediate) {
                        if (listening) updateTile()
                    }
                }
            }
        }
    }

    override fun onStopListening() {
        listening = false
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val app = application as AutoVpnApp
        val turningOn = !app.configRepository.config.value.automationEnabled
        app.appScope.launch {
            if (turningOn) {
                app.startAutomationAndWait()
            } else {
                app.stopAutomationAndWait(fromExternal = true)
            }
            withContext(Dispatchers.Main.immediate) {
                updateTile()
            }
        }
        updateTile()
    }

    private fun updateTile() {
        val app = application as? AutoVpnApp ?: return
        val enabled = app.configRepository.config.value.automationEnabled
        val engineState = app.rootBridge.reconcilerState.value.engineState
        qsTile?.apply {
            state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "NetPilot"
            subtitle = when {
                !enabled -> "已关闭"
                engineState is EngineState.Overridden -> "手动接管"
                engineState is EngineState.Error -> "切换失败"
                else -> "运行中"
            }
            updateTile()
        }
    }
}
