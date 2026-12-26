package dev.watchcontact.watch.service

import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.watchcontact.watch.R

/**
 * 三星手表下拉控制中心（Quick Panel）Clash 快捷开关磁贴：
 * 点一下直接唤起 / 切换手表上的 Clash Meta（com.github.metacubex.clash.meta）。
 */
class ClashTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = "Clash"
            subtitle = "代理开关"
            state = Tile.STATE_INACTIVE
            try { icon = Icon.createWithResource(this@ClashTileService, R.drawable.ic_notif_bell) } catch (_: Throwable) {}
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val pkgs = listOf("com.github.metacubex.clash.meta", "com.github.metacubex.clash.alpha", "com.github.kr328.clash")
        for (pkg in pkgs) {
            val intent = packageManager.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (intent != null) {
                try {
                    startActivityAndCollapse(intent)
                    return
                } catch (_: Throwable) {}
            }
        }
    }
}
