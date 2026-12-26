package dev.watchcontact.watch.hook

import android.content.ContentResolver
import android.database.MatrixCursor
import android.net.Uri
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * 三星手表原生「模式与日常程序」（com.samsung.android.app.routines）非三星手机解禁 Hook：
 *
 * 已通过反编译实机 WatchRoutines.apk（1.3.00.32）实锤的门禁：
 * 1. Settings.Global["wear_companion_os_version"] 在小米手机上为 -1，触发 isLessThanOneUi8；
 * 2. WCS 伴侣厂商查询 content://com.samsung.android.wcs.extension.provider.companion/vendor 返回 "xiaomi"；
 * 3. SharedPreferences 中的 One UI 版本 / 三星手机标记校验。
 *
 * 仅在 com.samsung.android.app.routines 进程内放行上述门禁，恢复手表端原生模式与日常程序页面使用。
 */
object WatchRoutinesHook {

    const val TARGET_PACKAGE = "com.samsung.android.app.routines"
    private const val TAG = "GWContact/RoutinesHook"
    private const val WCS_COMPANION_AUTHORITY = "com.samsung.android.wcs.extension.provider.companion"

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        val cl = lpparam.classLoader

        // 1. 放行 WCS 伴侣厂商与 One UI 版本查询
        try {
            XposedBridge.hookAllMethods(ContentResolver::class.java, "query", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val uri = param.args.firstOrNull() as? Uri ?: return
                    if (uri.authority != WCS_COMPANION_AUTHORITY) return
                    val path = uri.path.orEmpty().lowercase()
                    when {
                        path.contains("vendor") -> {
                            val c = MatrixCursor(arrayOf("key", "value"))
                            c.addRow(arrayOf("vendor", "samsung"))
                            param.result = c
                        }
                        path.contains("oneui") || path.contains("one_ui") || path.contains("sep") -> {
                            val c = MatrixCursor(arrayOf("key", "value"))
                            c.addRow(arrayOf("one_ui_version", "80000"))
                            param.result = c
                        }
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG ContentResolver hook failed: $t")
        }

        // 2. 放行 Settings.Global / Secure 中的 wear_companion_os_version（原值 -1 -> 36）与 mode_sync
        try {
            val globalCls = XposedHelpers.findClass("android.provider.Settings\$Global", cl)
            XposedBridge.hookAllMethods(globalCls, "getInt", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val key = param.args.getOrNull(1) as? String ?: return
                    when (key) {
                        "wear_companion_os_version" -> if ((param.result as? Int ?: -1) < 35) param.result = 36
                        "setting_is_mode_sync_enabled" -> param.result = 1
                    }
                }
            })
            XposedBridge.hookAllMethods(globalCls, "getString", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val key = param.args.getOrNull(1) as? String ?: return
                    if (key == "wear_companion_os_version" && (param.result == null || param.result == "-1")) {
                        param.result = "36"
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Settings.Global hook failed: $t")
        }

        // 3. 放行 SharedPreferences 中缓存的 One UI 版本号与三星手机判定
        try {
            val spCls = XposedHelpers.findClassIfExists("android.app.SharedPreferencesImpl", cl)
            if (spCls != null) {
                XposedBridge.hookAllMethods(spCls, "getInt", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val key = param.args.firstOrNull() as? String ?: return
                        if (key.contains("oneui", true) || key.contains("one_ui", true) || key.contains("sep_version", true)) {
                            val v = param.result as? Int ?: 0
                            if (v < 80000) param.result = 80000
                        }
                    }
                })
                XposedBridge.hookAllMethods(spCls, "getBoolean", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val key = param.args.firstOrNull() as? String ?: return
                        if (key.contains("is_samsung", true) || key.contains("mode_sync", true)) {
                            param.result = true
                        }
                    }
                })
            }
        } catch (_: Throwable) {}

        XposedBridge.log("$TAG WatchRoutines non-Samsung & OneUI8 gates armed")
    }
}
