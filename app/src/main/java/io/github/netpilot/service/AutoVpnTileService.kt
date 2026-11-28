package io.github.netpilot.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.netpilot.AutoVpnApp
import io.github.netpilot.engine.EngineState
import kotlinx.coroutines.launch

class AutoVpnTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTile()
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
            updateTile()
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
