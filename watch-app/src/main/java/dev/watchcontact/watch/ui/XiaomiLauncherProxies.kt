package dev.watchcontact.watch.ui

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle

/**
 * 透明桌面代理入口：直接拉起小米手表原厂「融合控制中心」（MiWearFusionCenter）页面。
 * 若目标 Activity 未声明 exported=true，自动走 root am start 拉起并立即退出自身。
 */
class XiaomiFusionLauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchXiaomiComponent(
            this,
            "com.xiaomi.miwear.fusion.center",
            "com.xiaomi.miwear.fusion.center.ui.FusionCenterDeviceListActivity"
        )
        finish()
    }
}

/**
 * 透明桌面代理入口：直接拉起小米手表原厂「设备联动」（DeviceLinkageActivity）页面。
 * 通过已导出的 FusionCenterDeviceListActivity 携带 open_linkage=true 同进程转发，免 Root 稳定直达。
 */
class XiaomiLinkageLauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val intent = Intent().apply {
                component = ComponentName(
                    "com.xiaomi.miwear.fusion.center",
                    "com.xiaomi.miwear.fusion.center.ui.FusionCenterDeviceListActivity"
                )
                putExtra("open_linkage", true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            launchXiaomiComponent(
                this,
                "com.xiaomi.miwear.fusion.center",
                "com.xiaomi.miwear.fusion.center.ui.car.DeviceLinkageActivity"
            )
        }
        finish()
    }
}

private fun launchXiaomiComponent(activity: Activity, pkg: String, cls: String) {
    try {
        val intent = Intent().apply {
            component = ComponentName(pkg, cls)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        activity.startActivity(intent)
        return
    } catch (_: Throwable) {}

    // 兜底：若目标原厂 Activity 为 exported=false，通过 root am start 直达
    Thread {
        try {
            Runtime.getRuntime().exec(arrayOf("su", "-c", "am start -n $pkg/$cls")).waitFor()
        } catch (_: Throwable) {}
    }.start()
}
