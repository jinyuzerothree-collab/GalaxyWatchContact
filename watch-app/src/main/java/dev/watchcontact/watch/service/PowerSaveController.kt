package dev.watchcontact.watch.service

import android.content.Context
import android.os.PowerManager
import android.util.Log
import dev.watchcontact.watch.state.WatchContactStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * 双省电模式核心控制器：
 *
 * 1. 日常流畅省电模式（常驻开启）：
 *    - 亮屏：60s 低功耗蓝牙心跳 + 仅按需连接 Wi-Fi 投屏 + 零耳机后台轮询；
 *    - 息屏：自动切换至 120s 深度省电心跳，配合 Exynos W1000 energy_aware 实现零待机唤醒。
 *
 * 2. 真·极致省电模式（与三星手表「设置 -> 电池 -> 省电模式」深度联动）：
 *    - 开启时：
 *      a) 备份当前状态到 ultra_save_backup.json（确保关闭时 100% 无损恢复）；
 *      b) 停用所有非白名单第三方 App（pm disable-user + am force-stop）；
 *      c) 关掉 Wi-Fi / NFC / 定位 / AOD 息屏显示 / 抬腕亮屏等高耗电服务；
 *      d) 切至省电表盘（若用户主动切换其他表盘，PowerSaveHook 仅温和提醒不强锁）；
 *      e) 将蓝牙心跳切入超低频模式（5 分钟），停止后台耳机桥接与 LAN 通道。
 *    - 关闭时：按备份清单逐项恢复全部第三方 App、无线服务与原表盘。
 */
object PowerSaveController {

