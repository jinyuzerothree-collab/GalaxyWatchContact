package dev.watchcontact.phone.service

import dev.watchcontact.protocol.IslandCard

/**
 * 微信/生活服务通知进度解析器（支持外卖/打车/快递/饮品，提取品牌、车牌、距离、ETA 与取码）。
 */
object WeChatProgressParser {

    private val FOOD_STEPS = listOf(
        "已下单", "商家已接单", "商家正在出餐", "骑手已接单", "骑手取货中",
        "骑手已到店", "配送中", "骑手正在配送", "即将送达", "已送达", "订单已送达"
    )
    private val RIDE_STEPS = listOf(
        "正在呼叫", "已派单", "司机已接单", "司机即将到达", "司机已到达",
        "行程中", "已到达目的地", "行程结束", "已支付"
    )
    private val PARCEL_STEPS = listOf(
        "已下单", "已揽收", "运输中", "已到达", "派送中", "正在派送",
        "已放入快递柜", "待取件", "已签收", "已取件"
    )
    private val COFFEE_STEPS = listOf(
        "已下单", "已支付", "制作中", "制作完成", "待取餐", "取餐码"
    )

    private val TYPE_KEYWORDS = mapOf(
        "coffee" to listOf("瑞幸", "星巴克", "库迪", "霸王茶姬", "奶茶", "咖啡", "取餐码"),
        "food" to listOf("外卖", "美团外卖", "饿了么", "配送中", "骑手"),
        "ride" to listOf("滴滴", "打车", "司机", "行程", "T3", "高德打车", "快车", "专车"),
        "parcel" to listOf("快递", "取件码", "快递柜", "丰巢", "菜鸟", "物流", "签收", "顺丰")
    )

    fun parse(pkg: String, title: String, text: String, time: Long = System.currentTimeMillis()): IslandCard? {
        val full = "$title $text"
        val type = detectType(pkg, full) ?: return null
        val steps = stepsFor(type)
        val currentStep = steps.lastOrNull { full.contains(it) } ?: ""
        val stepIdx = if (currentStep.isNotEmpty()) steps.indexOf(currentStep) + 1 else 0
        val brand = detectBrand(pkg, full)
        return IslandCard(
            id = "${type}_${pkg}",
            type = type,
            pkg = pkg,
            title = title.ifBlank { defaultTitle(type) },
            text = text,
            steps = steps,
            stepIndex = stepIdx,
            stepTotal = steps.size,
            code = extractCode(full),
            etaMinutes = extractMinutes(full),
            timestamp = time,
            brand = brand,
            subTitle = title,
            plate = extractPlate(full),
            distance = extractDistance(full)
        )
    }

    fun stepsFor(type: String): List<String> = when (type) {
        "food" -> FOOD_STEPS
        "ride" -> RIDE_STEPS
        "parcel" -> PARCEL_STEPS
        "coffee" -> COFFEE_STEPS
        else -> emptyList()
    }

    fun detectType(pkg: String, full: String): String? {
        // 地图导航包优先判为 nav（除非明确是高德打车订单），避免被“行程”误判成 ride
        if (pkg.contains("autonavi") || pkg.contains("amap") || pkg.contains("baidumap") || pkg.contains("tencent.map")) {
            val isTaxiOrder = full.contains("高德打车") || full.contains("司机") || full.contains("师傅") ||
                full.contains("快车") || full.contains("专车") || extractPlate(full) != null
            return if (isTaxiOrder) "ride" else "nav"
        }
        TYPE_KEYWORDS.entries.firstOrNull { (_, kws) -> kws.any { full.contains(it) } }?.key?.let { return it }
        return when {
            pkg.contains("meituan") || pkg.contains("sankuai") || pkg.contains("ele") -> "food"
            pkg.contains("didi") -> "ride"
            pkg.contains("cainiao") || pkg.contains("fengchao") || pkg.contains("sf") -> "parcel"
            else -> null
        }
    }

    fun detectBrand(pkg: String, full: String): String = when {
        pkg.contains("meituan") || pkg.contains("sankuai") || full.contains("美团") -> "meituan"
        pkg.contains("ele") || full.contains("饿了么") -> "eleme"
        pkg.contains("didi") || full.contains("滴滴") -> "didi"
        pkg.contains("autonavi") || pkg.contains("amap") || full.contains("高德") -> "amap"
        pkg.contains("cainiao") || full.contains("菜鸟") -> "cainiao"
        pkg.contains("fengchao") || full.contains("丰巢") -> "fengchao"
        pkg.contains("sf") || full.contains("顺丰") -> "sf"
        full.contains("瑞幸") -> "luckin"
        full.contains("星巴克") -> "starbucks"
        full.contains("霸王茶姬") -> "chagee"
        else -> ""
    }

    private fun defaultTitle(type: String) = when (type) {
        "food" -> "外卖进度"
        "ride" -> "打车进度"
        "parcel" -> "快递进度"
        "coffee" -> "饮品订单"
        else -> "超级岛"
    }

    fun extractCode(text: String): String? {
        val patterns = listOf(
            Regex("(?:取餐码|取件码|提取码)[^0-9A-Za-z-]{0,3}([0-9A-Za-z-]{3,10})"),
            Regex("(?:码|号)[^0-9A-Za-z]{0,2}([0-9]{4,6})(?![0-9])")
        )
        for (p in patterns) p.find(text)?.let { return it.groupValues[1] }
        return null
    }

    fun extractMinutes(text: String): Int? =
        Regex("([0-9]{1,2})\\s*分钟").find(text)?.groupValues?.get(1)?.toIntOrNull()

    fun extractPlate(text: String): String? =
        Regex("([京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼][A-Z][·•\\s-]?[A-HJ-NP-Z0-9]{5,6})")
            .find(text)?.groupValues?.get(1)?.replace(" ", "")?.replace("-", "·")

    fun extractDistance(text: String): String? =
        Regex("(距[您你]?\\s*[0-9]+(?:\\.[0-9]+)?\\s*(?:米|公里|km|m))", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.replace(" ", "")
}
