package dev.watchcontact.watch.service

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.watchcontact.watch.R

/**
 * 三星手表下拉控制中心（Quick Panel）原生“极致省电”快捷开关磁贴。
 * 无需进入 App，在手表下拉控制中心点一下即可进入/退出极致省电模式。
 */
class UltraPowerSaveTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val currentlyActive = PowerSaveController.ultraActive
        val next = !currentlyActive
        PowerSaveController.setUltraPowerSave(applicationContext, next)
        refreshTile(overrideActive = next)
    }

    private fun refreshTile(overrideActive: Boolean? = null) {
        val tile = qsTile ?: return
        val active = overrideActive ?: PowerSaveController.ultraActive
        tile.label = "极致省电"
        tile.subtitle = if (active) "已开启" else "已关闭"
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        try {
            tile.icon = Icon.createWithResource(this, R.drawable.ic_notif_bell)
        } catch (_: Throwable) {}
        tile.updateTile()
    }
}
