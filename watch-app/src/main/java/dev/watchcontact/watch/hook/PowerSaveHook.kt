package dev.watchcontact.watch.hook

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * 三星手表「设置 -> 省电模式」与表盘切换联动 Hook：
 *
 * 1. 在系统/设置中监听省电模式（low_power）切换，立即广播通知 PowerSaveController 执行
 *    「停用第三方 App + 切省电表盘 + 关高耗电服务」或「退出时无损恢复」；
 * 2. 在 SystemUI / 表盘选择器中监听用户主动切换表盘：
 *    若当前处于极致省电模式，仅弹出温和提示「极致省电中：切换表盘会增加耗电（已允许切换）」，
 *    绝不拦截或强锁，完全尊重用户选择。
 */
object PowerSaveHook {

    private const val TAG = "GWContact/PowerSaveHook"
    const val ACTION_USER_SWITCHED_FACE = "dev.watchcontact.watch.ACTION_USER_SWITCHED_FACE"

    val HANDLED_PACKAGES = setOf(
        "com.samsung.android.wearable.sysui",
        "com.google.android.apps.wearable.systemui",
        "com.android.systemui",
        "com.google.android.apps.wearable.settings",
        "com.android.settings"
    )

    private val prefs: XSharedPreferences by lazy {
        XSharedPreferences(HookContracts.WATCH_APP_PKG, "gw_power_save_state").apply {
            makeWorldReadable()
        }
    }

    @Volatile private var lastToastAt = 0L

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName !in HANDLED_PACKAGES) return
        hookWatchFacePickerReminder(lpparam)
        hookSettingsPowerSaveToggle(lpparam)
    }

    /**
     * Hook 系统设置（Settings）与控制中心（SystemUI）的省电模式开关：
     * 用户在手表「设置 -> 电池 -> 省电模式」或下拉控制中心切换省电模式时，
     * 立即通知 ContactLinkService 联动进入/退出极致省电模式。
     */
    private fun hookSettingsPowerSaveToggle(lpparam: LoadPackageParam) {
        try {
            val pmCls = XposedHelpers.findClassIfExists("android.os.PowerManager", lpparam.classLoader)
            if (pmCls != null) {
                XposedBridge.hookAllMethods(pmCls, "setPowerSaveModeEnabled", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val enabled = param.args.firstOrNull() as? Boolean ?: return
                        val ctx = try {
                            XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
                        } catch (_: Throwable) { null } ?: return
                        notifyPowerSaveToggled(ctx, enabled)
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook PowerManager.setPowerSaveModeEnabled failed: $t")
        }

        try {
            val globalCls = XposedHelpers.findClassIfExists("android.provider.Settings\$Global", lpparam.classLoader)
            if (globalCls != null) {
                XposedBridge.hookAllMethods(globalCls, "putInt", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.args.size < 3) return
                        val name = param.args[1] as? String ?: return
                        if (name != "low_power") return
                        val value = (param.args[2] as? Int) ?: return
                        val cr = param.args[0] ?: return
                        val ctx = try {
                            XposedHelpers.getObjectField(cr, "mContext") as? Context
                        } catch (_: Throwable) { null } ?: return
                        notifyPowerSaveToggled(ctx, value != 0)
                    }
                })
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook Settings.Global.putInt failed: $t")
        }
    }

    private fun notifyPowerSaveToggled(ctx: Context, enabled: Boolean) {
        try {
            ctx.sendBroadcast(
                Intent(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).apply {
                    setPackage(HookContracts.WATCH_APP_PKG)
                    putExtra("ultra_enabled", enabled)
                }
            )
            XposedBridge.log("$TAG synced Settings/QS power save toggle -> enabled=$enabled")
        } catch (_: Throwable) {}
    }

    private fun isUltraSaveActive(): Boolean {
        return try {
            prefs.reload()
            prefs.getBoolean("ultra_active", false)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 监听用户主动打开表盘选择器或切换表盘：
     * 极致省电模式下温和提醒，但直接放行（不拦、不锁）。
     */
    private fun hookWatchFacePickerReminder(lpparam: LoadPackageParam) {
        try {
            XposedBridge.hookAllMethods(Activity::class.java, "startActivity", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intent = param.args.firstOrNull() as? Intent ?: return
                    val act = param.thisObject as? Activity ?: return
                    val action = intent.action.orEmpty()
                    val cmp = intent.component?.flattenToShortString().orEmpty()
                    val isWatchFaceUi = action.contains("WATCH_FACE", true) ||
                        cmp.contains("watchface", true) ||
                        cmp.contains("WatchFacePicker", true) ||
                        cmp.contains("ClockPicker", true)
                    if (!isWatchFaceUi) return
                    if (!isUltraSaveActive()) return

                    val now = System.currentTimeMillis()
                    if (now - lastToastAt > 5_000L) {
                        lastToastAt = now
                        Handler(Looper.getMainLooper()).post {
                            try {
                                Toast.makeText(
                                    act.applicationContext,
                                    "极致省电中：切换非省电表盘会增加耗电（已允许切换）",
                                    Toast.LENGTH_LONG
                                ).show()
                            } catch (_: Throwable) {}
                        }
                        try {
                            act.sendBroadcast(
                                Intent(ACTION_USER_SWITCHED_FACE).setPackage(HookContracts.WATCH_APP_PKG)
                            )
                        } catch (_: Throwable) {}
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookWatchFacePickerReminder failed: $t")
        }

        // 兜底：若系统通过 WallpaperManager.setWallpaperComponent 切换表盘，同样温和提醒并通知不还原原表盘
        try {
            val wmCls = XposedHelpers.findClassIfExists("android.app.WallpaperManager", lpparam.classLoader)
            if (wmCls != null) {
                XposedBridge.hookAllMethods(wmCls, "setWallpaperComponent", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val comp = param.args.firstOrNull() as? ComponentName ?: return
                        if (!isUltraSaveActive()) return
                        val pkg = comp.packageName
                        if (pkg.contains("simpleclassic") || pkg.contains("basicdashboard") || pkg.contains("digitalfont")) {
                            return
                        }
                        val ctx = try {
                            XposedHelpers.getObjectField(param.thisObject, "mContext") as? Context
                        } catch (_: Throwable) { null } ?: return
                        val now = System.currentTimeMillis()
                        if (now - lastToastAt > 5_000L) {
                            lastToastAt = now
                            Handler(Looper.getMainLooper()).post {
                                try {
                                    Toast.makeText(
                                        ctx.applicationContext,
                                        "极致省电中：已切换为自定义表盘，可能增加耗电",
                                        Toast.LENGTH_LONG
                                    ).show()
                                } catch (_: Throwable) {}
                            }
                            try {
                                ctx.sendBroadcast(
                                    Intent(ACTION_USER_SWITCHED_FACE).setPackage(HookContracts.WATCH_APP_PKG)
                                )
                            } catch (_: Throwable) {}
                        }
                    }
                })
            }
        } catch (_: Throwable) {}
    }
}
