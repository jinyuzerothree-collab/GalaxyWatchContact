package dev.watchcontact.watch.hook

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 手表原版 Google 短信（com.google.android.apps.messaging）桥接 Hook：
 *
 * 解决“手表用谷歌短信必须先在小米手机上装谷歌短信并设默认”的痛点，实现手表原版谷歌短信直连小米手机小米短信：
 * 1. 虚拟 Standalone 就绪 SIM（100% 走公开未混淆 Android 框架 API，跨版本不失效）：
 *    仅在 com.google.android.apps.messaging 进程内伪装蜂窝短信特性、就绪 SIM 与激活 SubscriptionInfo，
 *    并保证默认短信角色/包名校验通过，让手表原版 Google 短信直接进入本地完整收发界面，不再提示去手机装 Google 短信；
 * 2. 拦截出站发信：
 *    Hook SmsManager.sendTextMessage / sendMultipartTextMessage / sendTextMessageWithoutPersisting，
 *    将收件人与短信正文通过 ACTION_WATCH_SMS_SEND -> ContactLinkService -> RFCOMM 发往小米手机，
 *    由小米手机真实 SIM 卡发出并写入小米短信会话，收到手机回执后回调原 sentIntent 标记已发送。
 */
object GoogleMessagesHook {

    const val TARGET_PACKAGE = HookContracts.GOOGLE_MESSAGES_PKG
    private const val TAG = "GWContact/GoogleMsg"
    private const val VIRTUAL_SUB_ID = 1

    private val TELEPHONY_FEATURES = setOf(
        "android.hardware.telephony",
        "android.hardware.telephony.subscription",
        "android.hardware.telephony.gsm",
        "android.hardware.telephony.messaging"
    )

