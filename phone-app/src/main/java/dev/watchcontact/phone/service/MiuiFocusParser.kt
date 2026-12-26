package dev.watchcontact.phone.service

import android.os.Bundle
import dev.watchcontact.protocol.IslandCard
import org.json.JSONArray
import org.json.JSONObject

/**
 * 小米 HyperOS 超级岛 / 焦点通知（Focus Notification）原始字段直采解析器。
 *
 * 修复要点：
 * 1. 绝不直接对可能为嵌套 JSONObject/JSONArray 的字段调用 optString()，彻底杜绝界面“出代码/原始 JSON”；
 * 2. 全面提取打车（滴滴/高德/花小猪/曹操/T3）关键字段：师傅姓名、车型与颜色、车牌、预计到达时间、距离；
 * 3. 自动清洗所有模板占位符或结构化脏串。
 */
object MiuiFocusParser {

    private val DRIVER_REGEX = Regex("([\\u4e00-\\u9fa5]{1,2}师傅)")
    private val CAR_MODEL_REGEX = Regex(
        "((?:白|黑|银|灰|红|蓝|绿|香槟|金|棕|米白|珍珠白|极夜黑|曜石黑)色?[·\\s\\-]?[\\u4e00-\\u9fa5A-Za-z0-9]{2,12})"
    )
    private val ETA_TEXT_REGEX = Regex(
        "(预计\\s*\\d+\\s*分钟(?:后)?(?:到达|送达|上车)?|约\\s*\\d+\\s*分钟(?:后)?(?:到达|送达)?|\\d+\\s*分钟后?(?:到达|送达)|已到达(?:上车点)?|距(?:您|上车点)\\s*[\\d.]+\\s*(?:公里|km|米|m))"
    )
    private val PARCEL_CODE_REGEX = Regex(
        "(?:取件码|取货码|提货码|取餐码|取茶码|凭)[:：\\s]*([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,5}){1,3}|[A-Za-z0-9]{4,10})|\\b(\\d{1,2}-\\d{1,2}-\\d{3,6}|[A-Za-z]-\\d{2,6})\\b"
    )

    /**
     * 严格判定是否为真正上小米超级岛的实时焦点通知：
     * HyperOS 3 会给所有 MiPush 普通推送附带空的 `miui.focus.param = "{}"`，必须解析 JSON 确认
     * 存在真实的 `param_island` / `progressInfo` / `highlightInfo` / 非空 `baseInfo` 才放行。
     */
    fun isFocusNotification(extras: Bundle): Boolean {
        val rawParam = extras.getString("miui.focus.param")?.trim().orEmpty()
        if (rawParam.length <= 2 || rawParam == "{}") return false
        return try {
            val root = JSONObject(rawParam)
            if (root.length() == 0) return false
            val v2 = root.optJSONObject("param_v2") ?: root
            val island = v2.optJSONObject("param_island") ?: root.optJSONObject("param_island")
            val hasIsland = island != null && (
                (island.optJSONObject("smallIslandArea")?.length() ?: 0) > 0 ||
                    (island.optJSONObject("bigIslandArea")?.length() ?: 0) > 0
                )
            val progressInfo = v2.optJSONObject("progressInfo")
                ?: v2.optJSONObject("multiProgressInfo")
                ?: root.optJSONObject("progressInfo")
            val hasProgress = progressInfo != null && progressInfo.length() > 0
            val highlight = v2.optJSONObject("highlightInfo")
                ?: v2.optJSONObject("highlightInfoV3")
                ?: root.optJSONObject("highlightInfo")
            val hasHighlight = highlight != null && highlight.length() > 0
            val baseInfo = v2.optJSONObject("baseInfo") ?: root.optJSONObject("baseInfo")
            val hasBaseInfo = baseInfo != null && (
                safeStr(baseInfo, "title").isNotBlank() || safeStr(baseInfo, "content").isNotBlank()
                )
            hasIsland || hasProgress || hasHighlight || hasBaseInfo
        } catch (_: Throwable) {
            false
        }
    }

