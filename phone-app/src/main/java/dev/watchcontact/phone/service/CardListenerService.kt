package dev.watchcontact.phone.service

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import dev.watchcontact.protocol.IslandCard
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 手机通知监听器：抓灵动岛/生活助手卡片与任意短信 App 验证码，
 * 提取手机端真彩色应用/通知图标经 RFCOMM 推送至三星手表，并实时同步通知移除事件。
 */
class CardListenerService : NotificationListenerService() {

    private var cachedDefaultSmsPkg: String? = null
    private val pkgIconCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val activeFocusIds = ConcurrentHashMap<String, String>() // sbn.key -> card.id
    private val recentCodeSentAt = ConcurrentHashMap<String, Long>() // 去重：60s 内同一验证码/取件码只推一次

    private fun shouldEmitCode(codeKey: String): Boolean {
        val now = System.currentTimeMillis()
        val prev = recentCodeSentAt[codeKey] ?: 0L
        if (now - prev < 60_000L) return false
        recentCodeSentAt[codeKey] = now
        if (recentCodeSentAt.size > 64) {
            recentCodeSentAt.entries.removeIf { now - it.value > 120_000L }
        }
        return true
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        val pkg = n.packageName ?: return
        if (pkg == packageName) return
        val notif = n.notification ?: return
        // 跳过系统自动折叠的群组摘要通知（例如 "你有一条新消息 GroupSummary"）
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val extras = notif.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val text = bigText.ifBlank { extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty() }
        if (title.isBlank() && text.isBlank()) return

        // 微信 / 腾讯会议 / QQ 等 VoIP 语音通话：提取真实联系人/会议名同步手表，替换蓝牙 HFP 虚拟号 "10000"
        if (pkg in VOIP_CALL_PKGS && isVoipCallNotification(notif, title, text)) {
            val realCaller = resolveVoipCallerName(pkg, title, text)
            if (realCaller.isNotBlank()) {
                PhoneLinkHub.sendSystemSync(
                    "voip_caller",
                    org.json.JSONObject().apply {
                        put("name", realCaller)
                        put("pkg", pkg)
                        put("ts", System.currentTimeMillis())
                    }
                )
            }
        }

        if (isSmsApp(pkg)) {
            // 优先识别快递取件码短信 -> 推手表实时窗；非取件码再按验证码提取（均做 60s 防重复推送）
            SmsCodeConverter.parseParcelSms(title, text, n.postTime, pkg)?.let { parcelCard ->
                if (!shouldEmitCode("parcel_${parcelCard.code}")) return
                val iconB64 = extractColorAppIconB64(pkg, notif)
                PhoneLinkHub.sendCard(if (iconB64.isNotBlank()) parcelCard.copy(iconB64 = iconB64) else parcelCard)
                return
            }
            SmsCodeConverter.parse(title, text, n.postTime)?.let { card ->
                if (!shouldEmitCode("otp_${card.code}")) return
                val iconB64 = extractColorAppIconB64(pkg, notif)
                PhoneLinkHub.sendCard(if (iconB64.isNotBlank()) card.copy(iconB64 = iconB64) else card)
            }
            return
        }

        // 高德 / 百度 / 腾讯地图实时导航直通管线（无论是否上小米超级岛，只要开启导航立即同步手表实时窗）
        if (pkg in NAV_MAP_PKGS && PhoneStateProvider.isFeatureEnabled(this, PhoneStateProvider.KEY_SUPER_ISLAND, true)) {
            parseMapNavigationCard(pkg, notif, title, text, extras, n.postTime)?.let { navCard ->
                activeFocusIds[n.key] = navCard.id
                PhoneLinkHub.sendCard(navCard)
                return
            }
        }

        // 菜鸟/丰巢/顺丰/电商 App 普通通知直提取件码（补齐小米原生超级岛不覆盖的快递取件码）
        if (PhoneStateProvider.isFeatureEnabled(this, PhoneStateProvider.KEY_SUPER_ISLAND, true) &&
            !isExcludedChatOrGamePkg(pkg) &&
            (title.contains("取件码") || text.contains("取件码") || title.contains("提货码") || text.contains("提货码") || title.contains("取货码") || text.contains("取货码"))
        ) {
            SmsCodeConverter.parseParcelSms(title, text, n.postTime, pkg)?.let { parcelCard ->
                if (!shouldEmitCode("parcel_${parcelCard.code}")) return
                val iconB64 = extractColorAppIconB64(pkg, notif)
                activeFocusIds[n.key] = parcelCard.id
                PhoneLinkHub.sendCard(if (iconB64.isNotBlank()) parcelCard.copy(iconB64 = iconB64) else parcelCard)
                return
            }
        }

        if (PhoneStateProvider.isFeatureEnabled(this, PhoneStateProvider.KEY_SUPER_ISLAND, true) &&
            MiuiFocusParser.isFocusNotification(extras) &&
            !isExcludedChatOrGamePkg(pkg)
        ) {
            val iconB64 = extractColorAppIconB64(pkg, notif)
            MiuiFocusParser.parse(pkg, title, text, extras, n.postTime, iconB64)?.let { card ->
                if (isTrueLiveIsland(card) && !isMarketingSpam(card)) {
                    activeFocusIds[n.key] = card.id
                    PhoneLinkHub.sendCard(card)
                    return
                }
            }
        }

        // 外卖 / 饮品 / 打车应用直通兜底（适配 HyperOS 4 实时通知或未带 miui.focus.param 的订单进度通知）
        if (PhoneStateProvider.isFeatureEnabled(this, PhoneStateProvider.KEY_SUPER_ISLAND, true) &&
            pkg in LIVE_DELIVERY_RIDE_PKGS
        ) {
            parseDirectDeliveryOrRideCard(pkg, notif, title, text, n.postTime)?.let { liveCard ->
                activeFocusIds[n.key] = liveCard.id
                PhoneLinkHub.sendCard(liveCard)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        val cardId = activeFocusIds.remove(key) ?: return
        // 手机端焦点通知划掉/结束时，立即通知手表收起实时窗并移除该实时动态
        PhoneLinkHub.sendCard(
            IslandCard(
                id = cardId,
                type = "other",
                pkg = sbn.packageName.orEmpty(),
                title = "",
                text = "",
                fromFocus = true,
                removed = true
            )
        )
    }

    /**
     * 高德/百度/腾讯地图全模式实时导航解析（驾车 / 骑行 / 步行 / 公共交通地铁公交）：
     * - 兼容小米超级岛焦点通知与普通持续导航通知（ROUTE_CHANNEL_ID / mc_transit / CATEGORY_NAVIGATION）；
     * - 公共交通自动提取：当前线路（如地铁2号线 / 326路）、下一站、几站/多久下车、换乘几号线；
     * - 驾车/骑行/步行自动提取：转向动作、距离、目标道路、剩余里程与预计到达时间。
     */
    private fun parseMapNavigationCard(
        pkg: String,
        notif: Notification,
        title: String,
        text: String,
        extras: android.os.Bundle,
        postTime: Long
    ): IslandCard? {
        val chId = try { notif.channelId.orEmpty().lowercase() } catch (_: Throwable) { "" }
        val isOngoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val isFocus = MiuiFocusParser.isFocusNotification(extras)
        val isNavCategory = notif.category == Notification.CATEGORY_NAVIGATION
        val isNavChannel = chId.contains("route") || chId.contains("nav") || chId.contains("transit")
        if (!isOngoing && !isFocus && !isNavCategory && !isNavChannel) return null

        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val focusCard = if (isFocus) MiuiFocusParser.parse(pkg, title, text, extras, postTime, "") else null
        val combined = listOfNotNull(
            title, text, subText,
            focusCard?.title, focusCard?.highlightText, focusCard?.subTitle, focusCard?.text
        ).filter { it.isNotBlank() }.distinct().joinToString(" ")

        // 排除高德打车（走 ride 管线）与营销广告通知
        if (combined.contains("高德打车") || combined.contains("师傅") || combined.contains("快车") ||
            WeChatProgressParser.extractPlate(combined) != null
        ) {
            return null
        }
        if (!isOngoing && !isNavCategory && MARKETING_KEYWORDS.any { combined.contains(it) }) return null

        val hasOnboardTransitCue = Regex("(下一站|还有\\s*\\d+\\s*站|剩余\\s*\\d+\\s*站|站后下车|即将到达|正在乘坐)").containsMatchIn(combined)
        val hasWalkLegCue = Regex("(步行\\s*\\d+|出站步行|站内步行|步行前往|步行约|徒步)").containsMatchIn(combined)
        val isTransit = (!hasWalkLegCue || hasOnboardTransitCue) && (
            chId.contains("transit") ||
                Regex("(地铁|号线|公交|换乘|下一站|下车|上车|站后|轨道|轻轨|BRT|\\d{1,3}路)").containsMatchIn(combined)
            )
        val isBike = !isTransit && Regex("(骑行|自行车|电动车|电瓶车)").containsMatchIn(combined)
        val isWalk = !isTransit && !isBike && (hasWalkLegCue || Regex("(步行|徒步|走路)").containsMatchIn(combined))
        val navMode = when {
            isTransit -> "transit"
            isBike -> "bike"
            isWalk -> "walk"
            else -> "drive"
        }

        val eta = WeChatProgressParser.extractMinutes(combined)
        val dist = Regex("(\\d+(?:\\.\\d+)?\\s*(?:公里|千米|km|米|m))", RegexOption.IGNORE_CASE)
            .find(combined)?.groupValues?.get(1)?.replace(" ", "")

        if (isTransit) {
            val lineName = Regex("((?:地铁|轨道交通)?\\d+号线|[A-Za-z]?\\d{1,3}路(?:公交)?|BRT\\d*|[\\u4e00-\\u9fa5]{1,4}线)")
                .find(combined)?.groupValues?.get(1).orEmpty()
            val nextStop = Regex("(?:下一站|即将到达|到达)[：:\\s]*([\\u4e00-\\u9fa5A-Za-z0-9]{2,12}站?)")
                .find(combined)?.groupValues?.get(1).orEmpty()
            val remainStops = Regex("(?:还有|剩余|经过)?\\s*(\\d{1,2})\\s*站(?:后?下车|到达|换乘)?")
                .find(combined)?.groupValues?.get(1).orEmpty()
            val exitStop = Regex("(?:在|于|至)?([\\u4e00-\\u9fa5A-Za-z0-9]{2,12}站?)(?:下车|换乘)")
                .find(combined)?.groupValues?.get(1).orEmpty()
            val transferLine = Regex("(?:换乘|转乘)[：:\\s]*((?:地铁)?\\d+号线|[A-Za-z]?\\d{1,3}路|[\\u4e00-\\u9fa5]{1,4}线)")
                .find(combined)?.groupValues?.get(1).orEmpty()

            val pill = buildString {
                if (lineName.isNotBlank()) append(lineName.replace("地铁", ""))
                if (remainStops.isNotBlank()) {
                    if (isNotEmpty()) append("·")
                    append("${remainStops}站下")
                } else if (nextStop.isNotBlank()) {
                    if (isNotEmpty()) append("·")
                    append(nextStop.take(5))
                } else if (eta != null) {
                    if (isNotEmpty()) append("·")
                    append("${eta}分")
                }
            }.ifBlank { title.take(10).ifBlank { "公交导航" } }

            val primaryLine = buildString {
                if (nextStop.isNotBlank()) append("下一站 $nextStop")
                else if (title.isNotBlank()) append(title)
                else append(lineName.ifBlank { "公共交通导航" })
            }
            val secondaryParts = buildList {
                if (lineName.isNotBlank()) add("当前 $lineName")
                if (remainStops.isNotBlank() && exitStop.isNotBlank()) add("${remainStops}站后 $exitStop 下车")
                else if (remainStops.isNotBlank()) add("还有 ${remainStops} 站下车")
                else if (exitStop.isNotBlank()) add("$exitStop 下车")
                if (eta != null) add("约${eta}分钟")
                if (transferLine.isNotBlank()) add("换乘 $transferLine")
                if (isEmpty() && text.isNotBlank()) add(text)
            }
            return IslandCard(
                id = "nav_live_$pkg",
                type = "nav",
                pkg = pkg,
                title = primaryLine,
                text = secondaryParts.joinToString(" · "),
                brand = "amap_transit",
                accentColor = "#2997FF",
                highlightText = primaryLine,
                subTitle = lineName.ifBlank { "公共交通" },
                islandSummary = pill,
                etaMinutes = eta,
                distance = dist,
                fromFocus = true,
                timestamp = postTime
            )
        }

        // 驾车 / 骑行 / 步行实时转向导航
        val turnAction = Regex("(掉头|调头|左前方|右前方|靠左|靠右|左转|右转|环岛|到达目的地|直行)")
            .find(combined)?.groupValues?.get(1).orEmpty()
        val pill = buildString {
            if (!dist.isNullOrBlank()) append(dist.replace("公里", "km").replace("米", "m"))
            if (turnAction.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append(turnAction)
            }
        }.ifBlank { focusCard?.islandSummary?.ifBlank { title.take(10) } ?: "导航中" }

        val primary = focusCard?.highlightText?.ifBlank { title } ?: title.ifBlank { pill }
        val roadOrDetail = listOfNotNull(
            text.takeIf { it.isNotBlank() && it != primary },
            subText.takeIf { it.isNotBlank() && it != primary }
        ).distinct().joinToString(" · ")

        return IslandCard(
            id = "nav_live_$pkg",
            type = "nav",
            pkg = pkg,
            title = primary,
            text = roadOrDetail,
            brand = "amap_$navMode",
            accentColor = "#00B86B",
            highlightText = primary,
            subTitle = when (navMode) {
                "bike" -> "骑行导航"
                "walk" -> "步行导航"
                else -> "驾车导航"
            },
            islandSummary = pill,
            etaMinutes = eta,
            distance = dist,
            fromFocus = true,
            timestamp = postTime
        )
    }

    private fun isExcludedChatOrGamePkg(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("telegram") || p.contains("challegram") ||
            p == "com.tencent.mm" || p == "com.tencent.mobileqq" ||
            p.contains("discord") || p.contains("whatsapp") ||
            p.contains("twitter") || p.contains("weibo") ||
            p.contains("douyin") || p.contains("aweme") ||
            p.contains("bilibili") || p.contains("coolapk") ||
            p.contains("cf") || p.contains("tmgp") ||
            // 屏蔽下载管理器、应用商店、系统更新、云备份等，彻底杜绝手表出现点不开的「下载」实况窗
            p.contains("download") || p.contains("market") ||
            p.contains("vending") || p.contains("packageinstaller") ||
            p.contains("updater") || p.contains("backup") ||
            p.contains("cloudservice") || p == "android" ||
            p == "com.android.systemui" || p.contains("miui.browser") ||
            p.contains("chrome") || p.contains("quark") || p.contains("ucmobile")
    }

    private fun isTrueLiveIsland(card: IslandCard): Boolean {
        // 严格白名单：仅生活服务实时动态（外卖/打车/快递/饮品/导航/航班/列车）允许上表盘实况窗，彻底拒收下载/更新/杂项进度条
        val combined = "${card.title} ${card.subTitle} ${card.text} ${card.islandSummary}"
        if (combined.contains("正在下载") || combined.contains("下载中") || combined.contains("下载完成") ||
            combined.contains("正在安装") || combined.contains("正在更新") || combined.contains("上传中")
        ) {
            return false
        }
        if (card.type !in setOf("food", "ride", "parcel", "coffee", "nav", "flight", "train")) {
            return false
        }
        if (card.islandSummary.isNotBlank()) return true
        if (card.progressPercent in 1..99) return true
        if (card.etaMinutes != null || !card.plate.isNullOrBlank() || !card.code.isNullOrBlank()) return true
        if (card.stepIndex > 0) return true
        return card.highlightText.isNotBlank() || card.etaText != null || card.driverName != null
    }

    private fun isMarketingSpam(card: IslandCard): Boolean {
        // 若具备明确实时进度、车牌、取件码或倒计时，绝不误杀
        if (card.progressPercent in 1..99 || !card.plate.isNullOrBlank() ||
            !card.code.isNullOrBlank() || card.etaMinutes != null
        ) {
            return false
        }
        val combined = "${card.title} ${card.subTitle} ${card.text} ${card.highlightText}"
        return MARKETING_KEYWORDS.any { combined.contains(it) }
    }

    private fun isVoipCallNotification(notif: Notification, title: String, text: String): Boolean {
        if (notif.category == Notification.CATEGORY_CALL) return true
        val ongoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val combined = "$title $text"
        val hasStrongCue = combined.contains("语音通话") || combined.contains("视频通话") ||
            combined.contains("通话中") || combined.contains("正在呼叫") ||
            combined.contains("等待对方") || combined.contains("邀请你") ||
            combined.contains("会议中") || combined.contains("正在会议") ||
            combined.contains("腾讯会议")
        if (hasStrongCue) return true
        return ongoing && (
            combined.contains("通话") || combined.contains("语音") ||
                combined.contains("视频") || combined.contains("会议")
            )
    }

    private fun resolveVoipCallerName(pkg: String, title: String, text: String): String {
        val cleanTitle = title.trim()
        if (pkg == "com.tencent.wemeet.app") {
            return cleanTitle.ifBlank { text.trim() }.ifBlank { "腾讯会议" }
        }
        if (cleanTitle.isNotBlank() &&
            !cleanTitle.contains("微信") &&
            !cleanTitle.contains("语音通话") &&
            !cleanTitle.contains("视频通话") &&
            !cleanTitle.contains("通话中")
        ) {
            return cleanTitle
        }
        val t = text.trim()
        val m1 = Regex("^([^:：\\s]{1,20})(?:邀请你|正在与你|发起了)").find(t)
        if (m1 != null) return m1.groupValues[1]
        val m2 = Regex("(?:正在与|等待)([^:：\\s]{1,20})(?:语音|视频|通话|接受)").find(t)
        if (m2 != null) return m2.groupValues[1]
        return cleanTitle.ifBlank { t.take(18) }
    }

    /**
     * 优先获取手机端真实彩色图标：
     * 1. 先检查通知自带 largeIcon（仅在确认为彩色图标时使用，跳过黑白单色模板图标）；
     * 2. 回退到 packageManager.getApplicationIcon(pkg)（已声明 QUERY_ALL_PACKAGES，100% 拿彩色 App 桌面图标）。
     */
    private fun extractColorAppIconB64(pkg: String, notif: Notification): String {
        try {
            val large = notif.getLargeIcon()?.loadDrawable(this)
            if (large != null) {
                val bmp = renderDrawable(large, 64)
                if (bmp != null) {
                    val colorful = isColorfulBitmap(bmp)
                    val encoded = if (colorful) encodeBitmap(bmp) else ""
                    bmp.recycle()
                    if (encoded.isNotBlank()) return encoded
                }
            }
        } catch (_: Throwable) {}

        val now = System.currentTimeMillis()
        pkgIconCache[pkg]?.let { (ts, cached) ->
            if (now - ts < 300_000L && cached.isNotBlank()) return cached
        }
        val appDrawable: Drawable? = try {
            packageManager.getApplicationIcon(pkg)
        } catch (_: Throwable) {
            try {
                packageManager.getApplicationInfo(pkg, 0).loadIcon(packageManager)
            } catch (_: Throwable) {
                null
            }
        }
        val bmp = renderDrawable(appDrawable, 64)
        val b64 = if (bmp != null) {
            val out = encodeBitmap(bmp)
            bmp.recycle()
            out
        } else ""
        if (b64.isNotBlank()) {
            pkgIconCache[pkg] = now to b64
        }
        return b64
    }

    private fun renderDrawable(drawable: Drawable?, size: Int): Bitmap? {
        if (drawable == null) return null
        return try {
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    /** 过滤纯白/纯灰单色遮罩图标，确保只有真彩色图标才覆盖应用图标 */
    private fun isColorfulBitmap(bmp: Bitmap): Boolean {
        var colorfulPixels = 0
        var visiblePixels = 0
        val step = 4
        for (y in 0 until bmp.height step step) {
            for (x in 0 until bmp.width step step) {
                val px = bmp.getPixel(x, y)
                if (Color.alpha(px) < 40) continue
                visiblePixels++
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                val diff = maxOf(kotlin.math.abs(r - g), kotlin.math.abs(g - b), kotlin.math.abs(r - b))
                if (diff > 24) colorfulPixels++
            }
        }
        return visiblePixels > 0 && colorfulPixels * 10 >= visiblePixels
    }

    private fun encodeBitmap(bmp: Bitmap): String = try {
        val baos = ByteArrayOutputStream()
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, baos)
        } else {
            bmp.compress(Bitmap.CompressFormat.PNG, 90, baos)
        }
        val bytes = baos.toByteArray()
        if (bytes.size > 16384) "" else Base64.encodeToString(bytes, Base64.NO_WRAP)
    } catch (_: Throwable) {
        ""
    }

    private fun parseDirectDeliveryOrRideCard(
        pkg: String,
        notif: Notification,
        title: String,
        text: String,
        postTime: Long
    ): IslandCard? {
        val combined = "$title $text".trim()
        if (combined.isBlank()) return null
        val isOngoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val hasProgressCue = DELIVERY_PROGRESS_KEYWORDS.any { combined.contains(it) }
        val plate = WeChatProgressParser.extractPlate(combined)
        val eta = WeChatProgressParser.extractMinutes(combined)
        val code = WeChatProgressParser.extractCode(combined)
        if (!hasProgressCue && plate == null && (!isOngoing || eta == null)) return null
        if (!isOngoing && !hasProgressCue && MARKETING_KEYWORDS.any { combined.contains(it) }) return null

        val type = WeChatProgressParser.detectType(pkg, combined) ?: when {
            plate != null || combined.contains("师傅") || combined.contains("快车") -> "ride"
            combined.contains("取茶") || combined.contains("取餐码") || pkg.contains("lucky") || pkg.contains("heytea") || pkg.contains("starbucks") -> "coffee"
            else -> "food"
        }
        val brand = WeChatProgressParser.detectBrand(pkg, combined)
        val steps = WeChatProgressParser.stepsFor(type)
        val matchedStep = steps.lastOrNull { combined.contains(it) }.orEmpty()
        val stepIndex = if (matchedStep.isNotEmpty()) steps.indexOf(matchedStep) + 1 else 1
        val summary = when {
            !code.isNullOrBlank() -> "取餐 $code"
            !plate.isNullOrBlank() -> plate
            eta != null -> "约${eta}分钟"
            matchedStep.isNotEmpty() -> matchedStep
            else -> title.take(8)
        }
        val iconB64 = extractColorAppIconB64(pkg, notif)
        return IslandCard(
            id = "live_${type}_$pkg",
            type = type,
            pkg = pkg,
            title = title.ifBlank { "订单配送中" },
            text = text,
            steps = steps,
            stepIndex = stepIndex,
            stepTotal = steps.size,
            code = code,
            etaMinutes = eta,
            timestamp = postTime,
            brand = brand,
            highlightText = matchedStep.ifBlank { summary },
            islandSummary = summary,
            plate = plate,
            distance = WeChatProgressParser.extractDistance(combined),
            etaText = eta?.let { "约${it}分钟" },
            fromFocus = true,
            iconB64 = iconB64
        )
    }

    private fun isSmsApp(pkg: String): Boolean {
        if (cachedDefaultSmsPkg == null) {
            cachedDefaultSmsPkg = try {
                Telephony.Sms.getDefaultSmsPackage(this)
            } catch (_: Throwable) {
                null
            }
        }
        return pkg == cachedDefaultSmsPkg || pkg in SMS_APPS
    }

    companion object {
        private val LIVE_DELIVERY_RIDE_PKGS = setOf(
            "com.sankuai.meituan",
            "com.sankuai.meituan.takeoutnew",
            "me.ele",
            "com.taobao.taobao",
            "com.jingdong.app.mall",
            "com.lucky.luckyclient",
            "com.heytea.heytea",
            "com.starbucks.cn",
            "com.sdu.didi.psnger",
            "com.didi.es.psnger",
            "com.autonavi.minimap",
            "com.mxbc.mxsa",
            "com.cotti.coffee"
        )
        private val DELIVERY_PROGRESS_KEYWORDS = listOf(
            "骑手", "配送中", "正在配送", "已接单", "商家已接单", "正在制作", "备餐中",
            "待取餐", "请取餐", "取餐码", "取茶码", "预计送达", "已送达", "距您",
            "正在赶往", "已取餐", "出餐", "呼叫中", "已到达上车点"
        )
        private val SMS_APPS = setOf(
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.xiaomi.mms",
            "com.miui.sms",
            "com.samsung.android.messaging",
            "com.oneplus.mms",
            "com.android.messaging"
        )
        private val VOIP_CALL_PKGS = setOf(
            "com.tencent.mm",
            "com.tencent.wemeet.app",
            "com.tencent.mobileqq",
            "com.ss.android.lark",
            "com.alibaba.android.rimet"
        )
        private val NAV_MAP_PKGS = setOf(
            "com.autonavi.minimap",
            "com.baidu.BaiduMap",
            "com.tencent.map",
            "com.google.android.apps.maps"
        )
        private val MARKETING_KEYWORDS = listOf(
            "优惠", "领券", "红包", "特价", "促销", "广告", "精选", "推荐",
            "签到", "福利", "大促", "满减", "限时", "秒杀", "直播", "抽奖",
            "立减", "折扣", "免单", "会员", "开通", "续费", "邀请好友", "好物",
            "低至", "抢购", "狂欢", "返现", "补贴", "下单立减"
        )
    }
}