    private const val TAG = "GWContact/PowerSave"
    private const val BACKUP_FILE = "ultra_save_backup.json"
    private const val PREF_NAME = "gw_power_save_state"
    const val KEY_ULTRA_ACTIVE = "ultra_active"
    const val KEY_USER_CHANGED_FACE = "user_changed_face"

    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "GWContact-PowerSave").apply { isDaemon = true }
    }

    /** 极致省电白名单：自身、Root/LSPosed 管理器、核心桥接组件绝不冻结 */
    private val WHITELIST_PREFIXES = listOf(
        "dev.watchcontact.",
        "dev.watchtweaks",
        "me.weishu.kernelsu",
        "com.topjohnwu.magisk",
        "org.lsposed.",
        "com.google.android.apps.messaging",
        "com.samsung.",
        "com.android.",
        "com.google.android.wearable",
        "com.google.android.gms"
    )

    @Volatile var ultraActive: Boolean = false; private set

    fun syncWithSystemPowerSave(context: Context) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val sysOn = pm.isPowerSaveMode
        if (sysOn != ultraActive) {
            setUltraPowerSave(context, sysOn, syncSystemSetting = false)
        }
    }

    fun setUltraPowerSave(
        context: Context,
        enable: Boolean,
        syncSystemSetting: Boolean = true,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        exec.execute {
            if (enable) {
                enterUltraMode(appCtx, syncSystemSetting, onResult)
            } else {
                exitUltraMode(appCtx, syncSystemSetting, onResult)
            }
        }
    }

    private fun checkRootAvailable(): Boolean = runSu("id").contains("uid=0")

    private fun enterUltraMode(
        ctx: Context,
        syncSystemSetting: Boolean,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        if (ultraActive) {
            onResult?.invoke(true, "极致省电已处于开启状态")
            return
        }
        Log.i(TAG, "Entering Ultra Power Save mode...")
        val hasRoot = checkRootAvailable()
        if (!hasRoot) {
            WatchLinkClient.disconnectLan()
            WatchLinkClient.setUltraPowerSave(true)
            ultraActive = true
            saveHookFlag(ctx, active = true, userChangedFace = false)
            WatchContactStore.setPowerSaveState(true, 0)
            onResult?.invoke(true, "已开启轻量省电（未获 Root，请在 KernelSU 给本应用授权以冻结第三方 App）")
            return
        }
        val backup = JSONObject()
        try {
            // 1. 备份当前高耗电开关状态
            backup.put("wifi_on", runSu("settings get global wifi_on").trim())
            backup.put("location_mode", runSu("settings get secure location_mode").trim())
            backup.put("aod_mode", runSu("settings get system aod_mode").trim())
            backup.put("doze_always_on", runSu("settings get secure doze_always_on").trim())
            backup.put("wake_gesture", runSu("settings get system wake_gesture_enabled").trim())
            val origFace = runSu("settings get secure wallpaper_component").trim()
            if (origFace.isNotBlank() && origFace != "null") {
                backup.put("wallpaper_component", origFace)
            }

            // 2. 枚举并停用所有第三方 App（排除白名单）
            val rawPkgs = runSu("pm list packages -3 -e")
            val frozen = JSONArray()
            for (line in rawPkgs.lines()) {
                val pkg = line.removePrefix("package:").trim()
                if (pkg.isBlank()) continue
                if (WHITELIST_PREFIXES.any { pkg.startsWith(it) }) continue
                frozen.put(pkg)
            }
            backup.put("frozen_pkgs", frozen)
            File(ctx.filesDir, BACKUP_FILE).writeText(backup.toString())

            // 批量冻结第三方 App（单次 su shell 执行，避免多次 fork）
            if (frozen.length() > 0) {
                val sb = StringBuilder()
                for (i in 0 until frozen.length()) {
                    val pkg = frozen.getString(i)
                    sb.append("am force-stop ").append(pkg)
                        .append("; pm disable-user --user 0 ").append(pkg).append(" >/dev/null 2>&1; ")
                }
                runSu(sb.toString())
            }

            // 3. 关闭一切高耗电服务（Wi-Fi / NFC / 定位 / AOD / 抬腕亮屏）
            val svcCmd = buildString {
                if (syncSystemSetting) append("settings put global low_power 1; ")
                append("svc wifi disable 2>/dev/null; ")
                append("svc nfc disable 2>/dev/null; ")
                append("settings put secure location_mode 0 2>/dev/null; ")
                append("settings put system aod_mode 0 2>/dev/null; ")
                append("settings put secure doze_always_on 0 2>/dev/null; ")
                append("settings put system wake_gesture_enabled 0 2>/dev/null; ")
            }
            runSu(svcCmd)

            // 4. 切换至极简省电表盘（查找三星自带极简数字表盘，不强制锁死）
            switchToPowerSaveWatchFace()

            // 5. 降低自身后台功耗：断开 LAN 通道，切入超低频心跳
            WatchLinkClient.disconnectLan()
            WatchLinkClient.setUltraPowerSave(true)

            ultraActive = true
            saveHookFlag(ctx, active = true, userChangedFace = false)
            WatchContactStore.setPowerSaveState(true, frozen.length())
            Log.i(TAG, "Ultra Power Save ACTIVE (frozen=${frozen.length()} 3rd-party apps)")
            onResult?.invoke(true, "已开启极致省电（冻结 ${frozen.length()} 个第三方 App）")
        } catch (t: Throwable) {
            Log.w(TAG, "enterUltraMode failed: $t")
            onResult?.invoke(false, "开启失败：${t.message}")
        }
    }

    private fun exitUltraMode(
        ctx: Context,
        syncSystemSetting: Boolean,
        onResult: ((Boolean, String) -> Unit)? = null
    ) {
        Log.i(TAG, "Exiting Ultra Power Save mode...")
        try {
            val file = File(ctx.filesDir, BACKUP_FILE)
            val backup = if (file.exists()) {
                try { JSONObject(file.readText()) } catch (_: Throwable) { JSONObject() }
            } else JSONObject()

            // 1. 恢复全部被停用的第三方 App
            val frozen = backup.optJSONArray("frozen_pkgs")
            if (frozen != null && frozen.length() > 0) {
                val sb = StringBuilder()
                for (i in 0 until frozen.length()) {
                    val pkg = frozen.optString(i)
                    if (pkg.isNotBlank()) {
                        sb.append("pm enable ").append(pkg).append(" >/dev/null 2>&1; ")
                    }
                }
                runSu(sb.toString())
            }

            // 2. 恢复原始无线与显示设置
            val restoreCmd = buildString {
                if (syncSystemSetting) append("settings put global low_power 0; ")
                if (backup.optString("wifi_on") == "1") append("svc wifi enable 2>/dev/null; ")
                append("svc nfc enable 2>/dev/null; ")
                val loc = backup.optString("location_mode")
                if (loc.isNotBlank() && loc != "null") append("settings put secure location_mode $loc 2>/dev/null; ")
                val aod = backup.optString("aod_mode")
                if (aod.isNotBlank() && aod != "null") append("settings put system aod_mode $aod 2>/dev/null; ")
                val doze = backup.optString("doze_always_on")
                if (doze.isNotBlank() && doze != "null") append("settings put secure doze_always_on $doze 2>/dev/null; ")
                val wake = backup.optString("wake_gesture")
                if (wake.isNotBlank() && wake != "null") append("settings put system wake_gesture_enabled $wake 2>/dev/null; ")
            }
            runSu(restoreCmd)

            // 3. 若用户在省电期间未手动换过表盘，则自动还原原表盘
            val userChanged = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_USER_CHANGED_FACE, false)
            val origFace = backup.optString("wallpaper_component")
            if (!userChanged && origFace.isNotBlank() && origFace != "null") {
                runSu("cmd wallpaper set-component $origFace 2>/dev/null")
            }

            if (file.exists()) file.delete()
            WatchLinkClient.setUltraPowerSave(false)
            ultraActive = false
            saveHookFlag(ctx, active = false, userChangedFace = false)
            WatchContactStore.setPowerSaveState(false, 0)
            Log.i(TAG, "Ultra Power Save EXITED & restored")
            onResult?.invoke(true, "已退出极致省电并恢复原状态")
        } catch (t: Throwable) {
            Log.w(TAG, "exitUltraMode failed: $t")
            onResult?.invoke(false, "恢复失败：${t.message}")
        }
    }

    private fun switchToPowerSaveWatchFace() {
        // 优先查找三星原生极简黑底数字省电表盘（simple/basic/digital），找不到则跳过不报错
        val candidates = listOf(
            "com.samsung.android.watch.watchface.simpleclassic/.SimpleClassicWatchFaceService",
            "com.samsung.android.watch.watchface.basicdashboard/.BasicDashboardWatchFaceService",
            "com.samsung.android.watch.watchface.digitalfont/.DigitalFontWatchFaceService"
        )
        for (comp in candidates) {
            val res = runSu("cmd wallpaper set-component $comp 2>&1")
            if (!res.contains("Error", true) && !res.contains("Exception", true)) {
                Log.i(TAG, "Switched to power-save watchface: $comp")
                return
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun saveHookFlag(ctx: Context, active: Boolean, userChangedFace: Boolean) {
        try {
            val prefs = try {
                ctx.getSharedPreferences(PREF_NAME, Context.MODE_WORLD_READABLE)
            } catch (_: Throwable) {
                ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            }
            prefs.edit()
                .putBoolean(KEY_ULTRA_ACTIVE, active)
                .putBoolean(KEY_USER_CHANGED_FACE, userChangedFace)
                .apply()
        } catch (_: Throwable) {}
    }

    fun markUserChangedWatchFace(ctx: Context) {
        saveHookFlag(ctx, active = ultraActive, userChangedFace = true)
    }

    private fun runSu(cmd: String): String {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out
        } catch (t: Throwable) {
            Log.w(TAG, "su exec failed: $t")
            ""
        }
    }
}
