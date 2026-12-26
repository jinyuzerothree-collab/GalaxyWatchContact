package dev.watchcontact.watch.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import dev.watchcontact.protocol.IslandCard
import dev.watchcontact.watch.R
import dev.watchcontact.watch.ui.ContactActivity

/**
 * 灵动岛实时进度（小米超级岛 -> 三星手表实时窗 Now Bar）与短信验证码通知管线：
 *
 * 1. 实时窗挂载（已核对 SecClockworkSysUi.apk）：
 *    - 写入官方 androidx.wear.ongoing.OngoingActivity（android.wearable.ongoingactivities.EXTENSIONS），
 *      直接进入三星 One UI 8 Watch 的 NowBarOfOngoingActivityItem（表盘底部实时窗胶囊）；
 *    - 同步附带 Android 16 推广实时更新字段（android.requestPromotedOngoing / android.shortCriticalText）与进度条；
 *    - 订单完成后自动解除 ongoing，实时窗自动收起。
 * 2. 点击动作：点开实时窗胶囊或通知，均直达 ContactActivity 的小米超级岛同款详情页（CardDetailScreen）。
 */
object WatchCardNotifier {

    private const val CHANNEL_ISLAND = "contact_super_island"
    private const val CHANNEL_SMS = "contact_sms_code"
    private const val CHANNEL_HUB = "contact_notif_hub"
    private const val NOTIF_ID_HUB = 3999

