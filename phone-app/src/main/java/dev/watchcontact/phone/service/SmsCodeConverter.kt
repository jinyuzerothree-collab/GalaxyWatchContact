package dev.watchcontact.phone.service

import dev.watchcontact.protocol.IslandCard

/**
 * 任意短信 App 验证码提取器（无需把手机默认短信切换成 Google Messages）。
 */
object SmsCodeConverter {

    private val PARCEL_HINTS = listOf(
        "取件码", "取货码", "提货码", "取快递", "取包裹", "凭码", "货架", "驿站", "快递柜",
        "丰巢", "菜鸟", "兔喜", "妈妈驿站", "顺丰", "中通", "圆通", "申通",
        "韵达", "极兔", "京东快递", "邮政", "代收点", "蜜蜂箱", "速递易", "近邻宝", "快递"
    )
    private val PARCEL_CODE_PATTERNS = listOf(
        // 1. 明确前缀 + 完整取件码（含连字符如 21-2-2783 / 21-2783 / A-1029 或纯数字如 212783）
        Regex("(?:取件码|取货码|提货码|货架号|凭码|凭)[：:\\s【\\[「]?([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,5}){1,3}|[A-Za-z0-9]{4,10})"),
        // 2. 连字符货架码（如 3-2-1089 / 21-2783 / A-2088）
        Regex("(?<![0-9A-Za-z-])([A-Za-z0-9]{1,3}-[A-Za-z0-9]{1,4}(?:-[A-Za-z0-9]{2,6})?)(?![0-9A-Za-z-])"),
        // 3. 兜底：快递/驿站短信里的独立 5~8 位数字取件码（如 212783，排除 11 位手机号和年份）
        Regex("(?<![0-9-])([0-9]{5,8})(?![0-9-])")
    )
    private val OTP_HINTS = listOf(
        "验证码", "校验码", "确认码", "动态码", "安全码", "登录码", "一次性密码",
        "verification code", "verify code", "otp", "passcode"
    )

    /**
     * 快递取件码短信/普通通知提取器（补齐小米原生超级岛不支持大部分快递取件码的缺口）：
     * 提取完整取件码（如 212783 / 21-2-2783）、驿站/快递柜名称与品牌，直接推手表实时窗。
     */
    fun parseParcelSms(title: String, text: String, time: Long = System.currentTimeMillis(), pkg: String = "sms"): IslandCard? {
        val full = "$title $text"
        if (PARCEL_HINTS.none { full.contains(it) }) return null
        if (OTP_HINTS.any { full.contains(it, ignoreCase = true) }) return null

        var code: String? = null
        for (p in PARCEL_CODE_PATTERNS) {
            for (m in p.findAll(full)) {
                val v = m.groupValues.getOrNull(1)?.trim().orEmpty()
                if (v.isBlank()) continue
                if (v.length == 4 && (v.startsWith("19") || v.startsWith("20"))) continue
                if (v.length >= 11) continue
                code = v
                break
            }
            if (!code.isNullOrBlank()) break
        }
        if (code.isNullOrBlank()) return null

        val sender = extractSender(title, text)
        val station = Regex("(?:已到达|已放入|已存至|去|到|在|至)([\\u4e00-\\u9fa5A-Za-z0-9（）()]{2,22}(?:驿站|快递柜|代收点|丰巢|蜂箱|超市|门卫|柜|店))")
            .find(full)?.groupValues?.getOrNull(1)?.trim()
            ?: sender
            ?: "快递待取件"
        val brand = WeChatProgressParser.detectBrand(pkg, full).ifBlank {
            when {
                full.contains("菜鸟") -> "cainiao"
                full.contains("丰巢") -> "fengchao"
                full.contains("顺丰") -> "sf"
                else -> ""
            }
        }
        return IslandCard(
            id = "parcel_code_$code",
            type = "parcel",
            pkg = pkg,
            title = "取件码 $code",
            text = text.trim(),
            steps = listOf("已下单", "运输中", "派送中", "待取件", "已取件"),
            stepIndex = 4,
            stepTotal = 5,
            progressPercent = 85,
            subTitle = station,
            code = code,
            brand = brand,
            accentColor = "#1677FF",
            highlightText = "取件码 $code",
            islandSummary = "取件码 $code",
            fromFocus = true,
            timestamp = time
        )
    }

    fun parse(title: String, text: String, time: Long = System.currentTimeMillis()): IslandCard? {
        val full = "$title $text"
        // 严格门禁：含快递/取件关键词绝不当验证码；且必须明确出现验证码相关关键词才提取，杜绝误截快递码/订单号
        if (PARCEL_HINTS.any { full.contains(it) }) return null
        if (OTP_HINTS.none { full.contains(it, ignoreCase = true) }) return null
        val code = extractCode(text) ?: extractCode(title) ?: return null
        val sender = extractSender(title, text) ?: "短信验证码"
        return IslandCard(
            id = "sms_${code}",
            type = "smscode",
            pkg = "sms",
            title = sender,
            text = text,
            code = code,
            highlightText = "验证码 $code",
            islandSummary = "验证码 $code",
            fromFocus = true,
            timestamp = time
        )
    }

    fun extractCode(text: String): String? {
        val strong = listOf(
            Regex("(?:验证码|校验码|确认码|动态码|verification code|code)[^0-9]{0,6}([0-9]{4,8})", RegexOption.IGNORE_CASE),
            Regex("([0-9]{4,8})[^0-9]{0,4}(?:是您的验证码|为验证码|是验证码)")
        )
        for (p in strong) p.find(text)?.let { return it.groupValues[1] }

        Regex("(?<![0-9])([0-9]{4,6})(?![0-9])").findAll(text).forEach { m ->
            val v = m.groupValues[1]
            if (v.startsWith("19") || v.startsWith("20")) return@forEach
            if (text.contains("$v 元") || text.contains("$v.00")) return@forEach
            return v
        }
        return null
    }

    private fun extractSender(title: String, text: String): String? {
        Regex("【([^】]{2,14})】").find(text)?.let { return it.groupValues[1] }
        return if (title.isNotBlank() && !title.contains("短信")) title else null
    }
}
