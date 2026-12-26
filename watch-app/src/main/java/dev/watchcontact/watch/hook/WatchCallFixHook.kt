package dev.watchcontact.watch.hook

import android.app.AndroidAppHelper
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.telecom.Call
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * 手表端原生通话页面 + 原生通话实况窗（Now Bar）联系人名称修复 Hook：
 * 微信语音/视频通话、腾讯会议等通过小米手机蓝牙 HFP 推送至手表时，系统会下发虚拟号码 "10000" / "10000000"
 * （三星拨号盘还可能格式化为 "100-00" / "10 000" 或黄页识别为 "中国电信"）。
 * 本 Hook 从三层同时拦截并替换为手机端同步的真实微信联系人/腾讯会议名：
 * 1. Telecom 数据层（Call.Details.getCallerDisplayName / getContactDisplayName）；
 * 2. 原生通话通知 & 原生通话实况窗层（Notification.Builder + NotificationManager.notify extras/NowBar）；
 * 3. 原生通话界面 & SystemUI 渲染层（TextView.setText）。
 */
object WatchCallFixHook {

    private const val TAG = "GWContact/CallFix"
    private const val VOIP_TTL_MS = 30L * 60_000L // 覆盖最长 30 分钟通话/会议

    val TARGET_PACKAGES = setOf(
        "com.samsung.android.incallui",
        "com.samsung.android.dialer",
        "com.samsung.android.wear.srad",
        "com.android.phone",
        "com.samsung.android.wearable.sysui",
        "com.google.android.apps.wearable.systemui"
    )

