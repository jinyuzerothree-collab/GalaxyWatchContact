package dev.watchcontact.watch.hook

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.nio.charset.StandardCharsets

/**
 * 三星原生相机控制器（com.samsung.android.watch.cameracontroller）完整解禁与协议接管 Hook。
 *
 * 已通过反编译 D:\build\cam_src（v4.0.00.26）实锤的四大堵点及对应 Hook：
 * 1. 连小米手机不显示图标：OobeCompleteListener 调 PackageUtil.disablePackage() 禁用 PreviewActivity。
 *    → Hook PackageUtil.disablePackage 拦截禁用。
 * 2. 打开后黑屏卡死：PreviewActivity.isBtMirroringSupported() 检查 phoneOneUiVersion >= 50101。
 *    → Hook SharedPreferencesHelper.loadPreferences 与 PreviewActivity.isBtMirroringSupported 强制放行。
 * 3. 显示“我的手机不支持相机控制器”：原版 WearableRepositoryImpl.lambda$sendMessage$4 (sendMessageTo)
 *    走 GMS Wearable 把消息发给了小米手机上的三星插件，三星插件回发 "phone-camera-not-support-controller"
 *    进入 onMessageReceived() → PreviewViewModel.observeReceivePhoneCameraNotSupportController()。
 *    → 彻底拦截 lambda$sendMessage$4 阻止走 GMS，直接通过 ContactStateProvider/RFCOMM 转发到小米手机端，
 *      同时拦截 onMessageReceived 过滤所有三星不支持/未装插件错误消息，并屏蔽对应观察者。
 * 4. 预览与状态回灌：接收手机伴侣发回的 CAMERA_STATE / CAMERA_PREVIEW，注入 mMessageSubject / mBitmapSubject。
 */
object SamsungCameraHook {

    const val TARGET_PACKAGE = "com.samsung.android.watch.cameracontroller"
    private const val TAG = "GWContact/CamHook"
    private const val FORCE_ONEUI = 50101

    private val BLOCKED_INBOUND_MSGS = setOf(
        "phone-camera-not-support-controller",
        "camera-app-disabled",
        "phone-bluetooth-is-off",
        "phone-mirrored-with-other"
    )

