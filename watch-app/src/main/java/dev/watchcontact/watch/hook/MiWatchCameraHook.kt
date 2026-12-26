package dev.watchcontact.watch.hook

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.TextureView
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.ref.WeakReference

/**
 * 小米手表原版相机控制器（RemoteShoot.apk，包名 com.xiaomi.wear.camera）移植适配 Hook。
 *
 * 已通过完整反编译 D:\build\remoteshoot_src 实锤其在三星手表上失败的 3 个根因并逐一解决：
 * 1. 在 Galaxy Watch 7（Android 16）黑屏闪退：
 *    MainActivity.E() / onPause() / onDestroy() / CameraApplication.uncaughtException() 调用了
 *    Settings.Global.putInt(..., "cw_disable_wifimediator", 1/0)，非小米平台签名无 WRITE_SECURE_SETTINGS
 *    权限直接抛 SecurityException 并在 UncaughtExceptionHandler 中 killProcess。
 *    → 拦截 Settings.Global.putInt（对 cw_disable_wifimediator 返回 true）并保护 WifiManager.setWifiEnabled。
 * 2. 在朋友的 Galaxy Watch 8 能打开但点“去手机打开相机”没反应：
 *    RemoteShoot 通过 a3.e 绑定小米系统服务 com.xiaomi.wearable（relay.apk）的 BIND_LISTENER 发送指令；
 *    三星表上没有配对小米运动健康的 relay.apk。
 *    → 直接拦截 TransmitManager（a3.i.c(Bundle, a3.d)），将 cmd=1（打开相机）/ cmd=3 keycode=27（快门/录影）/
 *      cmd=3 keycode=259（切换拍照与录像模式）改走 Galaxy Watch Contact RFCOMM 链路直控小米手机，
 *      同时回馈打开成功状态并解锁 M61C（axolotlaxie）模式切换 UI。
 * 3. 取景画面预览：
 *    跳过对小米手机 Wi-Fi AP/RTSP 的依赖，直接把手机伴侣回传的 ACTION_CAMERA_PREVIEW 帧绘制到
 *    MainActivity.f1312y（TextureView）上，并隐藏“连接中”遮罩。
 */
object MiWatchCameraHook {

    const val TARGET_PACKAGE = HookContracts.PKG_MI_CAMERA
    private const val TAG = "GWContact/MiCamHook"