    @Volatile private var cachedName: String = ""
    @Volatile private var cachedAt: Long = 0L
    @Volatile private var lastQueryAt: Long = 0L

    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences("dev.watchcontact.watch", "gw_contact_state_cache").apply {
            makeWorldReadable()
        }
    }

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PACKAGES) return
        val isSysUi = lpparam.packageName.contains("sysui") || lpparam.packageName.contains("systemui")

        // 1. 界面渲染层：拦截原生通话页与原生通话实况窗（SystemUI）中的 10000 / 中国电信
        try {
            XposedBridge.hookAllMethods(TextView::class.java, "setText", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val raw = param.args.firstOrNull() as? CharSequence ?: return
                    val s = raw.toString().trim()
                    if (!isDummyCallText(s)) return
                    val tv = param.thisObject as? TextView ?: return
                    val realName = resolveRealVoipCaller(tv.context) ?: return
                    param.args[0] = replaceDummyText(s, realName)
                    XposedBridge.log("$TAG [${lpparam.packageName}] TextView replaced '$s' -> '$realName'")
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG TextView hook failed in ${lpparam.packageName}: $t")
        }

        if (!isSysUi) {
            // 2. Telecom 数据层：直接改写 Call.Details 的联系人显示名，让原生通话页和原生通话实况窗从源头拿到真实微信联系人
            try {
                val detailsHook = object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val details = param.thisObject as? Call.Details ?: return
                        val handleStr = details.handle?.schemeSpecificPart.orEmpty()
                        val current = (param.result as? String).orEmpty().trim()
                        if (!isDummyCallText(handleStr) && !isDummyCallText(current)) return
                        val realName = resolveRealVoipCaller(currentAppContext()) ?: return
                        param.result = realName
                        XposedBridge.log("$TAG [${lpparam.packageName}] Call.Details.${param.method.name} -> '$realName'")
                    }
                }
                XposedBridge.hookAllMethods(Call.Details::class.java, "getCallerDisplayName", detailsHook)
                try {
                    XposedBridge.hookAllMethods(Call.Details::class.java, "getContactDisplayName", detailsHook)
                } catch (_: Throwable) {}
            } catch (t: Throwable) {
                XposedBridge.log("$TAG Call.Details hook failed in ${lpparam.packageName}: $t")
            }

            // 3. 原生通话通知 & 原生通话实况窗（Ongoing call Now Bar）源头层
            try {
                val builderHook = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val raw = param.args.firstOrNull() as? CharSequence ?: return
                        val s = raw.toString().trim()
                        if (!isDummyCallText(s)) return
                        val realName = resolveRealVoipCaller(currentAppContext()) ?: return
                        param.args[0] = replaceDummyText(s, realName)
                        XposedBridge.log("$TAG [${lpparam.packageName}] NotifBuilder.${param.method.name} '$s' -> '$realName'")
                    }
                }
                XposedBridge.hookAllMethods(Notification.Builder::class.java, "setContentTitle", builderHook)
                XposedBridge.hookAllMethods(Notification.Builder::class.java, "setContentText", builderHook)
                XposedBridge.hookAllMethods(Notification.Builder::class.java, "setSubText", builderHook)

                XposedBridge.hookAllMethods(NotificationManager::class.java, "notify", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val notif = param.args.firstOrNull { it is Notification } as? Notification ?: return
                        val extras = notif.extras ?: return
                        val realName = resolveRealVoipCaller(currentAppContext()) ?: return
                        if (patchBundleRecursive(extras, realName, 0)) {
                            XposedBridge.log("$TAG [${lpparam.packageName}] patched Ongoing Call Notification/NowBar -> '$realName'")
                        }
                    }
                })
            } catch (t: Throwable) {
                XposedBridge.log("$TAG Notification hook failed in ${lpparam.packageName}: $t")
            }
        }

        XposedBridge.log("$TAG armed (3-layer) in ${lpparam.packageName}")
    }

    private fun isDummyCallText(raw: String): Boolean {
        val s = raw.trim()
        if (s.isEmpty() || s.length > 48) return false
        val digitsOnly = s.filter { it.isDigit() }
        return digitsOnly == "10000" ||
            digitsOnly == "10000000" ||
            s.contains("10000") ||
            s == "中国电信" ||
            s.startsWith("中国电信 ") ||
            s.contains("中国电信")
    }

    private fun replaceDummyText(s: String, realName: String): String {
        return if (s.contains("\n")) {
            s.replace("10000000", realName)
                .replace("10000", realName)
                .replace("100-00", realName)
                .replace("10 000", realName)
                .replace("中国电信", realName)
        } else {
            realName
        }
    }

    private fun patchBundleRecursive(bundle: Bundle, realName: String, depth: Int): Boolean {
        if (depth > 4) return false
        var changed = false
        val keys = try { bundle.keySet().toList() } catch (_: Throwable) { return false }
        for (k in keys) {
            val v = try { @Suppress("DEPRECATION") bundle.get(k) } catch (_: Throwable) { null } ?: continue
            when (v) {
                is CharSequence -> {
                    val s = v.toString()
                    if (isDummyCallText(s)) {
                        bundle.putCharSequence(k, replaceDummyText(s, realName))
                        changed = true
                    }
                }
                is Bundle -> {
                    if (patchBundleRecursive(v, realName, depth + 1)) changed = true
                }
            }
        }
        return changed
    }

    private fun currentAppContext(): Context? = try {
        AndroidAppHelper.currentApplication()
    } catch (_: Throwable) {
        null
    }

    private fun resolveRealVoipCaller(ctx: Context?): String? {
        val now = System.currentTimeMillis()
        if (cachedName.isNotBlank() && now - cachedAt < VOIP_TTL_MS && now - lastQueryAt < 2_500L) {
            return cachedName
        }
        lastQueryAt = now
        val appCtx = ctx?.applicationContext ?: currentAppContext()
        if (appCtx != null) {
            try {
                val res = appCtx.contentResolver.call(
                    Uri.parse("content://dev.watchcontact.watch.state"),
                    HookContracts.METHOD_GET_SNAPSHOT,
                    null,
                    null
                )
                if (res != null) {
                    val name = res.getString("voip_caller_name", "").orEmpty().trim()
                    val ts = res.getLong("voip_caller_ts", 0L)
                    if (name.isNotBlank() && now - ts < VOIP_TTL_MS) {
                        cachedName = name
                        cachedAt = ts
                        return name
                    }
                }
            } catch (_: Throwable) {}
        }
        try {
            sharedPrefs.reload()
            val name = sharedPrefs.getString("voip_caller_name", "").orEmpty().trim()
            val ts = sharedPrefs.getLong("voip_caller_ts", 0L)
            if (name.isNotBlank() && now - ts < VOIP_TTL_MS) {
                cachedName = name
                cachedAt = ts
                return name
            }
        } catch (_: Throwable) {}
        return cachedName.takeIf { it.isNotBlank() && now - cachedAt < VOIP_TTL_MS }
    }
}
