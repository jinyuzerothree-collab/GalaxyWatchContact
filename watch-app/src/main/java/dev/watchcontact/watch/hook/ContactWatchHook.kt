package dev.watchcontact.watch.hook

import android.content.ComponentName
import android.content.pm.PackageManager
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * Galaxy Watch Contact 手表端 LSPosed 入口。
 * - android（system_server）：防止系统/Galaxy Wearable 再次隐藏或禁用三星原生相机控制器；
 * - com.samsung.android.watch.budscontroller / settings / systemui：小米耳机原生进三星耳机控制器与电池小组件；
 * - com.samsung.android.watch.cameracontroller：解禁图标、修黑屏、接管协议与预览流。
 */
class ContactWatchHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        // 按应用分区分流（RegionSplitHook）与省电模式（PowerSaveHook）已按要求剔除并归入 Galaxy Watch Better
        // 独立运行：原生通话页 + 原生通话实况窗（含 SystemUI）10000 联系人替换
        if (lpparam.packageName in WatchCallFixHook.TARGET_PACKAGES) {
            try {
                WatchCallFixHook.handle(lpparam)
            } catch (t: Throwable) {
                XposedBridge.log("GWContact/CallFix failed in ${lpparam.packageName}: $t")
            }
        }
        when (lpparam.packageName) {
            HookContracts.WATCH_APP_PKG -> hookSelfStatus(lpparam)
            "android" -> hookSystemCameraVisibilityGuard(lpparam)
            in BudsControllerHook.HANDLED_PACKAGES -> {
                try {
                    BudsControllerHook.handle(lpparam)
                } catch (t: Throwable) {
                    XposedBridge.log("GWContact/BudsHook failed in ${lpparam.packageName}: $t")
                }
            }
            SamsungCameraHook.TARGET_PACKAGE -> {
                // 已改用 WatchSync v0.82.0 原生手机插件 + 小米相机蓝牙双通道 H.264 协议，不再在手表端注入假帧避免闪退
                XposedBridge.log("GWContact/CamHook native WatchSync BT H.264 path active")
            }
            MiWatchCameraHook.TARGET_PACKAGE -> {
                try {
                    MiWatchCameraHook.handle(lpparam)
                } catch (t: Throwable) {
                    XposedBridge.log("GWContact/MiCamHook failed: $t")
                }
            }
            GoogleMessagesHook.TARGET_PACKAGE -> {
                // 已切换回三星原厂短信 + WatchSync 手机插件原生同步方案，不再劫持 Google 短信
            }
            WatchRoutinesHook.TARGET_PACKAGE -> {
                try {
                    WatchRoutinesHook.handle(lpparam)
                } catch (t: Throwable) {
                    XposedBridge.log("GWContact/RoutinesHook failed: $t")
                }
            }
            SamsungAssistantNowBarHook.TARGET_PACKAGE -> {
                try {
                    SamsungAssistantNowBarHook.handle(lpparam)
                } catch (t: Throwable) {
                    XposedBridge.log("GWContact/SReminderNowBar failed: $t")
                }
            }
            in XiaomiWatchAppsShimHook.TARGET_PACKAGES -> {
                XiaomiWatchAppsShimHook.handle(lpparam)
            }
        }
    }

    private fun hookSelfStatus(lpparam: LoadPackageParam) {
        try {
            val cls = XposedHelpers.findClass(
                "dev.watchcontact.watch.hook.HookSelfStatus",
                lpparam.classLoader
            )
            XposedHelpers.findAndHookMethod(
                cls,
                "isModuleActive",
                XC_MethodReplacement.returnConstant(true)
            )
        } catch (t: Throwable) {
            XposedBridge.log("GWContact/SelfStatus hook failed: $t")
        }
    }

    /**
     * 系统框架防隐藏守卫：拦截任何试图在 PMS 中把三星原生相机控制器设为 DISABLED 的调用，
     * 防止连小米手机时手表图标再次消失。
     */
    private fun hookSystemCameraVisibilityGuard(lpparam: LoadPackageParam) {
        val candidates = listOf(
            "com.android.server.pm.PackageManagerService\$IPackageManagerImpl",
            "com.android.server.pm.PackageManagerService"
        )
        for (clsName in candidates) {
            val cls = XposedHelpers.findClassIfExists(clsName, lpparam.classLoader) ?: continue
            try {
                XposedBridge.hookAllMethods(cls, "setComponentEnabledSetting", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val comp = param.args.firstOrNull() as? ComponentName ?: return
                        if (comp.packageName != SamsungCameraHook.TARGET_PACKAGE &&
                            comp.packageName != "com.samsung.android.messaging"
                        ) return
                        val newState = param.args.getOrNull(1) as? Int ?: return
                        if (isDisableState(newState)) {
                            XposedBridge.log("GWContact/SysGuard blocked disable component: ${comp.flattenToShortString()}")
                            param.result = null
                        }
                    }
                })
                XposedBridge.hookAllMethods(cls, "setApplicationEnabledSetting", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val pkg = param.args.firstOrNull() as? String ?: return
                        if (pkg != SamsungCameraHook.TARGET_PACKAGE &&
                            pkg != "com.samsung.android.messaging"
                        ) return
                        val newState = param.args.getOrNull(1) as? Int ?: return
                        if (isDisableState(newState)) {
                            XposedBridge.log("GWContact/SysGuard blocked disable app: $pkg")
                            param.result = null
                        }
                    }
                })
                XposedBridge.log("GWContact/SysGuard hooked $clsName")
            } catch (t: Throwable) {
                XposedBridge.log("GWContact/SysGuard hook $clsName failed: $t")
            }
        }
    }

    private fun isDisableState(state: Int): Boolean =
        state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
}
