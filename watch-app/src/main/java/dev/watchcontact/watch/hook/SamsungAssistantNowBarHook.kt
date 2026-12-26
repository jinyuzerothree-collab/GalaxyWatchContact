package dev.watchcontact.watch.hook

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Base64
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * 三星生活助手（com.samsung.android.app.sreminder 1.2.02.9 Wear OS）原厂 Now Bar 实时窗桥接 Hook：
 * - 利用三星生活助手在 One UI 8 Watch SecClockworkSysUi 中的官方 Now Bar 白名单权限；
 * - 严格按反编译实锤的 OngoingHelper / OngoingSmartAlertNotiData 协议构造：
 *   customDisplayBundle { enableNowBar = true, nowBarData = { cardIconLeft, cardColorStart, cardColorEnd,
 *   cardContents, cardContentsAmbient, expandViewIcon, expandViewColorStart, expandViewColorEnd,
 *   expandPrimaryInfo, expandSecondaryInfo, type } }
 * - 统一承接手机小米超级岛推送的全部实时活动（打车 / 外卖 / 快递取件码 / 航班 / 高铁 / 导航），
 *   全部以 100% 三星原厂渐变 Now Bar 胶囊 + 原厂展开大卡呈现。
 */
object SamsungAssistantNowBarHook {

    private const val TAG = "GWContact/SReminderNowBar"
    const val TARGET_PACKAGE = "com.samsung.android.app.sreminder"
    const val ACTION_NOWBAR_PUSH = "dev.watchcontact.watch.ACTION_SREMINDER_NOWBAR"
    private const val CHANNEL_ID = "nowbar_notifications_reminder_channel_id"

    @Volatile private var receiverRegistered = false
    @Volatile private var activeDetailActivityRef: java.lang.ref.WeakReference<android.app.Activity>? = null
    @Volatile private var activeDetailNotifId: Int = -1
    @Volatile private var liveRefreshHandler: ((android.app.Activity, Intent) -> Unit)? = null