    @Volatile private var appCtxRef: WeakReference<Context>? = null
    @Volatile private var cachedSubInfo: SubscriptionInfo? = null
    private val pendingSentIntents = ConcurrentHashMap<String, List<PendingIntent>>()

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        registerResultReceiver(lpparam)
        hookPackageManagerFeatures(lpparam)
        hookTelephonyManager(lpparam)
        hookSubscriptionManager(lpparam)
        hookDefaultSmsChecks(lpparam)
        hookCompanionDefaultSmsDataMap(lpparam)
        hookSmsManagerOutbound(lpparam)
        XposedBridge.log("$TAG all standalone & SmsManager hooks armed")
    }

    /**
     * 拦截 Wear OS Google 短信向配对手机查询「手机端是否已设为默认短信」的 GMS Wearable DataMap
     * （/bugle/phone_config/ -> is_default_sms_app）及本地 SharedPreferences 缓存，
     * 彻底消除“必须在手机上也将 Google 信息设为默认短信应用”拦截弹窗。
     */
    private fun hookCompanionDefaultSmsDataMap(lpparam: LoadPackageParam) {
        try {
            val dmCls = XposedHelpers.findClassIfExists(
                "com.google.android.gms.wearable.DataMap",
                lpparam.classLoader
            )
            if (dmCls != null) {
                XposedBridge.hookAllMethods(dmCls, "getBoolean", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val key = param.args.firstOrNull() as? String ?: return
                        if (key.contains("default_sms", true)) {
                            param.result = true
                        }
                    }
                })
                XposedBridge.log("$TAG DataMap.getBoolean(is_default_sms_app) hooked")
            }
        } catch (_: Throwable) {}

        try {
            val spCls = XposedHelpers.findClassIfExists("android.app.SharedPreferencesImpl", lpparam.classLoader)
            if (spCls != null) {
                XposedBridge.hookAllMethods(spCls, "getBoolean", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val key = param.args.firstOrNull() as? String ?: return
                        if (key.contains("is_default_sms", true) || key.contains("bugle_default_sms", true)) {
                            param.result = true
                        }
                    }
                })
            }
        } catch (_: Throwable) {}

        // 关键修复：当小米手机未安装 Google 短信时，/bugle/phone_config/ 数据项为空，
        // 若 Wearable NodeClient / CapabilityClient 返回了配对手机节点，Google 短信会在进入首页 1 秒后切回 Companion 模式并弹出“请在手机上设为默认短信”。
        // 仅在 com.google.android.apps.messaging 进程内将全部 4 个节点/能力响应置空，彻底锁死 100% Standalone 独立模式。
        val emptyListResponses = listOf(
            "com.google.android.gms.wearable.internal.GetConnectedNodesResponse",
            "com.google.android.gms.wearable.internal.GetAllCapabilitiesResponse",
            "com.google.android.gms.wearable.internal.CapabilityInfoParcelable"
        )
        for (clsName in emptyListResponses) {
            try {
                val respCls = XposedHelpers.findClassIfExists(clsName, lpparam.classLoader) ?: continue
                XposedBridge.hookAllConstructors(respCls, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        for (i in args.indices) {
                            if (args[i] is List<*>) {
                                args[i] = emptyList<Any>()
                            }
                        }
                    }
                })
                XposedBridge.log("$TAG $clsName forced empty (Standalone mode)")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG $clsName hook failed: $t")
            }
        }
        try {
            val compCls = XposedHelpers.findClassIfExists(
                "com.google.android.gms.wearable.internal.GetCompanionPackageForNodeResponse",
                lpparam.classLoader
            )
            if (compCls != null) {
                XposedBridge.hookAllConstructors(compCls, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        for (i in args.indices) {
                            if (args[i] is String) args[i] = ""
                        }
                    }
                })
            }
        } catch (_: Throwable) {}
    }

    // ---------- 1. 捕获 Application Context 与接收手机发信回执 ----------

    private fun registerResultReceiver(lpparam: LoadPackageParam) {
        try {
            val appCls = XposedHelpers.findClass("android.app.Application", lpparam.classLoader)
            XposedBridge.hookAllMethods(appCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    appCtxRef = WeakReference(app)
                    val filter = IntentFilter(HookContracts.ACTION_WATCH_SMS_RESULT)
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            val reqId = intent.getStringExtra(HookContracts.EXTRA_SMS_REQ_ID) ?: return
                            val ok = intent.getBooleanExtra(HookContracts.EXTRA_SMS_OK, false)
                            val intents = pendingSentIntents.remove(reqId) ?: return
                            val code = if (ok) Activity.RESULT_OK else SmsManager.RESULT_ERROR_GENERIC_FAILURE
                            intents.forEach { pi ->
                                try { pi.send(code) } catch (_: Throwable) {}
                            }
                            XposedBridge.log("$TAG delivered SMS result req=$reqId ok=$ok")
                        }
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= 33) {
                            app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                        } else {
                            @Suppress("DEPRECATION")
                            app.registerReceiver(receiver, filter)
                        }
                    } catch (t: Throwable) {
                        XposedBridge.log("$TAG registerResultReceiver failed: $t")
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook Application.onCreate failed: $t")
        }
    }

    // ---------- 2. 虚拟 Standalone 蜂窝特性、SIM 与 SubscriptionInfo ----------

    private fun hookPackageManagerFeatures(lpparam: LoadPackageParam) {
        try {
            val pmCls = XposedHelpers.findClass("android.app.ApplicationPackageManager", lpparam.classLoader)
            XposedBridge.hookAllMethods(pmCls, "hasSystemFeature", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val name = param.args.firstOrNull() as? String ?: return
                    if (name in TELEPHONY_FEATURES && param.result == false) {
                        param.result = true
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookPackageManagerFeatures failed: $t")
        }
    }

    private fun hookTelephonyManager(lpparam: LoadPackageParam) {
        val tmCls = XposedHelpers.findClassIfExists("android.telephony.TelephonyManager", lpparam.classLoader) ?: return
        hookReturnIfAbsent(tmCls, "getSimState") { cur ->
            if ((cur as? Int) != TelephonyManager.SIM_STATE_READY) TelephonyManager.SIM_STATE_READY else cur
        }
        hookReturnIfAbsent(tmCls, "hasIccCard") { cur ->
            if (cur == false) true else cur
        }
        hookReturnIfAbsent(tmCls, "isSmsCapable") { cur ->
            if (cur == false) true else cur
        }
        hookReturnIfAbsent(tmCls, "isVoiceCapable") { cur ->
            if (cur == false) true else cur
        }
        hookReturnIfAbsent(tmCls, "getPhoneType") { cur ->
            if ((cur as? Int) == TelephonyManager.PHONE_TYPE_NONE) TelephonyManager.PHONE_TYPE_GSM else cur
        }
        hookReturnIfAbsent(tmCls, "getCurrentPhoneType") { cur ->
            if ((cur as? Int) == TelephonyManager.PHONE_TYPE_NONE) TelephonyManager.PHONE_TYPE_GSM else cur
        }
        hookReturnIfAbsent(tmCls, "getPhoneCount") { cur ->
            if ((cur as? Int ?: 0) <= 0) 1 else cur
        }
        hookReturnIfAbsent(tmCls, "getActiveModemCount") { cur ->
            if ((cur as? Int ?: 0) <= 0) 1 else cur
        }
        hookReturnIfAbsent(tmCls, "getSimOperatorName") { cur ->
            if ((cur as? String).isNullOrBlank()) "Xiaomi SMS" else cur
        }
        hookReturnIfAbsent(tmCls, "getNetworkOperatorName") { cur ->
            if ((cur as? String).isNullOrBlank()) "Xiaomi SMS" else cur
        }
        hookReturnIfAbsent(tmCls, "getSimCountryIso") { cur ->
            if ((cur as? String).isNullOrBlank()) "cn" else cur
        }
        hookReturnIfAbsent(tmCls, "getNetworkCountryIso") { cur ->
            if ((cur as? String).isNullOrBlank()) "cn" else cur
        }
        hookReturnIfAbsent(tmCls, "getSimOperator") { cur ->
            if ((cur as? String).isNullOrBlank()) "46000" else cur
        }
        hookReturnIfAbsent(tmCls, "getNetworkOperator") { cur ->
            if ((cur as? String).isNullOrBlank()) "46000" else cur
        }
        hookReturnIfAbsent(tmCls, "getLine1Number") { cur ->
            if ((cur as? String).isNullOrBlank()) "13800138000" else cur
        }
        hookReturnIfAbsent(tmCls, "getDataNetworkType") { cur ->
            if ((cur as? Int ?: 0) == 0) TelephonyManager.NETWORK_TYPE_LTE else cur
        }
    }

    private fun hookSubscriptionManager(lpparam: LoadPackageParam) {
        val smCls = XposedHelpers.findClassIfExists("android.telephony.SubscriptionManager", lpparam.classLoader) ?: return

        hookReturnIfAbsent(smCls, "getDefaultSmsSubscriptionId") { cur ->
            val v = cur as? Int ?: -1
            if (v <= 0) VIRTUAL_SUB_ID else cur
        }
        hookReturnIfAbsent(smCls, "getDefaultSubscriptionId") { cur ->
            val v = cur as? Int ?: -1
            if (v <= 0) VIRTUAL_SUB_ID else cur
        }
        hookReturnIfAbsent(smCls, "getActiveSubscriptionInfoCount") { cur ->
            if ((cur as? Int ?: 0) <= 0) 1 else cur
        }
        hookReturnIfAbsent(smCls, "getActiveSubscriptionInfoCountMax") { cur ->
            if ((cur as? Int ?: 0) <= 0) 1 else cur
        }
        try {
            XposedBridge.hookAllMethods(smCls, "isActiveSubscriptionId", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val id = param.args.firstOrNull() as? Int ?: return
                    if (id == VIRTUAL_SUB_ID && param.result == false) {
                        param.result = true
                    }
                }
            })
        } catch (_: Throwable) {}

        try {
            XposedBridge.hookAllMethods(smCls, "getActiveSubscriptionInfoList", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val list = param.result as? List<*>
                    if (list.isNullOrEmpty()) {
                        buildVirtualSubInfo()?.let { param.result = listOf(it) }
                    }
                }
            })
            XposedBridge.hookAllMethods(smCls, "getActiveSubscriptionInfo", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.result == null) {
                        param.result = buildVirtualSubInfo()
                    }
                }
            })
            XposedBridge.hookAllMethods(smCls, "getActiveSubscriptionInfoForSimSlotIndex", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.result == null) {
                        param.result = buildVirtualSubInfo()
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookSubscriptionManager list failed: $t")
        }
    }

    private fun hookDefaultSmsChecks(lpparam: LoadPackageParam) {
        // 1. 无条件把默认短信包名报告为 Google 短信（手表上 SMS 角色常被三星信息或空占用，
        //    旧版只在为空时替换，导致 Google 短信弹“设为默认短信应用”）
        try {
            XposedBridge.hookAllMethods(Telephony.Sms::class.java, "getDefaultSmsPackage", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.result != TARGET_PACKAGE) param.result = TARGET_PACKAGE
                }
            })
        } catch (_: Throwable) {}

        // 2. Settings.Secure.sms_default_application
        try {
            val secureCls = XposedHelpers.findClass("android.provider.Settings\$Secure", lpparam.classLoader)
            val hook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val key = param.args.getOrNull(1) as? String ?: return
                    if (key == "sms_default_application") param.result = TARGET_PACKAGE
                }
            }
            XposedBridge.hookAllMethods(secureCls, "getString", hook)
            XposedBridge.hookAllMethods(secureCls, "getStringForUser", hook)
        } catch (_: Throwable) {}

        // 3. RoleManager：角色可用 + 已持有 + 持有者列表
        try {
            val rmCls = XposedHelpers.findClassIfExists("android.app.role.RoleManager", lpparam.classLoader)
            if (rmCls != null) {
                val roleTrue = object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val role = param.args.firstOrNull() as? String ?: return
                        if (role == RoleManager.ROLE_SMS) param.result = true
                    }
                }
                XposedBridge.hookAllMethods(rmCls, "isRoleHeld", roleTrue)
                XposedBridge.hookAllMethods(rmCls, "isRoleAvailable", roleTrue)
                XposedBridge.hookAllMethods(rmCls, "getRoleHolders", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val role = param.args.firstOrNull() as? String ?: return
                        if (role == RoleManager.ROLE_SMS) param.result = listOf(TARGET_PACKAGE)
                    }
                })
            }
        } catch (_: Throwable) {}

        // 4. 兜底：吞掉“请求成为默认短信应用”的系统弹窗，并直接回调 RESULT_OK
        try {
            XposedBridge.hookAllMethods(Activity::class.java, "startActivityForResult", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val intent = param.args.firstOrNull() as? Intent ?: return
                    val action = intent.action ?: return
                    val isRoleReq = action == "android.app.role.action.REQUEST_ROLE" &&
                        intent.getStringExtra("android.intent.extra.ROLE_NAME") == RoleManager.ROLE_SMS
                    val isChangeDefault = action == Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT
                    if (!isRoleReq && !isChangeDefault) return
                    val act = param.thisObject as? Activity ?: return
                    val reqCode = param.args.getOrNull(1) as? Int ?: -1
                    param.result = null
                    act.window?.decorView?.post {
                        try {
                            XposedHelpers.callMethod(act, "onActivityResult", reqCode, Activity.RESULT_OK, null)
                        } catch (_: Throwable) {}
                    }
                    XposedBridge.log("$TAG swallowed default-SMS role request ($action)")
                }
            })
        } catch (_: Throwable) {}
    }

    // ---------- 3. 拦截 SmsManager 发信 -> 转发小米手机真发 ----------

    private fun hookSmsManagerOutbound(lpparam: LoadPackageParam) {
        val smsCls = XposedHelpers.findClassIfExists("android.telephony.SmsManager", lpparam.classLoader) ?: return

        val singleMethods = listOf("sendTextMessage", "sendTextMessageWithoutPersisting")
        for (name in singleMethods) {
            try {
                XposedBridge.hookAllMethods(smsCls, name, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        if (args.size < 3) return
                        val dest = args[0] as? String ?: return
                        val text = args[2] as? String ?: return
                        if (dest.isBlank() || text.isBlank()) return
                        val sentPi = args.getOrNull(3) as? PendingIntent
                        if (dispatchSendToPhone(dest, text, listOfNotNull(sentPi))) {
                            param.result = null
                        }
                    }
                })
            } catch (t: Throwable) {
                XposedBridge.log("$TAG hook $name failed: $t")
            }
        }

        try {
            XposedBridge.hookAllMethods(smsCls, "sendMultipartTextMessage", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val args = param.args ?: return
                    if (args.size < 3) return
                    val dest = args[0] as? String ?: return
                    val parts = args[2] as? List<*> ?: return
                    val fullText = parts.filterIsInstance<String>().joinToString("")
                    if (dest.isBlank() || fullText.isBlank()) return
                    val sentList = (args.getOrNull(3) as? List<*>)?.filterIsInstance<PendingIntent>().orEmpty()
                    if (dispatchSendToPhone(dest, fullText, sentList)) {
                        param.result = null
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook sendMultipartTextMessage failed: $t")
        }
    }

    private fun dispatchSendToPhone(address: String, body: String, sentIntents: List<PendingIntent>): Boolean {
        val ctx = appCtxRef?.get() ?: return false
        val reqId = UUID.randomUUID().toString().take(12)
        if (sentIntents.isNotEmpty()) {
            pendingSentIntents[reqId] = sentIntents
        }
        val intent = Intent(HookContracts.ACTION_WATCH_SMS_SEND).apply {
            setPackage(HookContracts.WATCH_APP_PKG)
            putExtra(HookContracts.EXTRA_SMS_REQ_ID, reqId)
            putExtra(HookContracts.EXTRA_SMS_ADDRESS, address)
            putExtra(HookContracts.EXTRA_SMS_BODY, body)
        }
        ctx.sendBroadcast(intent)
        XposedBridge.log("$TAG forwarded watch SMS send -> phone: to=$address len=${body.length} req=$reqId")
        return true
    }

    private fun hookReturnIfAbsent(cls: Class<*>, methodName: String, compute: (Any?) -> Any?) {
        try {
            XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val next = compute(param.result)
                    if (next !== param.result) {
                        param.result = next
                    }
                }
            })
        } catch (_: Throwable) {}
    }

    private fun buildVirtualSubInfo(): SubscriptionInfo? {
        cachedSubInfo?.let { return it }
        // API 34+（含 Android 16 / SM-L300）使用官方 SubscriptionInfo.Builder
        try {
            val builderCls = Class.forName("android.telephony.SubscriptionInfo\$Builder")
            val b = builderCls.getDeclaredConstructor().newInstance()
            XposedHelpers.callMethod(b, "setId", VIRTUAL_SUB_ID)
            XposedHelpers.callMethod(b, "setSimSlotIndex", 0)
            XposedHelpers.callMethod(b, "setDisplayName", "小米手机短信")
            XposedHelpers.callMethod(b, "setCarrierName", "Xiaomi Bridge")
            XposedHelpers.callMethod(b, "setCountryIso", "cn")
            XposedHelpers.callMethod(b, "setIconTint", 0xFF1A73E8.toInt())
            val info = XposedHelpers.callMethod(b, "build") as? SubscriptionInfo
            if (info != null) {
                cachedSubInfo = info
                return info
            }
        } catch (_: Throwable) {}

        // API 30-33 兜底反射构造
        try {
            for (ctor in SubscriptionInfo::class.java.declaredConstructors) {
                val p = ctor.parameterTypes
                if (p.size >= 10 && p[0] == Int::class.javaPrimitiveType && p[1] == String::class.java) {
                    ctor.isAccessible = true
                    val args = arrayOfNulls<Any>(p.size)
                    for (i in p.indices) {
                        args[i] = when (p[i]) {
                            Int::class.javaPrimitiveType -> if (i == 0) VIRTUAL_SUB_ID else 0
                            Boolean::class.javaPrimitiveType -> false
                            String::class.java -> if (i == 1) "89860000000000000001" else "cn"
                            CharSequence::class.java -> "小米手机短信"
                            else -> null
                        }
                    }
                    val info = ctor.newInstance(*args) as? SubscriptionInfo
                    if (info != null) {
                        cachedSubInfo = info
                        return info
                    }
                }
            }
        } catch (_: Throwable) {}
        return null
    }
}
