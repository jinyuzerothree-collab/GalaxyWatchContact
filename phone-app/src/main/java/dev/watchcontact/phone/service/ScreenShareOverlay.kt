package dev.watchcontact.phone.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 屏幕共享系统级白弹窗（TYPE_APPLICATION_OVERLAY，非独立 Activity）：
 * 视觉复刻 Apple Watch / 小米生态互联在线投屏白色弹窗（圆角白底 + 圆形手表外框 + 实时画面 + 蓝牙设备名 + 关闭钮）。
 */
object ScreenShareOverlay {

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var rootView: View? = null
    private var titleView: TextView? = null
    private var previewView: ImageView? = null
    private var lastBitmap: Bitmap? = null
    @Volatile private var dismissedUntilMs: Long = 0L

    fun showOrUpdate(context: Context, watchName: String, base64Jpeg: String) {
        if (System.currentTimeMillis() < dismissedUntilMs) return
        val bytes = try { Base64.decode(base64Jpeg, Base64.DEFAULT) } catch (_: Throwable) { return }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
        val appCtx = context.applicationContext
        main.post {
            if (!Settings.canDrawOverlays(appCtx)) {
                bmp.recycle()
                return@post
            }
            ensureOverlay(appCtx)
            titleView?.text = watchName
            val prev = lastBitmap
            lastBitmap = bmp
            previewView?.setImageBitmap(bmp)
            if (prev != null && !prev.isRecycled) prev.recycle()
        }
    }

    fun dismiss(context: Context, notifyWatch: Boolean = false) {
        if (notifyWatch) {
            dismissedUntilMs = System.currentTimeMillis() + 6_000L
            PhoneLinkHub.sendScreenShareStop()
        }
        main.post {
            rootView?.let { v ->
                try { wm?.removeViewImmediate(v) } catch (_: Throwable) {}
            }
            rootView = null
            titleView = null
            previewView = null
            lastBitmap?.let { if (!it.isRecycled) it.recycle() }
            lastBitmap = null
        }
    }

    private fun ensureOverlay(ctx: Context) {
        if (rootView != null) return
        val density = ctx.resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = manager

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            minimumHeight = dp(380)
            setPadding(dp(22), dp(22), dp(22), dp(22))
            elevation = dp(18).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(30).toFloat()
            }
        }

        // 顶部栏：手表名 + 小米风格右上角圆形关闭按钮
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val title = TextView(ctx).apply {
            text = "Galaxy Watch 7"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(20, 24, 31))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(ctx).apply {
            text = "×"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(80, 86, 98))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(236, 239, 244))
            }
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            setOnClickListener { dismiss(ctx, notifyWatch = true) }
        }
        header.addView(title)
        header.addView(closeBtn)

        // 严格 1:1 正圆表壳外框（修复椭圆比例失真）
        val screenW = ctx.resources.displayMetrics.widthPixels
        val cardWidth = (screenW - dp(24)).coerceAtLeast(dp(320))
        val watchFrameSize = (cardWidth - dp(40)).coerceIn(dp(268), dp(336))
        val bezel = FrameLayout(ctx).apply {
            val lp = LinearLayout.LayoutParams(watchFrameSize, watchFrameSize)
            lp.topMargin = dp(12)
            lp.bottomMargin = dp(10)
            layoutParams = lp
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(18, 20, 24))
                setStroke(dp(3), Color.rgb(72, 76, 84))
            }
        }
        val img = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                watchFrameSize - dp(12),
                watchFrameSize - dp(12),
                Gravity.CENTER
            )
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val side = minOf(view.width, view.height)
                    val l = (view.width - side) / 2
                    val t = (view.height - side) / 2
                    outline.setOval(l, t, l + side, t + side)
                }
            }
            clipToOutline = true
        }
        bezel.addView(img)

        val hint = TextView(ctx).apply {
            text = "手表高清画面同步中 · 点右上角关闭同步停推"
            textSize = 12f
            setTextColor(Color.rgb(120, 126, 138))
        }

        card.addView(header)
        card.addView(bezel)
        card.addView(hint)

        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(28)
        }

        manager.addView(card, params)
        rootView = card
        titleView = title
        previewView = img
    }
}