    fun handle(lpparam: LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        val cl = lpparam.classLoader

        // 1. 强制开启 OngoingHelper.isSupportNowBar() = true（避免国际版/海外版固件因 CSC 屏蔽 Now Bar）
        try {
            val helperCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.app.sreminder.autoreminder.ongoing.OngoingHelper", cl
            )
            if (helperCls != null) {
                XposedBridge.hookAllMethods(helperCls, "isSupportNowBar", XC_MethodReplacement.returnConstant(true))
                XposedBridge.log("$TAG forced OngoingHelper.isSupportNowBar() = true")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook isSupportNowBar failed: $t")
        }

        // 2. 在 SAWearApplication.onCreate 中注册实时窗接收器
        try {
            XposedBridge.hookAllMethods(Application::class.java, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    registerNowBarReceiver(app)
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook Application.onCreate failed: $t")
        }

        // 3. 接管三星生活助手原厂 AutoReminderActivity：点开表盘底部 Now Bar 时同进程秒开原厂风格全屏详情大卡
        //    （零跨进程延迟、纯原生 Android View 渲染、锁定视图与拦截空数据自动 finish()、右滑返回丝滑绝不黑表盘）
        try {
            val actCls = XposedHelpers.findClassIfExists(
                "com.samsung.android.app.sreminder.autoreminder.ui.AutoReminderActivity", cl
            )
            if (actCls != null) {
                val renderingOwnView = ThreadLocal<Boolean>()
                val allowFinishSet = java.util.Collections.newSetFromMap(java.util.WeakHashMap<android.app.Activity, Boolean>())
                val createdAtMap = java.util.Collections.synchronizedMap(java.util.WeakHashMap<android.app.Activity, Long>())
                XposedBridge.hookAllMethods(actCls, "setContentView", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? android.app.Activity ?: return
                        if (act.intent?.getBooleanExtra("gw_nowbar_detail", false) == true && renderingOwnView.get() != true) {
                            param.result = null
                        }
                    }
                })
                // 仅拦截 com.samsung.android.app.sreminder 自身空库逻辑发起的 finish()；
                // 任何系统右滑返回 / Android 16 OnBackInvokedDispatcher / 按键 / 收起按钮 100% 瞬间放行，绝不残留透明层卡死表盘！
                val guardFinish = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? android.app.Activity ?: return
                        if (act.intent?.getBooleanExtra("gw_nowbar_detail", false) != true) return
                        if (allowFinishSet.contains(act)) return
                        val createdAt = createdAtMap[act] ?: 0L
                        val ageMs = android.os.SystemClock.uptimeMillis() - createdAt
                        if (ageMs > 1500L) return
                        val callerFromSReminderOnly = Thread.currentThread().stackTrace.any { st ->
                            st.className.startsWith("com.samsung.android.app.sreminder.")
                        } && Thread.currentThread().stackTrace.none { st ->
                            val cn = st.className
                            cn.contains("OnBackInvoked", ignoreCase = true) ||
                                cn.contains("SwipeDismiss", ignoreCase = true) ||
                                cn.contains("InputEvent", ignoreCase = true) ||
                                cn.contains("ViewRootImpl", ignoreCase = true) ||
                                cn.contains("DecorView", ignoreCase = true) ||
                                st.methodName == "onBackPressed" ||
                                st.methodName == "performClick"
                        }
                        if (callerFromSReminderOnly) {
                            XposedBridge.log("$TAG blocked sreminder empty-DB auto-finish (age=${ageMs}ms)")
                            param.result = null
                        }
                    }
                }
                try { XposedBridge.hookAllMethods(android.app.Activity::class.java, "finish", guardFinish) } catch (_: Throwable) {}
                try { XposedBridge.hookAllMethods(android.app.Activity::class.java, "finishAndRemoveTask", guardFinish) } catch (_: Throwable) {}
                try {
                    XposedBridge.hookAllMethods(android.app.Activity::class.java, "onBackPressed", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            (param.thisObject as? android.app.Activity)?.let { allowFinishSet.add(it) }
                        }
                    })
                } catch (_: Throwable) {}
                try {
                    XposedBridge.hookAllMethods(android.app.Activity::class.java, "dispatchKeyEvent", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val act = param.thisObject as? android.app.Activity ?: return
                            val ev = param.args.firstOrNull() as? android.view.KeyEvent ?: return
                            if (ev.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                                allowFinishSet.add(act)
                            }
                        }
                    })
                } catch (_: Throwable) {}

                val applyLocked = { act: android.app.Activity, intent: Intent ->
                    renderingOwnView.set(true)
                    try {
                        renderNativeDetailView(act, intent) {
                            allowFinishSet.add(act)
                            try {
                                act.finishAndRemoveTask()
                            } catch (_: Throwable) {
                                act.finish()
                            }
                            @Suppress("DEPRECATION")
                            try { act.overridePendingTransition(0, 0) } catch (_: Throwable) {}
                        }
                    } finally {
                        renderingOwnView.set(false)
                    }
                }
                liveRefreshHandler = applyLocked
                XposedBridge.hookAllMethods(actCls, "onCreate", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? android.app.Activity ?: return
                        val intent = act.intent ?: return
                        if (intent.getBooleanExtra("gw_nowbar_detail", false)) {
                            allowFinishSet.remove(act)
                            createdAtMap[act] = android.os.SystemClock.uptimeMillis()
                            activeDetailActivityRef = java.lang.ref.WeakReference(act)
                            activeDetailNotifId = intent.getIntExtra("notif_id", -1)
                            applyLocked(act, intent)
                        }
                    }
                })
                XposedBridge.hookAllMethods(actCls, "onNewIntent", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? android.app.Activity ?: return
                        val intent = param.args.firstOrNull() as? Intent ?: return
                        if (intent.getBooleanExtra("gw_nowbar_detail", false)) {
                            allowFinishSet.remove(act)
                            createdAtMap[act] = android.os.SystemClock.uptimeMillis()
                            activeDetailActivityRef = java.lang.ref.WeakReference(act)
                            activeDetailNotifId = intent.getIntExtra("notif_id", -1)
                            act.intent = intent
                            applyLocked(act, intent)
                        }
                    }
                })
                XposedBridge.hookAllMethods(actCls, "onDestroy", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val act = param.thisObject as? android.app.Activity ?: return
                        if (activeDetailActivityRef?.get() === act) {
                            activeDetailActivityRef = null
                            activeDetailNotifId = -1
                        }
                    }
                })
                XposedBridge.log("$TAG hooked AutoReminderActivity (timed auto-finish guard, zero swipe freeze)")
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hook AutoReminderActivity failed: $t")
        }

        XposedBridge.log("$TAG armed in $TARGET_PACKAGE")
    }

    @Synchronized
    private fun registerNowBarReceiver(app: Application) {
        if (receiverRegistered) return
        val filter = IntentFilter(ACTION_NOWBAR_PUSH)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                try {
                    handleNowBarIntent(context, intent)
                    resultCode = android.app.Activity.RESULT_OK
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG handleNowBarIntent failed: $t")
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
            XposedBridge.log("$TAG NowBar bridge receiver registered in sreminder")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG registerReceiver failed: $t")
        }
    }

    private fun handleNowBarIntent(ctx: Context, intent: Intent) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val op = intent.getStringExtra("op") ?: "show"
        val notifId = intent.getIntExtra("notif_id", 51001)
        if (op == "dismiss") {
            nm.cancel(notifId)
            val openAct = activeDetailActivityRef?.get()
            if (openAct != null && !openAct.isFinishing && !openAct.isDestroyed && activeDetailNotifId == notifId) {
                openAct.runOnUiThread {
                    try { openAct.finishAndRemoveTask() } catch (_: Throwable) { try { openAct.finish() } catch (_: Throwable) {} }
                }
            }
            return
        }

        if (Build.VERSION.SDK_INT >= 26) {
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "三星生活助手实时窗", NotificationManager.IMPORTANCE_HIGH).apply {
                        setSound(null, null)
                        enableVibration(false)
                    }
                )
            }
        }

        val cardType = intent.getStringExtra("card_type") ?: "taxi"
        val navMode = intent.getStringExtra("nav_mode").orEmpty()
        val pillText = intent.getStringExtra("pill_text").orEmpty().ifBlank { "实时动态" }
        val primaryInfo = intent.getStringExtra("primary_info").orEmpty().ifBlank { pillText }
        val secondaryInfo = intent.getStringExtra("secondary_info").orEmpty()
        val rawAccent = intent.getIntExtra("color_start", Color.parseColor("#FF1F6FEB"))
        // 使用三星 One UI 8 Watch 原厂低饱和度深色微渐变（OLED 高级质感，绝不刺眼）
        val (colorStart, colorEnd) = resolveOneUiDarkGradient(cardType, rawAccent)
        val iconB64 = intent.getStringExtra("icon_b64").orEmpty()
        val cardId = intent.getStringExtra("card_id").orEmpty().ifBlank { "nowbar_$notifId" }

        val navCombined = "$primaryInfo $pillText $secondaryInfo"
        val iconObj: Icon = if (cardType.equals("nav", ignoreCase = true)) {
            Icon.createWithBitmap(buildNavDirectionBitmap(navCombined, 96, navMode))
        } else {
            decodeIcon(iconB64) ?: resolveSReminderFallbackIcon(ctx, cardType)
        }
        val iconBgObj: Icon = resolveSReminderIconBg(ctx, cardType, rawAccent)

        // 严格对齐三星生活助手 1.2.02.9 OngoingSmartAlertNotiData.getOngoingActivityBundle() 的全部键名
        val sreminderType = when (cardType) {
            "ride" -> "taxi"
            "express", "pickup", "parcel" -> "express"
            "flight" -> "flight"
            "train" -> "train"
            else -> "taxi"
        }
        val nowBarData = Bundle().apply {
            putString("type", sreminderType)
            putParcelable("cardIconLeft", iconObj)
            putParcelable("cardIconBgLeft", iconBgObj)
            putInt("cardColorStart", colorStart)
            putInt("cardColorEnd", colorEnd)
            putString("cardContents", pillText)
            putString("cardContentsAmbient", pillText)
            putParcelable("expandViewIcon", iconObj)
            putParcelable("expandViewIconBg", iconBgObj)
            putInt("expandViewColorStart", colorStart)
            putInt("expandViewColorEnd", colorEnd)
            putString("expandPrimaryInfo", primaryInfo)
            putString("expandSecondaryInfo", secondaryInfo)
        }
        val customDisplayBundle = Bundle().apply {
            putBoolean("enableNowBar", true)
            putBundle("nowBarData", nowBarData)
        }

        val detailIntent = Intent().apply {
            setClassName(ctx.packageName, "com.samsung.android.app.sreminder.autoreminder.ui.AutoReminderActivity")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("gw_nowbar_detail", true)
            putExtra("card_type", cardType)
            putExtra("nav_mode", navMode)
            putExtra("pill_text", pillText)
            putExtra("primary_info", primaryInfo)
            putExtra("secondary_info", secondaryInfo)
            putExtra("color_start", colorStart)
            putExtra("color_end", colorEnd)
            putExtra("accent_color", rawAccent)
            putExtra("notif_id", notifId)
            if (iconB64.isNotBlank()) putExtra("icon_b64", iconB64)
        }
        val detailPi = PendingIntent.getActivity(
            ctx,
            notifId,
            detailIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // 若用户当前正停留在同一个实况窗详情页（例如地铁换乘切换为步行、或进入下一站/下一趟地铁），原位实时无缝刷新页面！
        val openAct = activeDetailActivityRef?.get()
        if (openAct != null && !openAct.isFinishing && !openAct.isDestroyed && activeDetailNotifId == notifId) {
            val updater = liveRefreshHandler
            if (updater != null) {
                openAct.runOnUiThread {
                    if (!openAct.isFinishing && !openAct.isDestroyed) {
                        openAct.intent = detailIntent
                        updater(openAct, detailIntent)
                    }
                }
            }
        }

        val smallIconRes = ctx.resources.getIdentifier("ongoing_icon_sa", "drawable", ctx.packageName)
            .takeIf { it != 0 } ?: ctx.applicationInfo.icon
        val extras = Bundle().apply {
            putBundle("customDisplayBundle", customDisplayBundle)
        }

        // 1:1 复刻 OngoingHelper.a (isSupportNowBar == true 分支)：
        // 点击表盘底部 Now Bar 胶囊同进程秒开 AutoReminderActivity 原厂风格详情页（展示师傅/车型/距离/取件码等全部详细数据）
        val cl = ctx.classLoader
        val compatBuilderCls = XposedHelpers.findClassIfExists("androidx.core.app.NotificationCompat\$Builder", cl)
        if (compatBuilderCls != null) {
            val nb = XposedHelpers.newInstance(compatBuilderCls, ctx, CHANNEL_ID)
            XposedHelpers.callMethod(nb, "setSmallIcon", smallIconRes)
            try { XposedHelpers.callMethod(nb, "setContentTitle", primaryInfo) } catch (_: Throwable) {}
            try { XposedHelpers.callMethod(nb, "setContentText", secondaryInfo.ifBlank { pillText }) } catch (_: Throwable) {}
            try { XposedHelpers.callMethod(nb, "setPriority", 1) } catch (_: Throwable) {}
            try { XposedHelpers.callMethod(nb, "setAutoCancel", false) } catch (_: Throwable) {}
            XposedHelpers.callMethod(nb, "setContentIntent", detailPi)
            try { XposedHelpers.callMethod(nb, "setCategory", Notification.CATEGORY_EVENT) } catch (_: Throwable) {}
            XposedHelpers.callMethod(nb, "addExtras", extras)
            val notification = XposedHelpers.callMethod(nb, "build") as Notification
            nm.notify(notifId, notification)
            // 验证码类实时窗 90 秒后自动收起，不长期占表盘底部
            if (cardType == "smscode") {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    try { nm.cancel(notifId) } catch (_: Throwable) {}
                }, 90_000L)
            }
            XposedBridge.log("$TAG posted 1:1 PURE Samsung NowBar (AutoReminderActivity detail) id=$notifId type=$sreminderType pill='$pillText'")
            return
        }

        // 兜底：原生 Notification.Builder
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(ctx, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(ctx)
        }
        builder
            .setSmallIcon(smallIconRes)
            .setContentTitle(primaryInfo)
            .setContentText(secondaryInfo.ifBlank { pillText })
            .setAutoCancel(false)
            .setContentIntent(detailPi)
            .setCategory(Notification.CATEGORY_EVENT)
            .addExtras(extras)

        nm.notify(notifId, builder.build())
        XposedBridge.log("$TAG posted fallback PURE Samsung NowBar id=$notifId type=$sreminderType pill='$pillText'")
    }

    /** 同进程在三星生活助手 AutoReminderActivity 内渲染 One UI 8 Watch 原厂风格详情大卡 */
    private fun renderNativeDetailView(act: android.app.Activity, intent: Intent, onUserClose: () -> Unit) {
        try {
            val dp = { v: Float ->
                android.util.TypedValue.applyDimension(
                    android.util.TypedValue.COMPLEX_UNIT_DIP, v, act.resources.displayMetrics
                ).toInt()
            }
            val cardType = intent.getStringExtra("card_type") ?: "ride"
            val primary = intent.getStringExtra("primary_info").orEmpty().ifBlank {
                intent.getStringExtra("pill_text").orEmpty().ifBlank { "实时动态" }
            }
            val secondary = intent.getStringExtra("secondary_info").orEmpty()
            val colorStart = intent.getIntExtra("color_start", Color.parseColor("#FF2B1D10"))
            val colorEnd = intent.getIntExtra("color_end", Color.parseColor("#FF121010"))
            val accent = intent.getIntExtra("accent_color", Color.parseColor("#FFFF9500"))
            val iconB64 = intent.getStringExtra("icon_b64").orEmpty()
            val notifId = intent.getIntExtra("notif_id", -1)

            val typeLabel = when (cardType.lowercase()) {
                "ride", "taxi" -> "出行打车"
                "food" -> "外卖配送"
                "parcel", "express", "pickup" -> "快递取件"
                "nav" -> "实时导航"
                "flight" -> "航班动态"
                "train" -> "列车行程"
                "coffee" -> "饮品取餐"
                "smscode" -> "短信验证码"
                else -> "实时动态"
            }

            val root = android.widget.FrameLayout(act).apply {
                setBackgroundColor(Color.BLACK)
            }
            // 按圆表内切圆精准控制边距与字号，确保所有信息板块一打开即 100% 单屏完整呈现、零残缺零裁切
            val container = android.widget.LinearLayout(act).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setPadding(dp(22f), dp(16f), dp(22f), dp(14f))
            }

            val navMode = intent.getStringExtra("nav_mode").orEmpty().lowercase()
            val isNav = cardType.equals("nav", ignoreCase = true)
            if (isNav) {
                val navCombined = "$primary ${intent.getStringExtra("pill_text").orEmpty()} $secondary"
                val isTransit = navMode.contains("transit") ||
                    Regex("(地铁|号线|公交|换乘|下一站|下车|站后)").containsMatchIn(navCombined)
                val navParts = secondary.split("·").map { it.trim() }.filter { it.isNotBlank() }

                if (isTransit) {
                    // 公共交通（地铁/公交）专属单屏完整视图：当前线路胶囊 + 下一站大字 + 何时下车 + 换乘几号线
                    val lineTag = navParts.firstOrNull { it.contains("当前") || it.contains("号线") || it.contains("路") }
                        ?.replace("当前", "")?.trim()
                        ?: "公共交通"
                    val transferTag = navParts.firstOrNull { it.contains("换乘") }
                    val exitInfo = navParts.filter { it != "当前 $lineTag" && it != lineTag && it != transferTag }
                        .joinToString(" · ")

                    val topRow = android.widget.LinearLayout(act).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                    }
                    topRow.addView(android.widget.ImageView(act).apply {
                        setImageBitmap(buildNavDirectionBitmap(navCombined, 96, "transit"))
                        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    }, android.widget.LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { marginEnd = dp(6f) })
                    topRow.addView(android.widget.TextView(act).apply {
                        text = lineTag
                        setTextColor(Color.WHITE)
                        textSize = 12f
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                        setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
                        background = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = dp(10f).toFloat()
                            setColor(Color.parseColor("#FF1A4B8C"))
                        }
                    })
                    container.addView(topRow, android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6f) })

                    // 下一站主标题
                    container.addView(android.widget.TextView(act).apply {
                        text = primary
                        gravity = android.view.Gravity.CENTER
                        setTextColor(Color.WHITE)
                        textSize = 17f
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                    }, android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(4f) })

                    // 还有几站/多久下车
                    if (exitInfo.isNotBlank()) {
                        container.addView(android.widget.TextView(act).apply {
                            text = exitInfo
                            gravity = android.view.Gravity.CENTER
                            setTextColor(Color.parseColor("#FF2EE68E"))
                            textSize = 13f
                            maxLines = 2
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                        }, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(5f) })
                    }

                    // 换乘提示胶囊
                    if (!transferTag.isNullOrBlank()) {
                        container.addView(android.widget.TextView(act).apply {
                            text = transferTag
                            gravity = android.view.Gravity.CENTER
                            setTextColor(Color.parseColor("#FFFFD166"))
                            textSize = 12f
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                            setPadding(dp(10f), dp(3f), dp(10f), dp(3f))
                            background = android.graphics.drawable.GradientDrawable().apply {
                                cornerRadius = dp(12f).toFloat()
                                setColor(Color.parseColor("#FF2E2410"))
                                setStroke(dp(1f), Color.parseColor("#55FFD166"))
                            }
                        }, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6f) })
                    }
                } else {
                    // 驾车 / 骑行 / 步行单屏完整导航：模式小标 + 48dp 方向大箭头 + 距离/转向大字 + 道路胶囊 + 剩余时间
                    val modeLabel = when {
                        navMode.contains("bike") || navCombined.contains("骑行") -> "骑行"
                        navMode.contains("walk") || navCombined.contains("步行") -> "步行"
                        else -> "驾车"
                    }
                    val navIconView = android.widget.ImageView(act).apply {
                        setImageBitmap(buildNavDirectionBitmap(navCombined, 144, navMode))
                        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    }
                    container.addView(
                        navIconView,
                        android.widget.LinearLayout.LayoutParams(dp(46f), dp(46f)).apply {
                            bottomMargin = dp(5f)
                        }
                    )

                    val distMatch = Regex("(\\d+(?:\\.\\d+)?\\s*(?:公里|千米|km|米|m))", RegexOption.IGNORE_CASE).find(primary)
                    if (distMatch != null) {
                        val distStr = distMatch.groupValues[1].replace(" ", "")
                        val actionStr = primary.replace(distMatch.value, "").trim().ifBlank { primary }
                        val mainRow = android.widget.LinearLayout(act).apply {
                            orientation = android.widget.LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER
                        }
                        mainRow.addView(android.widget.TextView(act).apply {
                            text = distStr
                            setTextColor(Color.parseColor("#FF2EE68E"))
                            textSize = 19f
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                        }, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(6f) })
                        mainRow.addView(android.widget.TextView(act).apply {
                            text = actionStr
                            setTextColor(Color.WHITE)
                            textSize = 17f
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                        })
                        container.addView(mainRow, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(5f) })
                    } else {
                        container.addView(android.widget.TextView(act).apply {
                            text = primary
                            gravity = android.view.Gravity.CENTER
                            setTextColor(Color.WHITE)
                            textSize = 17f
                            maxLines = 2
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                        }, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(5f) })
                    }

                    val roadPart = navParts.firstOrNull()
                    if (!roadPart.isNullOrBlank()) {
                        container.addView(android.widget.TextView(act).apply {
                            text = "$modeLabel · $roadPart"
                            gravity = android.view.Gravity.CENTER
                            setTextColor(Color.WHITE)
                            textSize = 12f
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
                            background = android.graphics.drawable.GradientDrawable().apply {
                                cornerRadius = dp(12f).toFloat()
                                setColor(Color.parseColor("#FF132E22"))
                                setStroke(dp(1f), Color.parseColor("#4400E676"))
                            }
                        }, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(4f) })
                    }
                    val restInfo = navParts.drop(1).joinToString(" · ")
                    if (restInfo.isNotBlank()) {
                        container.addView(android.widget.TextView(act).apply {
                            text = restInfo
                            gravity = android.view.Gravity.CENTER
                            setTextColor(Color.parseColor("#FFB8C2CC"))
                            textSize = 11.5f
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        }, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6f) })
                    }
                }
            } else {
                // 通用实时动态（打车/外卖/快递/饮品/高铁/航班）：紧凑单屏完整呈现，一打开看全所有字段不残缺
                val header = android.widget.LinearLayout(act).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER
                }
                val iconBox = android.widget.FrameLayout(act).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(Color.parseColor("#24FFFFFF"))
                    }
                    setPadding(dp(3f), dp(3f), dp(3f), dp(3f))
                }
                val iconView = android.widget.ImageView(act).apply {
                    val ic = decodeIcon(iconB64) ?: resolveSReminderFallbackIcon(act, cardType)
                    setImageIcon(ic)
                    adjustViewBounds = true
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                }
                iconBox.addView(
                    iconView,
                    android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.view.Gravity.CENTER
                    )
                )
                header.addView(iconBox, android.widget.LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { marginEnd = dp(6f) })
                header.addView(android.widget.TextView(act).apply {
                    text = typeLabel
                    setTextColor(Color.parseColor("#FFD1D5DB"))
                    textSize = 12f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                })
                container.addView(header)

                val cardBox = android.widget.LinearLayout(act).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                    background = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                        intArrayOf(colorStart, colorEnd)
                    ).apply {
                        cornerRadius = dp(18f).toFloat()
                        setStroke(dp(1f), Color.parseColor("#2AFFFFFF"))
                    }
                }
                cardBox.addView(android.widget.TextView(act).apply {
                    text = primary
                    setTextColor(Color.WHITE)
                    textSize = 14.5f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                })

                val details = secondary.split("·").map { it.trim() }.filter { it.isNotBlank() }.take(3)
                if (details.isNotEmpty()) {
                    val divider = android.view.View(act).apply { setBackgroundColor(Color.parseColor("#22FFFFFF")) }
                    cardBox.addView(divider, android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(1f)
                    ).apply { topMargin = dp(6f); bottomMargin = dp(6f) })
                    for (line in details) {
                        val row = android.widget.LinearLayout(act).apply {
                            orientation = android.widget.LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                        }
                        val dot = android.view.View(act).apply {
                            background = android.graphics.drawable.GradientDrawable().apply {
                                shape = android.graphics.drawable.GradientDrawable.OVAL
                                setColor(accent)
                            }
                        }
                        row.addView(dot, android.widget.LinearLayout.LayoutParams(dp(4f), dp(4f)).apply { marginEnd = dp(6f) })
                        row.addView(android.widget.TextView(act).apply {
                            text = line
                            setTextColor(Color.parseColor("#FFE5E7EB"))
                            textSize = 12f
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                        cardBox.addView(row, android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(3f) })
                    }
                }
                container.addView(cardBox, android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(7f); bottomMargin = dp(8f) })
            }

            // 底部紧凑操作栏（收起 + 结束，并排显示不占多余高度，单屏一次看全）
            val actionRow = android.widget.LinearLayout(act).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER
            }
            val closeBtn = android.widget.TextView(act).apply {
                text = "收起"
                gravity = android.view.Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 12f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(dp(18f), dp(6f), dp(18f), dp(6f))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(16f).toFloat()
                    setColor(Color.parseColor("#FF262930"))
                }
                setOnClickListener { onUserClose() }
            }
            actionRow.addView(closeBtn)

            if (notifId > 0) {
                val endBtn = android.widget.TextView(act).apply {
                    text = "结束"
                    gravity = android.view.Gravity.CENTER
                    setTextColor(Color.parseColor("#FF9CA3AF"))
                    textSize = 11.5f
                    setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                    setOnClickListener {
                        (act.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(notifId)
                        onUserClose()
                    }
                }
                actionRow.addView(endBtn, android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(6f) })
            }
            container.addView(actionRow)

            root.addView(
                container,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.CENTER
                )
            )
            act.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
            act.setContentView(root)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG renderNativeDetailView failed: $t")
        }
    }

    private fun decodeIcon(b64: String): Icon? {
        if (b64.isBlank()) return null
        return try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            Icon.createWithBitmap(bmp)
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveSReminderFallbackIcon(ctx: Context, cardType: String): Icon {
        val candidateNames = when (cardType) {
            "ride" -> listOf("ic_ongoing_activity_now_bar_didi", "ic_ongoing_activity_now_bar_taxi", "ongoing_icon_sa")
            "express", "pickup" -> listOf("ic_ongoing_activity_now_bar_express", "ongoing_icon_sa")
            "flight" -> listOf("ic_ongoing_activity_now_bar_flight", "ongoing_icon_sa")
            "train" -> listOf("ic_ongoing_activity_now_bar_train", "ongoing_icon_sa")
            else -> listOf("ongoing_icon_sa")
        }
        for (name in candidateNames) {
            val id = ctx.resources.getIdentifier(name, "drawable", ctx.packageName)
            if (id != 0) return Icon.createWithResource(ctx, id)
        }
        return Icon.createWithResource(ctx, ctx.applicationInfo.icon)
    }

    private fun resolveSReminderIconBg(ctx: Context, cardType: String, color: Int): Icon {
        // 使用纯透明底板，彻底去掉三星原厂 Now Bar 图标外圈多余的黄/橙杂色边环
        val bmp = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        return Icon.createWithBitmap(bmp)
    }

    /** 三星 One UI 8 Watch 原厂风格深色微渐变（低饱和、OLED 高级暗色玻璃感） */
    private fun resolveOneUiDarkGradient(cardType: String, accent: Int): Pair<Int, Int> {
        return when (cardType.lowercase()) {
            "ride", "taxi" -> Color.parseColor("#FF2B1D10") to Color.parseColor("#FF141110")
            "food" -> Color.parseColor("#FF29210E") to Color.parseColor("#FF14120E")
            "parcel", "express", "pickup" -> Color.parseColor("#FF10213B") to Color.parseColor("#FF0E121A")
            "nav" -> Color.parseColor("#FF0E291D") to Color.parseColor("#FF0D1412")
            "flight", "train" -> Color.parseColor("#FF12233F") to Color.parseColor("#FF0E131D")
            "coffee" -> Color.parseColor("#FF11281B") to Color.parseColor("#FF0E1411")
            else -> darkenColor(accent, 0.22f) to Color.parseColor("#FF121318")
        }
    }

    /**
     * 导航专属矢量方向图标绘制器：
     * 根据高德/百度/腾讯地图转向文案自动识别 掉头 / 左转 / 右转 / 靠左 / 靠右 / 环岛 / 到达 / 直行，
     * 绘制小米超级岛同款高对比度圆角白色转向箭头（翡翠绿底板）。
     */
    private fun buildNavDirectionBitmap(text: String, sizePx: Int, navMode: String = ""): android.graphics.Bitmap {
        val bmp = android.graphics.Bitmap.createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val s = sizePx.toFloat()

        val isTransit = navMode.contains("transit", ignoreCase = true) ||
            Regex("(地铁|号线|公交|换乘|下一站|下车|站后)").containsMatchIn(text)
        val bgColor = when {
            isTransit -> Color.parseColor("#FF2997FF")
            navMode.contains("bike", ignoreCase = true) -> Color.parseColor("#FF00A8E8")
            else -> Color.parseColor("#FF00B86B")
        }
        val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColor
            style = android.graphics.Paint.Style.FILL
        }
        c.drawCircle(s * 0.5f, s * 0.5f, s * 0.48f, bgPaint)

        val stroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = s * 0.10f
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        if (isTransit) {
            // 简洁地铁/公交车头矢量图标
            val rect = android.graphics.RectF(s * 0.28f, s * 0.24f, s * 0.72f, s * 0.66f)
            c.drawRoundRect(rect, s * 0.08f, s * 0.08f, stroke)
            c.drawLine(s * 0.28f, s * 0.46f, s * 0.72f, s * 0.46f, stroke)
            val dotPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = android.graphics.Paint.Style.FILL
            }
            c.drawCircle(s * 0.39f, s * 0.56f, s * 0.045f, dotPaint)
            c.drawCircle(s * 0.61f, s * 0.56f, s * 0.045f, dotPaint)
            c.drawLine(s * 0.36f, s * 0.68f, s * 0.29f, s * 0.78f, stroke)
            c.drawLine(s * 0.64f, s * 0.68f, s * 0.71f, s * 0.78f, stroke)
            return bmp
        }
        val path = android.graphics.Path()
        when {
            text.contains("掉头") || text.contains("调头") -> {
                // 向上后 180° 向左掉头箭头
                path.moveTo(s * 0.65f, s * 0.74f)
                path.lineTo(s * 0.65f, s * 0.38f)
                path.arcTo(s * 0.35f, s * 0.24f, s * 0.65f, s * 0.52f, 0f, -180f, false)
                path.lineTo(s * 0.35f, s * 0.64f)
                c.drawPath(path, stroke)
                val head = android.graphics.Path().apply {
                    moveTo(s * 0.24f, s * 0.53f)
                    lineTo(s * 0.35f, s * 0.66f)
                    lineTo(s * 0.46f, s * 0.53f)
                }
                c.drawPath(head, stroke)
            }
            text.contains("左前方") || text.contains("靠左") || text.contains("偏左") -> {
                path.moveTo(s * 0.58f, s * 0.76f)
                path.lineTo(s * 0.58f, s * 0.54f)
                path.lineTo(s * 0.34f, s * 0.30f)
                c.drawPath(path, stroke)
                val head = android.graphics.Path().apply {
                    moveTo(s * 0.34f, s * 0.47f)
                    lineTo(s * 0.34f, s * 0.30f)
                    lineTo(s * 0.51f, s * 0.30f)
                }
                c.drawPath(head, stroke)
            }
            text.contains("右前方") || text.contains("靠右") || text.contains("偏右") -> {
                path.moveTo(s * 0.42f, s * 0.76f)
                path.lineTo(s * 0.42f, s * 0.54f)
                path.lineTo(s * 0.66f, s * 0.30f)
                c.drawPath(path, stroke)
                val head = android.graphics.Path().apply {
                    moveTo(s * 0.49f, s * 0.30f)
                    lineTo(s * 0.66f, s * 0.30f)
                    lineTo(s * 0.66f, s * 0.47f)
                }
                c.drawPath(head, stroke)
            }
            text.contains("左转") || text.contains("向左") -> {
                path.moveTo(s * 0.62f, s * 0.76f)
                path.lineTo(s * 0.62f, s * 0.44f)
                path.quadTo(s * 0.62f, s * 0.36f, s * 0.54f, s * 0.36f)
                path.lineTo(s * 0.28f, s * 0.36f)
                c.drawPath(path, stroke)
                val head = android.graphics.Path().apply {
                    moveTo(s * 0.41f, s * 0.24f)
                    lineTo(s * 0.27f, s * 0.36f)
                    lineTo(s * 0.41f, s * 0.48f)
                }
                c.drawPath(head, stroke)
            }
            text.contains("右转") || text.contains("向右") -> {
                path.moveTo(s * 0.38f, s * 0.76f)
                path.lineTo(s * 0.38f, s * 0.44f)
                path.quadTo(s * 0.38f, s * 0.36f, s * 0.46f, s * 0.36f)
                path.lineTo(s * 0.72f, s * 0.36f)
                c.drawPath(path, stroke)
                val head = android.graphics.Path().apply {
                    moveTo(s * 0.59f, s * 0.24f)
                    lineTo(s * 0.73f, s * 0.36f)
                    lineTo(s * 0.59f, s * 0.48f)
                }
                c.drawPath(head, stroke)
            }
            text.contains("环岛") -> {
                c.drawCircle(s * 0.50f, s * 0.52f, s * 0.16f, stroke)
                path.moveTo(s * 0.50f, s * 0.78f)
                path.lineTo(s * 0.50f, s * 0.68f)
                path.moveTo(s * 0.62f, s * 0.40f)
                path.lineTo(s * 0.75f, s * 0.27f)
                c.drawPath(path, stroke)
                val head = android.graphics.Path().apply {
                    moveTo(s * 0.61f, s * 0.27f)
                    lineTo(s * 0.75f, s * 0.27f)
                    lineTo(s * 0.75f, s * 0.41f)
                }
                c.drawPath(head, stroke)
            }
            text.contains("到达") || text.contains("目的地") || text.contains("终点") -> {
                val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = android.graphics.Paint.Style.FILL
                }
                c.drawCircle(s * 0.50f, s * 0.42f, s * 0.17f, stroke)
                c.drawCircle(s * 0.50f, s * 0.42f, s * 0.06f, fill)
                path.moveTo(s * 0.50f, s * 0.59f)
                path.lineTo(s * 0.50f, s * 0.76f)
                c.drawPath(path, stroke)
            }
            else -> {
                // 默认直行向上箭头
                path.moveTo(s * 0.50f, s * 0.76f)
                path.lineTo(s * 0.50f, s * 0.26f)
                c.drawPath(path, stroke)
                val head = android.graphics.Path().apply {
                    moveTo(s * 0.34f, s * 0.42f)
                    lineTo(s * 0.50f, s * 0.25f)
                    lineTo(s * 0.66f, s * 0.42f)
                }
                c.drawPath(head, stroke)
            }
        }
        return bmp
    }

    private fun darkenColor(color: Int, factor: Float): Int {
        val a = Color.alpha(color)
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }
}
