package dev.watchcontact.phone.hook

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * 移植自 WatchSync v0.9.4 的 HyperModesHook（作用域：io.github.ericfl1998.hypermodes，即控制中心的「雪糕大王」等 HyperModes 磁贴）：
 * 1. 手机端切模式（ModeControlBridge.activateMode / deactivateMode / ModeStore.save）-> 立刻广播通知 PhoneLinkService -> 实时推送到三星手表；
 * 2. 手表端切模式 -> 接收 PhoneLinkService 发来的 ACTION_APPLY_HYPERMODE -> 在 HyperModes 进程内直接调用 ModeControlBridge.INSTANCE.activateMode / deactivateMode 生效！
 */
object HyperModesBridgeHook {

    private const val TAG = "GWContact/HyperModes"
    const val PKG_HYPERMODES = "io.github.ericfl1998.hypermodes"
    const val ACTION_HYPERMODES_CHANGED = "dev.watchcontact.phone.ACTION_HYPERMODES_CHANGED"
    const val ACTION_APPLY_HYPERMODE = "dev.watchcontact.phone.ACTION_APPLY_HYPERMODE"

    @Volatile private var receiverRegistered = false

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName != PKG_HYPERMODES) return
        val cl = lpparam.classLoader

        try {
            XposedBridge.hookAllMethods(Application::class.java, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    registerApplyReceiver(app, cl)
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Application.onCreate hook err: $t")
        }

        // Hook ModeControlBridge.activateMode / deactivateMode / ModeStore.save / AutomationStore.save
        hookAfterCommit(cl, "com.banana.hypermodes.bridge.ModeControlBridge", "activateMode")
        hookAfterCommit(cl, "com.banana.hypermodes.bridge.ModeControlBridge", "deactivateMode")
        hookAfterCommit(cl, "com.banana.hypermodes.data.ModeStore", "save")
        hookAfterCommit(cl, "com.banana.hypermodes.automation.AutomationStore", "save")
        XposedBridge.log("$TAG HyperModes bidirectional hooks armed")
    }

    private fun hookAfterCommit(cl: ClassLoader, clsName: String, methodName: String) {
        val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return
        try {
            XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val ctx = param.args?.firstOrNull { it is Context } as? Context ?: return
                    try {
                        ctx.sendBroadcast(
                            Intent(ACTION_HYPERMODES_CHANGED).apply {
                                setPackage(PhoneHookContracts.PHONE_APP_PKG)
                            }
                        )
                    } catch (_: Throwable) {}
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook $clsName.$methodName err: $t")
        }
    }

    @Synchronized
    private fun registerApplyReceiver(ctx: Context, cl: ClassLoader) {
        if (receiverRegistered) return
        val filter = IntentFilter(ACTION_APPLY_HYPERMODE)
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val modeId = intent.getStringExtra("mode_id").orEmpty()
                val active = intent.getBooleanExtra("active", false)
                if (modeId.isBlank()) return
                try {
                    val bridgeCls = XposedHelpers.findClass("com.banana.hypermodes.bridge.ModeControlBridge", cl)
                    val inst = XposedHelpers.getStaticObjectField(bridgeCls, "INSTANCE")
                    val methodName = if (active) "activateMode" else "deactivateMode"
                    XposedHelpers.callMethod(inst, methodName, context.applicationContext, modeId)
                    XposedBridge.log("$TAG applied Watch mode via ModeControlBridge.$methodName($modeId)")
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG applyMode($modeId, $active) failed: $t")
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(rx, filter)
            }
            receiverRegistered = true
            XposedBridge.log("$TAG ACTION_APPLY_HYPERMODE receiver registered in HyperModes")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG registerApplyReceiver err: $t")
        }
    }
}