    /**
     * 平时无小米超级岛（外卖/打车等）时，在三星实时窗挂载一个紧凑的「圆形通知图标」
     * （不传 shortCriticalText / 长文案，避免被拉伸成长椭圆），点开直达手表通知列表查看手机全部通知。
     */
    fun updateCircularNotifHub(context: Context, hasActiveSuperIsland: Boolean, notifCount: Int) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (hasActiveSuperIsland || notifCount <= 0) {
            nm.cancel(NOTIF_ID_HUB)
            return
        }
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_HUB, "手机通知聚合", NotificationManager.IMPORTANCE_LOW)
        )
        val openListIntent = Intent(context, ContactActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(ContactActivity.EXTRA_OPEN_CARDS_LIST, true)
        }
        val pi = PendingIntent.getActivity(
            context,
            NOTIF_ID_HUB,
            openListIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_HUB)
            .setSmallIcon(R.drawable.ic_notif_bell)
            .setContentTitle("手机通知")
            .setContentText("共 $notifCount 条手机通知")
            .setContentIntent(pi)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        val ongoing = OngoingActivity.Builder(context, NOTIF_ID_HUB, builder)
            .setStaticIcon(R.drawable.ic_notif_bell)
            .setAnimatedIcon(R.drawable.ic_notif_bell)
            .setTouchIntent(pi)
            .build()
        ongoing.apply(context)
        nm.notify(NOTIF_ID_HUB, builder.build())
    }

    /** 清理旧版本残留在通知栏里的非超级岛常驻通知与聚合占位 */
    fun clearStaleOngoingIslands(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID_HUB)
        try {
            for (sbn in nm.activeNotifications) {
                if (sbn.id >= 3999) {
                    nm.cancel(sbn.id)
                }
            }
        } catch (_: Throwable) {}
    }

    fun notifyCard(context: Context, card: IslandCard) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val isSms = card.type == "smscode"
        val channelId = if (isSms) CHANNEL_SMS else CHANNEL_ISLAND
        nm.createNotificationChannel(
            NotificationChannel(
                channelId,
                if (isSms) "短信验证码" else "超级岛实时窗",
                NotificationManager.IMPORTANCE_HIGH
            )
        )

        val notifId = notifIdOf(card.id)
        val detailIntent = Intent(context, ContactActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(ContactActivity.EXTRA_OPEN_CARD_ID, card.id)
            putExtra(ContactActivity.EXTRA_FROM_NOTIFICATION, true)
        }
        val pi = PendingIntent.getActivity(
            context,
            notifId,
            detailIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val iconRes = iconFor(card.type)
        val brandColor = resolveAccentInt(card)
        // 超级岛焦点通知 + 快递取件码 + 短信验证码均支持挂三星生活助手原厂实时窗（验证码 90 秒后自动收起）
        val isOngoingLive = (card.fromFocus || isSms) && !card.isFinished
        val shortPillText = card.effectiveIslandSummary

        val summary = buildString {
            if (isSms && !card.code.isNullOrBlank()) {
                append("验证码 ${card.code}")
                if (card.title.isNotBlank()) append(" · ${card.title}")
            } else if (card.type == "ride") {
                val parts = buildList {
                    card.plate?.let { add(it) }
                    (card.etaText ?: card.etaMinutes?.let { "约${it}分钟" })?.let { add(it) }
                    card.driverName?.let { add(it) }
                    card.carModel?.let { add(it) }
                    card.distance?.let { add(it) }
                }
                if (parts.isNotEmpty()) append(parts.joinToString(" · "))
                else append(card.currentStepLabel.ifBlank { card.text })
            } else {
                append(card.currentStepLabel.ifBlank { card.text })
                card.etaMinutes?.let { append(" · 约${it}分钟") }
                card.plate?.let { append(" · $it") }
                card.code?.let { append(" · 码 $it") }
            }
        }

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(iconRes)
            .setContentTitle(
                if (isSms && !card.code.isNullOrBlank()) "验证码 ${card.code}"
                else if (isSms) card.title.ifBlank { "短信验证码" }
                else card.categoryLabel
            )
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                if (isSms && !card.code.isNullOrBlank()) {
                    "${card.title.ifBlank { "短信验证码" }}\n${card.text}"
                } else if (card.text.isNotBlank() && card.text != summary) "$summary\n${card.text}" else summary
            ))
            .setColor(brandColor)
            .setColorized(isOngoingLive)
            .setCategory(if (isSms) NotificationCompat.CATEGORY_MESSAGE else NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(isOngoingLive)
            .setAutoCancel(!isOngoingLive)
            .setOnlyAlertOnce(isOngoingLive)

        // 优先走三星生活助手（com.samsung.android.app.sreminder）官方白名单发送 One UI 8 Watch 原厂渐变 Now Bar 实时窗；
        // 只要 sreminder 已安装且已启用（appInfo.enabled == true），一律先静默唤醒并直接交由 sreminder 渲染新版原厂 Now Bar，
        // 绝不再因为旧版 LSPosed DEX 未返回 RESULT_OK 而误回退到旧版 OngoingActivity！
        if (isOngoingLive && isSamsungAssistantInstalled(context)) {
            val primaryInfo = when (card.type) {
                "ride" -> buildList {
                    card.plate?.let { add(it) }
                    (card.etaText ?: card.etaMinutes?.let { "约${it}分钟" })?.let { add(it) }
                }.joinToString(" · ").ifBlank { shortPillText }
                "nav" -> card.highlightText.ifBlank { card.title }.ifBlank { shortPillText }
                "parcel", "coffee" -> card.code?.let { "取件码 $it" } ?: card.currentStepLabel.ifBlank { shortPillText }
                "smscode" -> card.code?.let { "验证码 $it" } ?: shortPillText
                "call" -> card.title.ifBlank { shortPillText }
                else -> card.currentStepLabel.ifBlank { shortPillText }
            }
            val secondaryInfo = when (card.type) {
                "ride" -> buildList {
                    card.driverName?.let { add(it) }
                    card.carModel?.let { add(it) }
                    card.distance?.let { add(it) }
                }.joinToString(" · ").ifBlank { card.text }
                "smscode" -> buildList {
                    card.title.takeIf { it.isNotBlank() }?.let { add(it) }
                    card.text.takeIf { it.isNotBlank() }?.let { add(it.take(60)) }
                }.joinToString(" · ")
                "call" -> card.subTitle.ifBlank { card.text }.ifBlank { "语音通话中" }
                "nav" -> buildList {
                    card.subTitle.takeIf { it.isNotBlank() && it != primaryInfo }?.let { add(it) }
                    card.distance?.let { add("剩余 $it") }
                    (card.etaText ?: card.etaMinutes?.let { "预计${it}分钟" })?.let { add(it) }
                    if (card.text.isNotBlank() && card.text != primaryInfo) add(card.text)
                }.distinct().joinToString(" · ")
                else -> buildList {
                    card.etaMinutes?.let { add("约${it}分钟") }
                    card.subTitle.takeIf { it.isNotBlank() }?.let { add(it) }
                    if (card.text.isNotBlank()) add(card.text)
                }.joinToString(" · ")
            }
            val appCtx = context.applicationContext
            // 确保 sreminder 进程在运行；若刚唤醒，400ms 后再补发一次保证必达新版 Now Bar
            wakeSamsungAssistantProcess(appCtx)
            dispatchToSamsungAssistantNowBar(
                context = appCtx,
                op = "show",
                notifId = notifId,
                card = card,
                pillText = shortPillText,
                primaryInfo = primaryInfo,
                secondaryInfo = secondaryInfo,
                colorStart = brandColor
            )
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                dispatchToSamsungAssistantNowBar(
                    context = appCtx,
                    op = "show",
                    notifId = notifId,
                    card = card,
                    pillText = shortPillText,
                    primaryInfo = primaryInfo,
                    secondaryInfo = secondaryInfo,
                    colorStart = brandColor
                )
            }, 400L)
            // 清除本包旧版通道通知，确保只展示新版三星生活助手原厂 Now Bar
            nm.cancel(notifId)
            return
        }

        postLocalCardNotification(context, nm, notifId, card, builder, pi, iconRes, isOngoingLive, shortPillText)
    }

    private fun postLocalCardNotification(
        context: Context,
        nm: NotificationManager,
        notifId: Int,
        card: IslandCard,
        builder: NotificationCompat.Builder,
        pi: PendingIntent,
        iconRes: Int,
        isOngoingLive: Boolean,
        shortPillText: String
    ) {

        // 仅真正的超级岛焦点通知绑定点进超级岛全屏详情；普通通知/验证码不劫持点击，直接走三星原生通知页面展开阅读
        if (card.fromFocus) {
            builder.setContentIntent(pi)
        }

        // 透传手机端真彩色应用/通知大图标（仅设 largeIcon 保留真彩色，避免覆盖 smallIcon 被系统染成黑白纯白块）
        if (card.iconB64.isNotBlank()) {
            try {
                val bytes = Base64.decode(card.iconB64, Base64.DEFAULT)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) {
                    builder.setLargeIcon(bmp)
                }
            } catch (_: Throwable) {}
        }

        val pct = (card.progressFraction * 100f).toInt().coerceIn(0, 100)
        if (isOngoingLive) {
            // 三星通知栏直接展示横向进度轴（与小米手表外卖/打车通知一致）
            val visualPct = if (pct in 1..99) pct else 35
            builder.setProgress(100, visualPct, false)
        }

        // Android 16 (SDK 36) / One UI 8 Watch 推广实时窗（Live Updates）附加字段
        if (isOngoingLive) {
            val promotedExtras = Bundle().apply {
                putBoolean("android.requestPromotedOngoing", true)
                putCharSequence("android.shortCriticalText", shortPillText)
            }
            builder.addExtras(promotedExtras)

            // Wear OS 标准 OngoingActivity -> 三星 SecClockworkSysUi 实时窗（Now Bar）
            val ongoingStatus = Status.Builder()
                .addTemplate("#island#")
                .addPart("island", Status.TextPart(shortPillText))
                .build()

            val ongoingActivity = OngoingActivity.Builder(context, notifId, builder)
                .setStaticIcon(iconRes)
                .setAnimatedIcon(iconRes)
                .setTouchIntent(pi)
                .setTitle(card.categoryLabel)
                .setStatus(ongoingStatus)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .build()
            ongoingActivity.apply(context)
        }

        nm.notify(notifId, builder.build())
    }

    fun dismissCard(context: Context, cardId: String) {
        val notifId = notifIdOf(cardId)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(notifId)
        if (isSamsungAssistantInstalled(context)) {
            try {
                context.sendBroadcast(Intent("dev.watchcontact.watch.ACTION_SREMINDER_NOWBAR").apply {
                    setPackage("com.samsung.android.app.sreminder")
                    putExtra("op", "dismiss")
                    putExtra("notif_id", notifId)
                })
            } catch (_: Throwable) {}
        }
    }

    /** 直接以新版三星生活助手实况详情页样式打开卡片；若不可用返回 false 回退经典详情页 */
    fun openInSamsungNowBarUi(context: Context, card: IslandCard): Boolean {
        if (!isSamsungAssistantInstalled(context)) return false
        return try {
            val notifId = notifIdOf(card.id)
            val pill = card.code.orEmpty().ifBlank { card.title.take(10) }
            val primary = card.title.ifBlank { card.categoryLabel }
            val secondary = listOf(card.subTitle, card.text, card.brand)
                .filter { it.isNotBlank() }.distinct().joinToString(" · ")
            val accent = try {
                if (card.accentColor.isNotBlank()) Color.parseColor(card.accentColor) else 0xFF3B82F6.toInt()
            } catch (_: Throwable) { 0xFF3B82F6.toInt() }
            dispatchToSamsungAssistantNowBar(context, "show", notifId, card, pill, primary, secondary, accent)
            val launch = context.packageManager.getLaunchIntentForPackage("com.samsung.android.app.sreminder")
                ?: return false
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            launch.putExtra("sreminder_nowbar_notif_id", notifId)
            launch.putExtra("sreminder_nowbar_type", card.type)
            launch.putExtra("sreminder_nowbar_nav_mode", card.brand)
            launch.putExtra("sreminder_nowbar_pill", pill)
            launch.putExtra("sreminder_nowbar_primary", primary)
            launch.putExtra("sreminder_nowbar_secondary", secondary)
            launch.putExtra("sreminder_nowbar_color", accent)
            if (card.iconB64.isNotBlank()) launch.putExtra("sreminder_nowbar_icon_b64", card.iconB64)
            context.startActivity(launch)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun wakeSamsungAssistantProcess(context: Context) {
        try {
            context.sendBroadcast(
                Intent("com.samsung.android.app.sreminder.wearable.SYNC_DATA").apply {
                    setClassName(
                        "com.samsung.android.app.sreminder",
                        "com.samsung.android.app.sreminder.sync_data.SyncBroadcastReceiver"
                    )
                }
            )
        } catch (_: Throwable) {}
        try {
            context.sendBroadcast(
                Intent("com.samsung.android.app.sreminder.wearable.action.INSTANT_CHECKER").apply {
                    setClassName(
                        "com.samsung.android.app.sreminder",
                        "com.samsung.android.app.sreminder.message.instant.InstantConnectReceiver"
                    )
                }
            )
        } catch (_: Throwable) {}
    }

    private fun isSamsungAssistantInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getApplicationInfo("com.samsung.android.app.sreminder", 0).enabled
        } catch (_: Throwable) {
            false
        }
    }

    private fun dispatchToSamsungAssistantNowBar(
        context: Context,
        op: String,
        notifId: Int,
        card: IslandCard,
        pillText: String,
        primaryInfo: String,
        secondaryInfo: String,
        colorStart: Int,
        onResult: ((Boolean) -> Unit)? = null
    ) {
        try {
            val intent = Intent("dev.watchcontact.watch.ACTION_SREMINDER_NOWBAR").apply {
                setPackage("com.samsung.android.app.sreminder")
                putExtra("op", op)
                putExtra("notif_id", notifId)
                putExtra("card_id", card.id)
                putExtra("card_type", card.type)
                putExtra("nav_mode", card.brand)
                putExtra("pill_text", pillText)
                putExtra("primary_info", primaryInfo)
                putExtra("secondary_info", secondaryInfo)
                putExtra("color_start", colorStart)
                putExtra("icon_b64", card.iconB64)
            }
            if (onResult != null) {
                context.sendOrderedBroadcast(
                    intent,
                    null,
                    object : android.content.BroadcastReceiver() {
                        override fun onReceive(c: Context?, i: Intent?) {
                            onResult(resultCode == android.app.Activity.RESULT_OK)
                        }
                    },
                    null,
                    android.app.Activity.RESULT_CANCELED,
                    null,
                    null
                )
            } else {
                context.sendBroadcast(intent)
            }
        } catch (_: Throwable) {
            onResult?.invoke(false)
        }
    }

    private fun notifIdOf(cardId: String): Int = 4000 + (cardId.hashCode() and 0x7FFF)

    private fun iconFor(type: String): Int = when (type) {
        "food" -> R.drawable.ic_island_food
        "ride", "nav" -> R.drawable.ic_island_ride
        "parcel" -> R.drawable.ic_island_parcel
        "coffee" -> R.drawable.ic_island_coffee
        "smscode" -> R.drawable.ic_island_code
        else -> R.drawable.ic_notif_bell
    }

    fun resolveAccentInt(card: IslandCard): Int {
        if (card.accentColor.isNotBlank()) {
            try {
                return Color.parseColor(card.accentColor)
            } catch (_: Throwable) {}
        }
        return when (card.brand.lowercase()) {
            "meituan" -> 0xFFFFC300.toInt()
            "eleme" -> 0xFF0095FF.toInt()
            "didi" -> 0xFFFF7700.toInt()
            "amap" -> 0xFF2A7CFF.toInt()
            "cainiao" -> 0xFF1677FF.toInt()
            "fengchao" -> 0xFFFF6A00.toInt()
            "sf" -> 0xFFE53935.toInt()
            "luckin" -> 0xFF2B5BFF.toInt()
            "starbucks" -> 0xFF00A862.toInt()
            "chagee" -> 0xFFE03A2D.toInt()
            else -> when (card.type) {
                "food" -> 0xFFFFC300.toInt()
                "ride" -> 0xFFFF7700.toInt()
                "parcel" -> 0xFF1677FF.toInt()
                "coffee" -> 0xFF34C759.toInt()
                "smscode" -> 0xFF4E8EFF.toInt()
                else -> 0xFF4E8EFF.toInt()
            }
        }
    }
}