    @Volatile private var mainActivityRef: WeakReference<Any>? = null
    @Volatile private var appContextRef: WeakReference<Context>? = null
    @Volatile private var transmitManagerRef: WeakReference<Any>? = null
    @Volatile private var lastUnlinkedToastAt: Long = 0L
    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences(HookContracts.WATCH_APP_PKG, "gw_contact_state_cache").apply {
            makeWorldReadable()
        }
    }

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        hookCrashGuards(lpparam)
        hookDeviceAndPairingChecks(lpparam)
        hookTransmitManager(lpparam)
        hookMainActivityAndTasks(lpparam)
        registerPreviewReceiver(lpparam)
    }

    // ---------- 1. 彻底修复 Galaxy Watch 7 Android 16 黑屏闪退 ----------

    private fun hookCrashGuards(lpparam: LoadPackageParam) {
        // 拦截 Settings.Global.putInt(..., "cw_disable_wifimediator", *) 防止 SecurityException
        try {
            val globalCls = XposedHelpers.findClass("android.provider.Settings\$Global", lpparam.classLoader)
            XposedBridge.hookAllMethods(globalCls, "putInt", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val key = param.args.getOrNull(1) as? String ?: return
                    if (key == "cw_disable_wifimediator") {
                        param.result = true
                    }
                }
            })
            XposedBridge.log("$TAG Settings.Global.putInt guard armed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook Settings.Global failed: $t")
        }

        // 拦截 WifiManager.setWifiEnabled 防止 Android 10+ 抛安全异常
        try {
            val wifiCls = XposedHelpers.findClass("android.net.wifi.WifiManager", lpparam.classLoader)
            XposedBridge.hookAllMethods(wifiCls, "setWifiEnabled", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.result = true
                }
            })
        } catch (_: Throwable) {}

        // 拦截 setup_wizard_has_run 读取，避免 u2.d 判定未绑定手表
        try {
            val sysCls = XposedHelpers.findClass("android.provider.Settings\$System", lpparam.classLoader)
            XposedBridge.hookAllMethods(sysCls, "getInt", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val key = param.args.getOrNull(1) as? String ?: return
                    if (key == "setup_wizard_has_run") {
                        param.result = 1
                    }
                }
            })
        } catch (_: Throwable) {}
    }

    // ---------- 2. 解锁机型校验与蓝牙配对状态 ----------

    private fun hookDeviceAndPairingChecks(lpparam: LoadPackageParam) {
        // MainActivity.F() 原检查 ro.product.device == "axolotlaxie"，强制返回 true 解锁完整拍照/录像切换
        try {
            val actCls = XposedHelpers.findClass("$TARGET_PACKAGE.MainActivity", lpparam.classLoader)
            XposedHelpers.findAndHookMethod(actCls, "F", XC_MethodReplacement.returnConstant(true))
            XposedBridge.log("$TAG MainActivity.F() unlocked")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook MainActivity.F failed: $t")
        }

        // androidx.lifecycle.z.l() 检查小米手表蓝牙连接状态，放行以便走我们的 RFCOMM 手机链路
        try {
            val zCls = XposedHelpers.findClassIfExists("androidx.lifecycle.z", lpparam.classLoader)
            if (zCls != null) {
                for (m in zCls.declaredMethods) {
                    if (m.name == "l" && m.parameterTypes.isEmpty() && m.returnType == Boolean::class.javaPrimitiveType) {
                        XposedBridge.hookMethod(m, XC_MethodReplacement.returnConstant(true))
                        XposedBridge.log("$TAG androidx.lifecycle.z.l() bypassed")
                    }
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook z.l failed: $t")
        }
    }

    // ---------- 3. 接管 a3.i (TransmitManager)，彻底取代缺失的 relay.apk ----------

    private fun hookTransmitManager(lpparam: LoadPackageParam) {
        try {
            val tmCls = XposedHelpers.findClassIfExists("a3.i", lpparam.classLoader) ?: return
            XposedBridge.hookAllMethods(tmCls, "c", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val tm = param.thisObject ?: return
                    transmitManagerRef = WeakReference(tm)
                    val bundle = param.args.getOrNull(0) as? Bundle ?: return
                    val callback = param.args.getOrNull(1)
                    val ctx = (try {
                        XposedHelpers.getObjectField(tm, "a") as? Context
                    } catch (_: Throwable) {
                        try { XposedHelpers.getObjectField(tm, "f203a") as? Context } catch (_: Throwable) { null }
                    }) ?: appContextRef?.get()

                    val cmd = bundle.getInt("cmd", -1)
                    val keycode = bundle.getInt("keycode", -1)
                    val (mappedMsgId, mappedVal) = when {
                        cmd == 1 -> "request-camera-start" to "xiaomi_watch"
                        cmd == 3 && keycode == 27 -> "request-take-picture" to "xiaomi_watch"
                        cmd == 3 && keycode == 259 -> "set-shooting-mode" to "toggle"
                        else -> "xiaomi-camera-cmd" to "cmd=$cmd,keycode=$keycode"
                    }
                    XposedBridge.log("$TAG intercepted a3.i.c(cmd=$cmd, keycode=$keycode) -> $mappedMsgId")

                    val phoneLinked = if (ctx != null) {
                        dispatchCameraCmd(ctx, mappedMsgId, mappedVal, "{\"msgId\":\"$mappedMsgId\",\"value\":\"$mappedVal\",\"source\":\"xiaomi_remote_shoot\"}")
                    } else false

                    // 立刻向协程任务返回 code=0 成功，避免绑定 com.xiaomi.wearable 失败
                    Handler(Looper.getMainLooper()).post {
                        if (callback != null) {
                            try {
                                XposedHelpers.callMethod(callback, "a", 0, Bundle())
                            } catch (_: Throwable) {}
                        }
                        if (cmd == 1) {
                            notifyOpenCameraSuccess(tm)
                            if (phoneLinked) {
                                hideConnectingOverlay()
                            } else if (ctx != null) {
                                notifyPhoneUnlinked(ctx)
                            }
                        }
                    }

                    param.result = null
                }
            })
            XposedBridge.log("$TAG TransmitManager(a3.i.c) hooked (relay.apk replaced)")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookTransmitManager failed: $t")
        }
    }

    private fun notifyOpenCameraSuccess(tm: Any) {
        try {
            @Suppress("UNCHECKED_CAST")
            val listeners = (try {
                XposedHelpers.getObjectField(tm, "c") as? SparseArray<Any>
            } catch (_: Throwable) {
                XposedHelpers.getObjectField(tm, "f205c") as? SparseArray<Any>
            }) ?: return
            val openListener = listeners.get(1) ?: return
            val resp = Bundle().apply {
                putInt("status", 0)
                putBoolean("isSupportVideo", true)
            }
            XposedHelpers.callMethod(openListener, "a", resp)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG notifyOpenCameraSuccess failed: $t")
        }
    }

    // ---------- 4. 捕获 MainActivity 并屏蔽等待小米 Wi-Fi AP 的超时失败弹窗 ----------

    private fun hookMainActivityAndTasks(lpparam: LoadPackageParam) {
        try {
            val actCls = XposedHelpers.findClass("$TARGET_PACKAGE.MainActivity", lpparam.classLoader)
            XposedBridge.hookAllMethods(actCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject ?: return
                    mainActivityRef = WeakReference(act)
                    XposedBridge.log("$TAG MainActivity captured")
                }
            })
            // 阻止 Wi-Fi AP/RTSP 任务超时后把取景层隐藏并弹“连接失败”
            XposedBridge.hookAllMethods(actCls, "J", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val ctx = (param.thisObject as? Context) ?: appContextRef?.get()
                    if (ctx != null && queryPhoneLinked(ctx)) {
                        XposedBridge.log("$TAG suppressed MainActivity.J() Wi-Fi/RTSP fail overlay (RFCOMM linked)")
                        hideConnectingOverlay()
                        param.result = null
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookMainActivityAndTasks failed: $t")
        }
    }

    private fun hideConnectingOverlay() {
        val act = mainActivityRef?.get() ?: return
        Handler(Looper.getMainLooper()).post {
            try {
                // MainActivity.a() 即 onPlaySuccess()：隐藏 connecting_view 与失败遮罩
                XposedHelpers.callMethod(act, "a")
            } catch (_: Throwable) {}
        }
    }

    // ---------- 5. 接收手机端预览帧直接绘制到 RemoteShoot 的 TextureView ----------

    private fun registerPreviewReceiver(lpparam: LoadPackageParam) {
        try {
            val appCls = XposedHelpers.findClass("android.app.Application", lpparam.classLoader)
            XposedBridge.hookAllMethods(appCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    appContextRef = WeakReference(app)
                    val filter = IntentFilter().apply {
                        addAction(HookContracts.ACTION_CAMERA_PREVIEW)
                        addAction(HookContracts.ACTION_CAMERA_STATE)
                    }
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            when (intent.action) {
                                HookContracts.ACTION_CAMERA_PREVIEW -> {
                                    val bytes = intent.getByteArrayExtra(HookContracts.EXTRA_PREVIEW_BYTES) ?: return
                                    renderPreviewFrame(bytes)
                                }
                                HookContracts.ACTION_CAMERA_STATE -> {
                                    val msgId = intent.getStringExtra(HookContracts.EXTRA_CAMERA_MSG_ID).orEmpty()
                                    if (msgId == "on-camera-started" || msgId == "on-set-preview-state") {
                                        hideConnectingOverlay()
                                    }
                                }
                            }
                        }
                    }
                    if (Build.VERSION.SDK_INT >= 33) {
                        app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                    } else {
                        @Suppress("DEPRECATION")
                        app.registerReceiver(receiver, filter)
                    }
                    XposedBridge.log("$TAG preview receiver registered in $TARGET_PACKAGE")
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG registerPreviewReceiver failed: $t")
        }
    }

    private fun renderPreviewFrame(jpegBytes: ByteArray) {
        val act = mainActivityRef?.get() ?: return
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return
        Handler(Looper.getMainLooper()).post {
            try {
                hideConnectingOverlay()
                val tv = (try {
                    XposedHelpers.getObjectField(act, "y") as? TextureView
                } catch (_: Throwable) {
                    XposedHelpers.getObjectField(act, "f1312y") as? TextureView
                }) ?: return@post
                if (!tv.isAvailable) return@post
                val canvas: Canvas = tv.lockCanvas() ?: return@post
                try {
                    canvas.drawColor(Color.BLACK)
                    val vw = canvas.width.toFloat()
                    val vh = canvas.height.toFloat()
                    val bw = bmp.width.toFloat().coerceAtLeast(1f)
                    val bh = bmp.height.toFloat().coerceAtLeast(1f)
                    val scale = maxOf(vw / bw, vh / bh)
                    val dw = bw * scale
                    val dh = bh * scale
                    val left = (vw - dw) / 2f
                    val top = (vh - dh) / 2f
                    canvas.drawBitmap(bmp, Rect(0, 0, bmp.width, bmp.height), RectF(left, top, left + dw, top + dh), null)
                } finally {
                    tv.unlockCanvasAndPost(canvas)
                }
            } catch (t: Throwable) {
                XposedBridge.log("$TAG renderPreviewFrame failed: $t")
            }
        }
    }

    private fun dispatchCameraCmd(context: Context, msgId: String, value: String, rawJson: String): Boolean {
        val intent = Intent(HookContracts.ACTION_CAMERA_CMD).apply {
            setPackage(HookContracts.WATCH_APP_PKG)
            putExtra(HookContracts.EXTRA_CAMERA_MSG_ID, msgId)
            putExtra(HookContracts.EXTRA_CAMERA_VALUE, value)
            putExtra(HookContracts.EXTRA_CAMERA_RAW_JSON, rawJson)
        }
        try { context.sendBroadcast(intent) } catch (_: Throwable) {}
        return queryPhoneLinked(context)
    }

    private fun queryPhoneLinked(context: Context): Boolean = try {
        sharedPrefs.reload()
        sharedPrefs.getBoolean(HookContracts.EXTRA_PHONE_LINKED, false)
    } catch (_: Throwable) {
        false
    }

    private fun notifyPhoneUnlinked(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastUnlinkedToastAt < 4000L) return
        lastUnlinkedToastAt = now
        try {
            Toast.makeText(
                context.applicationContext,
                "请先在小米手机安装并连接 Galaxy Watch Contact 手机端",
                Toast.LENGTH_SHORT
            ).show()
        } catch (_: Throwable) {}
    }
}