    @Volatile private var repoRef: WeakReference<Any>? = null
    @Volatile private var appContextRef: WeakReference<Context>? = null
    @Volatile private var lastUnlinkedToastAt: Long = 0L
    private val receiverRegistered = java.util.concurrent.atomic.AtomicBoolean(false)
    private val previewLoggedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
    private val sharedPrefs: XSharedPreferences by lazy {
        XSharedPreferences(HookContracts.WATCH_APP_PKG, "gw_contact_state_cache").apply {
            makeWorldReadable()
        }
    }

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        hookOobeDisableBlocker(lpparam)
        hookOneUiAndMirroring(lpparam)
        hookPreviewViewModelErrorGuards(lpparam)
        hookWearableRepository(lpparam)
        registerCameraStateReceiver(lpparam)
    }

    // ---------- 1. 阻止 OOBE 禁用桌面图标 ----------

    private fun hookOobeDisableBlocker(lpparam: LoadPackageParam) {
        try {
            val pkgUtil = XposedHelpers.findClass(
                "$TARGET_PACKAGE.util.PackageUtil",
                lpparam.classLoader
            )
            XposedBridge.hookAllMethods(pkgUtil, "disablePackage", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    XposedBridge.log("$TAG blocked PackageUtil.disablePackage (keeping CameraController icon enabled)")
                    param.result = null
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookOobeDisableBlocker failed: $t")
        }
    }

    // ---------- 2. 修复非三星手机黑屏 ----------

    private fun hookOneUiAndMirroring(lpparam: LoadPackageParam) {
        try {
            val helperCls = XposedHelpers.findClass(
                "$TARGET_PACKAGE.util.SharedPreferencesHelper",
                lpparam.classLoader
            )
            XposedBridge.hookAllMethods(helperCls, "loadPreferences", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val args = param.args ?: return
                    if (args.size >= 3 && args[2] is Int) {
                        val key = args[1] as? String ?: return
                        if (key == "phoneOneUiVersion") {
                            val orig = param.result as? Int ?: 0
                            if (orig < FORCE_ONEUI) {
                                param.result = FORCE_ONEUI
                            }
                        }
                    }
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG SharedPreferencesHelper hook failed: $t")
        }

        try {
            val actCls = XposedHelpers.findClass(
                "$TARGET_PACKAGE.PreviewActivity",
                lpparam.classLoader
            )
            XposedBridge.hookAllMethods(actCls, "isBtMirroringSupported", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    param.result = true
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG PreviewActivity hook failed: $t")
        }
    }

    // ---------- 2.5 双保险屏蔽“我的手机不支持相机控制器”弹窗观察者 ----------

    private fun hookPreviewViewModelErrorGuards(lpparam: LoadPackageParam) {
        try {
            val vmCls = XposedHelpers.findClassIfExists(
                "$TARGET_PACKAGE.ui.preview.PreviewViewModel",
                lpparam.classLoader
            ) ?: return
            XposedBridge.hookAllMethods(vmCls, "observeReceivePhoneCameraNotSupportController", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    XposedBridge.log("$TAG disabled observeReceivePhoneCameraNotSupportController")
                    param.result = null
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookPreviewViewModelErrorGuards failed: $t")
        }
    }

    // ---------- 3. 彻底接管 WearableRepositoryImpl 双向消息与预览流 ----------

    private fun hookWearableRepository(lpparam: LoadPackageParam) {
        try {
            val repoCls = XposedHelpers.findClass(
                "$TARGET_PACKAGE.data.WearableRepositoryImpl",
                lpparam.classLoader
            )
            val gsonCls = XposedHelpers.findClass("$TARGET_PACKAGE.util.GsonUtil", lpparam.classLoader)

            // 捕获实例并固定占位 mNodeId，跳过 GMS Capability / Node 查询，同时直接注册状态与预览接收器
            XposedBridge.hookAllMethods(repoCls, "start", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val repo = param.thisObject ?: return
                    repoRef = WeakReference(repo)
                    forceFakeNodeId(repo)
                    val ctx = (XposedHelpers.getObjectField(repo, "mApplicationContext") as? Context)
                        ?: appContextRef?.get()
                    if (ctx != null) {
                        appContextRef = WeakReference(ctx.applicationContext ?: ctx)
                        ensureCameraStateReceiverRegistered(ctx.applicationContext ?: ctx, lpparam.classLoader)
                    }
                    XposedBridge.log("$TAG WearableRepositoryImpl captured (nodeId pinned)")
                }
            })
            XposedBridge.hookAllMethods(repoCls, "resetNodeId", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    forceFakeNodeId(param.thisObject ?: return)
                    param.result = null
                }
            })
            XposedBridge.hookAllMethods(repoCls, "updateNodeId", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    forceFakeNodeId(param.thisObject ?: return)
                    param.result = null
                }
            })

            // 关键修复：拦截 lambda$sendMessage$4 (sendMessageTo) 彻底阻止发往 GMS 三星插件！
            var hookedSendTo = false
            for (m in repoCls.declaredMethods) {
                if (m.name == "lambda\$sendMessage\$4" || m.name == "sendMessageTo") {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val repo = param.thisObject ?: return
                            repoRef = WeakReference(repo)
                            val ctx = (XposedHelpers.getObjectField(repo, "mApplicationContext") as? Context)
                                ?: appContextRef?.get()
                            val msgObj = param.args.getOrNull(1)
                            val rxEmitter = param.args.getOrNull(2)

                            if (ctx != null && msgObj != null) {
                                val json = try {
                                    XposedHelpers.callStaticMethod(gsonCls, "toJson", msgObj) as? String
                                } catch (_: Throwable) { null }
                                if (json != null) {
                                    forwardCameraCmd(ctx, json)
                                }
                            }
                            // 立刻以成功回调通知 Rx Single，防止超时或回退到错误弹窗
                            if (rxEmitter != null) {
                                try {
                                    XposedHelpers.callMethod(rxEmitter, "a", "success: 1")
                                } catch (_: Throwable) {}
                            }
                            param.result = null
                        }
                    })
                    hookedSendTo = true
                    XposedBridge.log("$TAG WearableRepositoryImpl.${m.name} intercepted (GMS blocked)")
                }
            }

            // 兜底：若不同版本混淆名不同，仍保底在 sendMessage 转发
            if (!hookedSendTo) {
                XposedBridge.hookAllMethods(repoCls, "sendMessage", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val repo = param.thisObject ?: return
                        repoRef = WeakReference(repo)
                        val ctx = (XposedHelpers.getObjectField(repo, "mApplicationContext") as? Context)
                            ?: appContextRef?.get()
                            ?: return
                        val list = param.args.firstOrNull() as? List<*> ?: return
                        for (item in list) {
                            if (item == null) continue
                            val json = try {
                                XposedHelpers.callStaticMethod(gsonCls, "toJson", item) as? String
                            } catch (_: Throwable) { null } ?: continue
                            forwardCameraCmd(ctx, json)
                        }
                    }
                })
            }

            // 关键修复：拦截 onMessageReceived，丢弃三星 Watch7 Plugin 发来的“不支持相机控制器”等错误消息
            XposedBridge.hookAllMethods(repoCls, "onMessageReceived", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val mVar = param.args.firstOrNull() ?: return
                    val dataBytes = try {
                        XposedHelpers.getObjectField(mVar, "f5738d") as? ByteArray
                    } catch (_: Throwable) {
                        try { XposedHelpers.callMethod(mVar, "getData") as? ByteArray } catch (_: Throwable) { null }
                    } ?: return
                    val payload = String(dataBytes, StandardCharsets.UTF_8)
                    val msgId = try { JSONObject(payload).optString("msgId", "") } catch (_: Throwable) { "" }
                    if (msgId in BLOCKED_INBOUND_MSGS ||
                        payload.contains("phone-camera-not-support-controller") ||
                        payload.contains("camera-app-disabled")
                    ) {
                        XposedBridge.log("$TAG dropped Samsung rejection msg: $msgId")
                        param.result = null
                    }
                }
            })
            XposedBridge.log("$TAG WearableRepositoryImpl.onMessageReceived filter armed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookWearableRepository failed: $t")
        }
    }

    private fun forceFakeNodeId(repo: Any) {
        try {
            XposedHelpers.setObjectField(repo, "mNodeId", "xiaomi_contact_phone")
        } catch (_: Throwable) {}
    }

    private fun forwardCameraCmd(context: Context, rawJson: String) {
        val parsed = try { JSONObject(rawJson) } catch (_: Throwable) { JSONObject() }
        val msgId = parsed.optString("msgId", "")
        val value = parsed.optString("value", "")
        XposedBridge.log("$TAG outbound camera cmd: msgId=$msgId value=$value")

        val phoneLinked = try {
            sharedPrefs.reload()
            sharedPrefs.getBoolean(HookContracts.EXTRA_PHONE_LINKED, false)
        } catch (_: Throwable) {
            false
        }

        val intent = Intent(HookContracts.ACTION_CAMERA_CMD).apply {
            setPackage(HookContracts.WATCH_APP_PKG)
            putExtra(HookContracts.EXTRA_CAMERA_MSG_ID, msgId)
            putExtra(HookContracts.EXTRA_CAMERA_VALUE, value)
            putExtra(HookContracts.EXTRA_CAMERA_RAW_JSON, rawJson)
        }
        try { context.sendBroadcast(intent) } catch (_: Throwable) {}

        if (!phoneLinked && (msgId == "request-camera-start" || msgId == "notify-camera-controller-app-launched")) {
            val now = System.currentTimeMillis()
            if (now - lastUnlinkedToastAt > 4000L) {
                lastUnlinkedToastAt = now
                Handler(Looper.getMainLooper()).post {
                    try {
                        Toast.makeText(
                            context.applicationContext,
                            "请先在小米手机安装并连接 Galaxy Watch Contact 手机端",
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun registerCameraStateReceiver(lpparam: LoadPackageParam) {
        try {
            val appCls = XposedHelpers.findClass("android.app.Application", lpparam.classLoader)
            XposedBridge.hookAllMethods(appCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    appContextRef = WeakReference(app)
                    ensureCameraStateReceiverRegistered(app, lpparam.classLoader)
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG registerCameraStateReceiver failed: $t")
        }
    }

    private fun ensureCameraStateReceiverRegistered(ctx: Context, cl: ClassLoader) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        try {
            val filter = IntentFilter().apply {
                addAction(HookContracts.ACTION_CAMERA_STATE)
                addAction(HookContracts.ACTION_CAMERA_PREVIEW)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        HookContracts.ACTION_CAMERA_STATE -> {
                            val msgId = intent.getStringExtra(HookContracts.EXTRA_CAMERA_MSG_ID) ?: return
                            val value = intent.getStringExtra(HookContracts.EXTRA_CAMERA_VALUE) ?: ""
                            injectCameraState(msgId, value, cl)
                        }
                        HookContracts.ACTION_CAMERA_PREVIEW -> {
                            val bytes = intent.getByteArrayExtra(HookContracts.EXTRA_PREVIEW_BYTES) ?: return
                            val type = intent.getIntExtra(HookContracts.EXTRA_PREVIEW_TYPE, 0)
                            injectCameraPreview(bytes, type, cl)
                        }
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(receiver, filter)
            }
            XposedBridge.log("$TAG camera state receiver registered on ${ctx.javaClass.simpleName}")
        } catch (t: Throwable) {
            receiverRegistered.set(false)
            XposedBridge.log("$TAG ensureCameraStateReceiverRegistered failed: $t")
        }
    }

    private fun injectCameraState(msgId: String, value: String, cl: ClassLoader) {
        val repo = repoRef?.get() ?: return
        try {
            val msgCls = XposedHelpers.findClass("$TARGET_PACKAGE.model.message.ReceivedMessage", cl)
            val received = XposedHelpers.newInstance(msgCls, msgId, value)
            val subject = XposedHelpers.getObjectField(repo, "mMessageSubject") ?: return
            emitToRxSubject(subject, received)
            XposedBridge.log("$TAG injected camera state: $msgId")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG injectCameraState failed: $t")
        }
    }

    private fun injectCameraPreview(jpegBytes: ByteArray, type: Int, cl: ClassLoader) {
        val repo = repoRef?.get() ?: return
        try {
            val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return
            val wrapCls = XposedHelpers.findClass("$TARGET_PACKAGE.model.WrapBitmap", cl)
            val wrap = XposedHelpers.newInstance(wrapCls, bmp, null, type)
            val subject = XposedHelpers.getObjectField(repo, "mBitmapSubject") ?: return
            emitToRxSubject(subject, wrap)
            if (previewLoggedOnce.compareAndSet(false, true)) {
                XposedBridge.log("$TAG injected camera preview frame (${jpegBytes.size} bytes)")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG injectCameraPreview failed: $t")
        }
    }

    /** 兼容混淆后的 RxJava Subject.onNext(Object)（v4.0.00.26 为 K2.b.i(Object)） */
    private fun emitToRxSubject(subject: Any, payload: Any) {
        try {
            XposedHelpers.callMethod(subject, "i", payload)
            return
        } catch (_: Throwable) {}
        try {
            XposedHelpers.callMethod(subject, "onNext", payload)
            return
        } catch (_: Throwable) {}
        for (m in subject.javaClass.methods) {
            if (m.parameterTypes.size == 1 && m.parameterTypes[0] == Any::class.java && m.returnType == Void.TYPE) {
                if (m.name != "equals" && m.name != "wait") {
                    m.invoke(subject, payload)
                    return
                }
            }
        }
    }
}