    fun parse(
        pkg: String,
        fallbackTitle: String,
        fallbackText: String,
        extras: Bundle,
        time: Long = System.currentTimeMillis(),
        iconB64: String = ""
    ): IslandCard? {
        val rawParam = extras.getString("miui.focus.param")?.trim().orEmpty()
        val ticker = sanitizeText(extras.getString("miui.focus.ticker"))
        if (rawParam.length <= 2 || rawParam == "{}") return null

        val root = try {
            JSONObject(rawParam)
        } catch (_: Throwable) {
            return null
        }
        if (root.length() == 0) return null
        val v2 = root.optJSONObject("param_v2") ?: root
        val baseInfo = v2.optJSONObject("baseInfo") ?: root.optJSONObject("baseInfo")
        val highlight = v2.optJSONObject("highlightInfo")
            ?: v2.optJSONObject("highlightInfoV3")
            ?: root.optJSONObject("highlightInfo")
        val progressInfo = v2.optJSONObject("progressInfo")
            ?: v2.optJSONObject("multiProgressInfo")
            ?: root.optJSONObject("progressInfo")
        val hintInfo = v2.optJSONObject("hintInfo") ?: root.optJSONObject("hintInfo")
        val chatInfo = v2.optJSONObject("chatInfo") ?: root.optJSONObject("chatInfo")
        val island = v2.optJSONObject("param_island") ?: root.optJSONObject("param_island")

        val safeFallbackTitle = sanitizeText(fallbackTitle)
        val safeFallbackText = sanitizeText(fallbackText)

        val title = firstNonBlank(
            safeStr(baseInfo, "title"),
            safeStr(chatInfo, "title"),
            safeStr(highlight, "title"),
            safeFallbackTitle,
            ticker
        )
        val subTitle = firstNonBlank(
            safeStr(baseInfo, "subTitle"),
            safeStr(baseInfo, "extraTitle"),
            safeStr(hintInfo, "title"),
            safeStr(chatInfo, "subTitle"),
            safeFallbackTitle
        )
        val content = firstNonBlank(
            safeStr(baseInfo, "content"),
            safeStr(baseInfo, "subContent"),
            safeStr(hintInfo, "content"),
            safeStr(chatInfo, "content"),
            safeFallbackText,
            ticker
        )
        val highlightText = firstNonBlank(
            safeStr(highlight, "title"),
            safeStr(highlight, "subContent"),
            safeStr(highlight, "content"),
            extractIslandShortText(island),
            ticker
        )
        val accentColor = firstNonBlank(
            safeStr(progressInfo, "colorProgress"),
            safeStr(highlight, "highlightColor"),
            safeStr(baseInfo, "colorTitle"),
            safeStr(v2, "highlightColor"),
            ""
        ).takeIf { it.startsWith("#") && (it.length == 7 || it.length == 9) }.orEmpty()

        val progress = when {
            progressInfo != null && progressInfo.has("progress") -> progressInfo.optInt("progress", -1)
            v2.has("progress") -> v2.optInt("progress", -1)
            else -> -1
        }.let { if (it in 0..100) it else -1 }

        // 收集所有可读字符串用于精准提取打车/外卖/快递字段（跳过 JSON 源码）
        val allReadable = buildList {
            add(title); add(subTitle); add(content); add(highlightText); add(ticker)
            add(safeFallbackTitle); add(safeFallbackText)
            collectLeafStrings(baseInfo, this)
            collectLeafStrings(highlight, this)
            collectLeafStrings(hintInfo, this)
            collectLeafStrings(chatInfo, this)
            collectLeafStrings(island, this)
        }.filter { it.isNotBlank() }.distinct().joinToString(" ")

        val brand = WeChatProgressParser.detectBrand(pkg, allReadable)
        val type = WeChatProgressParser.detectType(pkg, allReadable) ?: "other"
        val steps = WeChatProgressParser.stepsFor(type)
        val matchedStep = steps.lastOrNull { allReadable.contains(it) } ?: ""
        val stepIndex = when {
            matchedStep.isNotEmpty() -> steps.indexOf(matchedStep) + 1
            progress in 1..100 && steps.isNotEmpty() -> ((progress / 100f) * steps.size).toInt().coerceIn(1, steps.size)
            else -> 0
        }

        val eta = WeChatProgressParser.extractMinutes(allReadable)
        val plate = WeChatProgressParser.extractPlate(allReadable)
        val distance = WeChatProgressParser.extractDistance(allReadable)
        val parcelMatch = PARCEL_CODE_REGEX.find(allReadable)
        val parcelCode = parcelMatch?.let { m ->
            m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() }
        }
        val code = parcelCode ?: WeChatProgressParser.extractCode(allReadable)
        val driverName = DRIVER_REGEX.find(allReadable)?.groupValues?.getOrNull(1)
        val carModel = extractCarModel(allReadable, plate)
        val etaText = ETA_TEXT_REGEX.find(allReadable)?.groupValues?.getOrNull(1)?.replace(Regex("\\s+"), "")
            ?: eta?.let { "约${it}分钟" }

        val islandSummary = firstNonBlank(
            extractIslandShortText(island),
            ticker.takeIf { it.length <= 16 },
            ""
        )

        val resolvedTitle = title.ifBlank { safeFallbackTitle.ifBlank { "实时动态" } }.trim()
        val dedupHighlight = highlightText.trim().let { h ->
            if (h.equals(resolvedTitle, ignoreCase = true) ||
                (h.isNotBlank() && resolvedTitle.contains(h) && h.length >= resolvedTitle.length - 2)
            ) "" else h
        }
        val dedupSubTitle = subTitle.trim().let { s ->
            if (s.equals(resolvedTitle, ignoreCase = true)) "" else s
        }
        val rawContent = content.ifBlank { safeFallbackText }.trim()
        val dedupContent = when {
            rawContent.equals(resolvedTitle, ignoreCase = true) -> ""
            dedupHighlight.isNotBlank() && rawContent.equals(dedupHighlight, ignoreCase = true) -> ""
            else -> rawContent
        }

