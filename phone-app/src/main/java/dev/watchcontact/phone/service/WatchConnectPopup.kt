package dev.watchcontact.phone.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/**
 * 小米 HyperOS 3 原生设备连接弹窗：
 * 1. 首选直出小米 15 原生 HyperOS 3 超级岛连接通知（1:1 复刻 com.xiaomi.bluetooth MiuiBluetoothNotification.buildNotificationExtraForOS3 的 miui.focus.param + miui.focus.pics 协议），由 MiuiSystemUI 原生渲染；
 * 2. 同步提供小米 MiuiX 风格的原生底部快连卡片（右上角关闭按钮、居中手表图示、电量条、设置/完成双胶囊按钮）。
 */
object WatchConnectPopup {

    private var unlockPillView: View? = null
    private var unlockHideRunnable: Runnable? = null

    /** 顶部居中挖孔屏灵动岛解锁胶囊（精准贴合小米 15 状态栏挖孔高度 ~25dp，绝不遮挡状态栏） */
    private fun showUnlockCapsuleOverlay(ctx: Context, watchName: String) {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        dismissUnlockCapsule(ctx)

        val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt() }
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(3f), dp(12f), dp(3f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14f).toFloat()
                setColor(Color.parseColor("#FF000000"))
                setStroke(dp(0.5f), Color.parseColor("#24FFFFFF"))
            }
            elevation = dp(4f).toFloat()
        }

        val iconView = android.widget.ImageView(ctx).apply {
            setImageResource(dev.watchcontact.phone.R.drawable.ic_galaxy_watch7_hero)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        pill.addView(iconView, LinearLayout.LayoutParams(dp(15f), dp(15f)).apply { marginEnd = dp(6f) })

        val badgeTv = TextView(ctx).apply {
            text = "手表已解锁"
            setTextColor(Color.parseColor("#FF4ADE80"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        pill.addView(badgeTv)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            dp(25f),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(6f)
        }

        pill.scaleX = 0.55f
        pill.scaleY = 0.7f
        pill.alpha = 0f
        try {
            wm.addView(pill, lp)
            unlockPillView = pill
            pill.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(260L)
                .setInterpolator(OvershootInterpolator(1.1f))
                .start()
            val hide = Runnable {
                pill.animate()
                    .scaleX(0.55f)
                    .scaleY(0.7f)
                    .alpha(0f)
                    .setDuration(200L)
                    .setInterpolator(DecelerateInterpolator())
                    .setListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            dismissUnlockCapsule(ctx)
                        }
                    })
                    .start()
            }
            unlockHideRunnable = hide
            mainHandler.postDelayed(hide, 2600L)
        } catch (_: Throwable) {}
    }

    private fun dismissUnlockCapsule(ctx: Context) {
        unlockHideRunnable?.let { mainHandler.removeCallbacks(it) }
        unlockHideRunnable = null
        val v = unlockPillView ?: return
        unlockPillView = null
        try {
            (ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.removeView(v)
        } catch (_: Throwable) {}
    }

    private const val ISLAND_CHANNEL_ID = "watch_connect_hyperos_island"
    private const val ISLAND_NOTIF_ID = 49102
    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootView: View? = null
    private var hideRunnable: Runnable? = null

    fun show(context: Context, watchName: String, battery: Int) {
        val appCtx = context.applicationContext
        val resolvedName = watchName.ifBlank { "Galaxy Watch 7" }
        // 1. 优先触发小米 15 HyperOS 3 原生系统超级岛连接弹窗（miui.focus.param）
        postNativeHyperOsIsland(appCtx, resolvedName, battery)
        // 2. 同步弹出 1:1 小米 MiuiX 底部快连弹窗（若已授悬浮窗权限）
        if (Settings.canDrawOverlays(appCtx)) {
            mainHandler.post { showOnMain(appCtx, resolvedName, battery) }
        }
    }

    /**
     * 手表靠近解锁手机成功时，借壳系统白名单 com.xiaomi.bluetooth 发送 100% 原生 HyperOS 3 超级岛。
     */
    fun showUnlockIsland(context: Context, watchName: String) {
        val ctx = context.applicationContext
        val resolvedName = watchName.ifBlank { "Galaxy Watch 7" }
        dismissUnlockCapsule(ctx)
        dispatchViaXiaomiBluetoothIsland(
            ctx = ctx,
            kind = "unlock",
            watchName = resolvedName,
            rightText = "已解锁",
            smallTitle = "手表已解锁",
            contentText = "已通过 $resolvedName 靠近解锁",
            timeoutSec = 3
        )
    }

    /**
     * 参照 1812z/OppoPods 实锤机制：通过 com.xiaomi.bluetooth 白名单宿主发送原生 HyperOS 3 超级岛，
     * 解决第三方应用直发 miui.focus.param 被 HyperOS 3 SystemUI 静默吞掉的问题。
     */
    private fun postNativeHyperOsIsland(ctx: Context, watchName: String, battery: Int) {
        val hasBat = battery in 0..100
        val rightText = if (hasBat) "$battery%" else "已连接"
        val smallTitle = if (hasBat) "已连接 $battery%" else "已连接"
        val contentText = if (hasBat) "$watchName · 电量 $battery%" else "$watchName · 已连接"
        dispatchViaXiaomiBluetoothIsland(
            ctx = ctx,
            kind = "connect",
            watchName = watchName,
            rightText = rightText,
            smallTitle = smallTitle,
            contentText = contentText,
            timeoutSec = 4
        )
    }

    private fun dispatchViaXiaomiBluetoothIsland(
        ctx: Context,
        kind: String,
        watchName: String,
        rightText: String,
        smallTitle: String,
        contentText: String,
        timeoutSec: Int
    ) {
        try {
            val iconB64 = try {
                val bmp = loadRealWatchIconBitmap(ctx, 96)
                val baos = java.io.ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 90, baos)
                android.util.Base64.encodeToString(baos.toByteArray(), android.util.Base64.NO_WRAP)
            } catch (_: Throwable) { "" }

            ctx.sendBroadcast(
                Intent(dev.watchcontact.phone.hook.MiLinkWatchHook.ACTION_POST_HYPEROS_ISLAND).apply {
                    setPackage("com.xiaomi.bluetooth")
                    putExtra("kind", kind)
                    putExtra("watch_name", watchName)
                    putExtra("right_text", rightText)
                    putExtra("small_title", smallTitle)
                    putExtra("content_text", contentText)
                    putExtra("timeout_sec", timeoutSec)
                    if (iconB64.isNotBlank()) putExtra("icon_b64", iconB64)
                }
            )
        } catch (_: Throwable) {}
    }

    private fun loadRealWatchIconBitmap(ctx: Context, size: Int): Bitmap {
        try {
            val raw = android.graphics.BitmapFactory.decodeResource(
                ctx.resources,
                dev.watchcontact.phone.R.drawable.ic_galaxy_watch7_hero
            )
            if (raw != null) {
                val scaled = Bitmap.createScaledBitmap(raw, size, size, true)
                if (scaled !== raw) raw.recycle()
                return scaled
            }
        } catch (_: Throwable) {}
        return renderWatchGlyphBitmap(100)
    }

    private fun renderWatchGlyphBitmap(battery: Int): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val cx = size / 2f
        val cy = size / 2f
        // 表带
        p.color = Color.parseColor("#3B4252")
        c.drawRoundRect(RectF(cx - 14f, 6f, cx + 14f, size - 6f), 8f, 8f, p)
        // 表壳
        p.color = Color.parseColor("#111827")
        c.drawCircle(cx, cy, 30f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 5f
        p.color = if (battery in 0..20) Color.parseColor("#EF4444") else Color.parseColor("#22C55E")
        val sweep = if (battery in 0..100) battery * 3.6f else 360f
        c.drawArc(RectF(cx - 24f, cy - 24f, cx + 24f, cy + 24f), -90f, sweep, false, p)
        // 表盘中心指针
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        c.drawCircle(cx, cy, 4f, p)
        return bmp
    }

    private fun showOnMain(ctx: Context, watchName: String, battery: Int) {
        dismissNow(ctx)
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val dp = ctx.resources.displayMetrics.density
        val isDark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        val cardBg = if (isDark) Color.parseColor("#F21C222B") else Color.parseColor("#F5FFFFFF")
        val titleColor = if (isDark) Color.parseColor("#F5F7FA") else Color.parseColor("#111827")
        val subColor = if (isDark) Color.parseColor("#9AA4B2") else Color.parseColor("#6B7280")
        val strokeColor = if (isDark) Color.parseColor("#2AFFFFFF") else Color.parseColor("#18000000")

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            minimumHeight = (352 * dp).toInt()
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = 30 * dp
                setStroke((1 * dp).toInt(), strokeColor)
            }
            elevation = 18 * dp
            setOnClickListener { dismissAnimated(ctx) }
        }

        // 顶部栏（严格对齐小米 HyperOS 3 MiuiX 设备快连弹窗：左上角标题 + 右上角圆形 × 关闭按钮）
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(ctx).apply {
            text = watchName
            setTextColor(titleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            paint.isFakeBoldText = true
            gravity = Gravity.START
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(TextView(ctx).apply {
            text = "×"
            setTextColor(subColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isDark) Color.parseColor("#22FFFFFF") else Color.parseColor("#12000000"))
            }
            setOnClickListener { dismissAnimated(ctx) }
        }, LinearLayout.LayoutParams((30 * dp).toInt(), (30 * dp).toInt()))
        card.addView(headerRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = (4 * dp).toInt()
        })

        card.addView(TextView(ctx).apply {
            text = "已连接"
            setTextColor(subColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.START
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = (14 * dp).toInt()
        })

        // 中央三星官方 Galaxy Watch 7 真机渲染图（提取自 com.samsung.wearable.watch7plugin）
        val watchImg = android.widget.ImageView(ctx).apply {
            setImageResource(dev.watchcontact.phone.R.drawable.ic_galaxy_watch7_hero)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        card.addView(
            watchImg,
            LinearLayout.LayoutParams((164 * dp).toInt(), (164 * dp).toInt()).apply {
                topMargin = (6 * dp).toInt()
                bottomMargin = (6 * dp).toInt()
            }
        )

        // 电量文案
        card.addView(TextView(ctx).apply {
            text = if (battery in 0..100) "电量 $battery%" else "蓝牙已连接"
            setTextColor(if (battery in 0..20) Color.parseColor("#EF4444") else Color.parseColor("#16A34A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = (8 * dp).toInt()
            bottomMargin = (24 * dp).toInt()
        })

        // 底部小米 HyperOS 双胶囊按钮（更多设置 / 完成）
        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val settingsBtn = TextView(ctx).apply {
            text = "更多设置"
            setTextColor(titleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(if (isDark) Color.parseColor("#24FFFFFF") else Color.parseColor("#10000000"))
                cornerRadius = 24 * dp
            }
            setOnClickListener {
                dismissAnimated(ctx)
                try {
                    ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Throwable) {}
            }
        }
        val doneBtn = TextView(ctx).apply {
            text = "完成"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D84FF"))
                cornerRadius = 24 * dp
            }
            setOnClickListener { dismissAnimated(ctx) }
        }
        btnRow.addView(settingsBtn, LinearLayout.LayoutParams(0, (44 * dp).toInt(), 1f).apply {
            marginEnd = (10 * dp).toInt()
        })
        btnRow.addView(doneBtn, LinearLayout.LayoutParams(0, (44 * dp).toInt(), 1f))
        card.addView(btnRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val container = FrameLayout(ctx).apply {
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), (24 * dp).toInt())
            addView(
                card,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                )
            )
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }

        try {
            card.alpha = 0f
            card.scaleX = 0.94f
            card.scaleY = 0.94f
            card.translationY = 180 * dp
            wm.addView(container, lp)
            rootView = container
            // 等首帧测量完成后在硬件图层执行 120fps 丝滑上滑弹出动画
            card.post {
                card.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                card.animate()
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(360L)
                    .setInterpolator(android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f))
                    .withEndAction {
                        try { card.setLayerType(View.LAYER_TYPE_NONE, null) } catch (_: Throwable) {}
                    }
                    .start()
            }

            val r = Runnable { dismissAnimated(ctx) }
            hideRunnable = r
            mainHandler.postDelayed(r, 4200L)
        } catch (_: Throwable) {
            rootView = null
        }
    }

    private fun dismissAnimated(ctx: Context) {
        hideRunnable?.let { mainHandler.removeCallbacks(it) }
        hideRunnable = null
        val v = rootView ?: return
        val card = (v as? FrameLayout)?.getChildAt(0) ?: run { dismissNow(ctx); return }
        val dp = ctx.resources.displayMetrics.density
        card.animate()
            .translationY(240 * dp)
            .alpha(0f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    dismissNow(ctx)
                }
            })
            .start()
    }

    private fun dismissNow(ctx: Context) {
        hideRunnable?.let { mainHandler.removeCallbacks(it) }
        hideRunnable = null
        val v = rootView ?: return
        rootView = null
        try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.removeViewImmediate(v)
        } catch (_: Throwable) {}
    }

    private class WatchBadgeCanvasView(
        context: Context,
        private val battery: Int,
        private val isDark: Boolean
    ) : View(context) {

        private val strapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.parseColor("#334155") else Color.parseColor("#CBD5E1")
            style = Paint.Style.FILL
        }
        private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isDark) Color.parseColor("#0F172A") else Color.parseColor("#1E293B")
            style = Paint.Style.FILL
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#33FFFFFF")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (battery in 0..20) Color.parseColor("#EF4444") else Color.parseColor("#22C55E")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f

            // 表带
            val strapW = w * 0.34f
            canvas.drawRoundRect(
                RectF(cx - strapW / 2f, h * 0.02f, cx + strapW / 2f, h * 0.98f),
                w * 0.12f, w * 0.12f, strapPaint
            )
            // 表壳圆盘
            val bodyR = minOf(w, h) * 0.38f
            canvas.drawCircle(cx, cy, bodyR, bezelPaint)

            // 电量圆环
            val stroke = bodyR * 0.14f
            trackPaint.strokeWidth = stroke
            ringPaint.strokeWidth = stroke
            val arcR = bodyR - stroke * 1.4f
            val arcRect = RectF(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
            canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
            val pct = if (battery in 0..100) battery / 100f else 0.78f
            canvas.drawArc(arcRect, -90f, 360f * pct, false, ringPaint)

            // 表盘中央文字
            textPaint.textSize = bodyR * 0.46f
            val label = if (battery in 0..100) "$battery%" else "W7"
            val fm = textPaint.fontMetrics
            canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, textPaint)
        }
    }
}
