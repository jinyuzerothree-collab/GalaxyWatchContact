package dev.watchcontact.phone.hook

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * 手机端 LSPosed 入口（方案 A 零冲突专精版，与官方 WatchSync v0.9.4 互补共存）：
 * - 已将 watch7plugin / 模式与日常程序 / 小米相机 / 天气 / 闹钟 / 笔记交给官方 WatchSync v0.9.4；
 * - 本模块专注：
 *   1. com.xiaomi.bluetooth：HyperOS 4 白名单原生超级岛（连接 & 靠近解锁）；
 *   2. com.milink.service / com.xiaomi.mi_connect_service：小米融合控制中心手表注入；
 *   3. com.mi.health / com.xiaomi.wearable / SystemUI / Settings：桌面电量小组件与蓝牙电量桥；
 *   4. com.android.systemui：三星手表靠近自动解锁小米手机。
 */
class ContactPhoneHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        // watch7plugin / 小米天气 / 小米时钟 / 小米笔记待办 / 相机 / HyperModes / 三星健康增强
        // 全部交由官方原版 WatchSync v0.9.4 (io.github.ericfl1998.watchsync) 原生接管，彻底零双钩冲突！
        if (lpparam.packageName == "com.xiaomi.bluetooth" || lpparam.packageName == "com.milink.service") {
            try {
                MiLinkWatchHook.handle(lpparam)
            } catch (t: Throwable) {
                XposedBridge.log("GWContactPhone/MiLinkWatch failed in ${lpparam.packageName}: $t")
            }
        }
        if (lpparam.packageName in MiBluetoothSettingsHook.TARGET_PACKAGES) {
            try {
                MiBluetoothSettingsHook.handle(lpparam)
            } catch (t: Throwable) {
                XposedBridge.log("GWContactPhone/MiBtSettings failed in ${lpparam.packageName}: $t")
            }
        }
        if (lpparam.packageName in PhoneHookContracts.BATTERY_WIDGET_TARGETS) {
            try {
                MiBatteryWidgetHook.handle(lpparam)
            } catch (t: Throwable) {
                XposedBridge.log("GWContactPhone/BatWidget failed in ${lpparam.packageName}: $t")
            }
        }
        when (lpparam.packageName) {
            PhoneHookContracts.PHONE_APP_PKG -> {
                try {
                    val cls = XposedHelpers.findClass(
                        "dev.watchcontact.phone.hook.PhoneHookSelfStatus",
                        lpparam.classLoader
                    )
                    XposedHelpers.findAndHookMethod(
                        cls,
                        "isModuleActive",
                        XC_MethodReplacement.returnConstant(true)
                    )
                } catch (t: Throwable) {
                    XposedBridge.log("GWContactPhone/SelfStatus failed: $t")
                }
            }
            PhoneHookContracts.MI_CONNECT_PKG -> {
                try {
                    MiConnectFusionHook.handle(lpparam)
                } catch (t: Throwable) {
                    XposedBridge.log("GWContactPhone/MiConnectHook failed: $t")
                }
            }
            PhoneHookContracts.SYSTEMUI_PKG -> {
                try {
                    WatchProximityUnlockHook.handle(lpparam)
                } catch (t: Throwable) {
                    XposedBridge.log("GWContactPhone/ProximityUnlock failed: $t")
                }
                try {
                    DeviceCenterBarHook.handle(lpparam)
                } catch (t: Throwable) {
                    XposedBridge.log("GWContactPhone/DeviceCenterBar failed: $t")
                }
            }
        }
    }
}