        return IslandCard(
            id = "focus_${type}_$pkg",
            type = type,
            pkg = pkg,
            title = resolvedTitle,
            text = dedupContent,
            steps = steps,
            stepIndex = stepIndex,
            stepTotal = steps.size,
            code = code,
            etaMinutes = eta,
            timestamp = time,
            brand = brand,
            accentColor = accentColor,
            highlightText = dedupHighlight,
            subTitle = dedupSubTitle,
            islandSummary = islandSummary,
            plate = plate,
            distance = distance,
            progressPercent = progress,
            fromFocus = true,
            iconB64 = iconB64,
            driverName = driverName,
            carModel = carModel,
            etaText = etaText
        )
    }

    private fun extractCarModel(full: String, plate: String?): String? {
        CAR_MODEL_REGEX.find(full)?.groupValues?.getOrNull(1)?.trim()?.let { m ->
            if (m.length in 2..14 && !m.contains("分钟") && !m.contains("米")) return m
        }
        // 兜底：若车牌后紧跟“· 车型”或空格+车型
        if (!plate.isNullOrBlank()) {
            val idx = full.indexOf(plate)
            if (idx >= 0) {
                val tail = full.substring(idx + plate.length).trimStart(' ', '·', '|', '-', '，', ',')
                val token = tail.split(' ', '·', '|', '，', ',', '\n').firstOrNull()?.trim().orEmpty()
                if (token.length in 2..12 && !token.contains("师傅") && !token.contains("分钟") && !token.contains("到达")) {
                    return token
                }
            }
        }
        return null
    }

    private fun extractIslandShortText(island: JSONObject?): String {
        if (island == null) return ""
        val small = island.optJSONObject("smallIslandArea")
        val big = island.optJSONObject("bigIslandArea")
        val candidates = listOf(
            safeStr(small?.optJSONObject("combinePicInfo"), "title"),
            safeStr(small, "title"),
            safeStr(big?.optJSONObject("imageTextInfoRight")?.optJSONObject("textInfo"), "title"),
            safeStr(big?.optJSONObject("imageTextInfoLeft")?.optJSONObject("textInfo"), "title"),
            safeStr(island, "title")
        )
        return candidates.firstOrNull { it.isNotBlank() }.orEmpty()
    }

    /** 严禁把嵌套 JSONObject/JSONArray 转成源码字符串！ */
    private fun safeStr(obj: JSONObject?, key: String): String {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return ""
        val v = obj.opt(key) ?: return ""
        return when (v) {
            is String -> sanitizeText(v)
            is JSONObject -> firstNonBlank(
                safeStr(v, "title"),
                safeStr(v, "text"),
                safeStr(v, "content"),
                safeStr(v, "subTitle")
            )
            is JSONArray -> {
                for (i in 0 until v.length()) {
                    val item = v.opt(i)
                    if (item is String) {
                        val s = sanitizeText(item)
                        if (s.isNotBlank()) return s
                    } else if (item is JSONObject) {
                        val s = safeStr(item, "title").ifBlank { safeStr(item, "text") }
                        if (s.isNotBlank()) return s
                    }
                }
                ""
            }
            else -> ""
        }
    }

    private fun collectLeafStrings(obj: Any?, out: MutableList<String>, depth: Int = 0) {
        if (obj == null || depth > 4 || out.size > 40) return
        when (obj) {
            is JSONObject -> {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k.contains("color", true) || k.contains("icon", true) || k.contains("pic", true) || k.contains("url", true) || k.contains("uri", true) || k.contains("id", true)) {
                        continue
                    }
                    collectLeafStrings(obj.opt(k), out, depth + 1)
                }
            }
            is JSONArray -> {
                for (i in 0 until obj.length()) collectLeafStrings(obj.opt(i), out, depth + 1)
            }
            is String -> {
                val s = sanitizeText(obj)
                if (s.length in 2..48) out.add(s)
            }
        }
    }

    private fun sanitizeText(raw: String?): String {
        val s = raw?.trim().orEmpty()
        if (s.isBlank()) return ""
        // 拦截原始 JSON / 代码 / 颜色码 / 资源名 / URL
        if (s.startsWith("{") || s.startsWith("[") || s.contains("\":") || s.contains("{\"")) return ""
        if (s.startsWith("#") && (s.length == 7 || s.length == 9)) return ""
        if (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("miui.") || s.startsWith("android.")) return ""
        return s
    }

    private fun firstNonBlank(vararg values: String?): String =
        values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
}
