package dev.watchcontact.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

/**
 * Galaxy Watch Contact 共享蓝牙 RFCOMM 帧协议与数据模型（向后兼容原 CompanionLink / LinkHub）。
 *
 * 帧结构：[u8 type][u16 len LE][payload]
 */
object ContactProtocol {
    // 独立专属 RFCOMM UUID（避免与小米系统 com.xiaomi.mi_connect_service 的 98b97136-... 撞车被劫持）
    val SPP_UUID: UUID = UUID.fromString("e4a7c210-6b3f-4d91-9e52-71c8f0a3b642")
    const val SERVICE_NAME = "GalaxyWatchContact"

    // 既有帧类型（向后兼容）
    const val FRAME_CARD = 0x01
    const val FRAME_KEYMAP = 0x02
    const val FRAME_AI_REPORT = 0x03
    const val FRAME_AI_REPORT_REQUEST = 0x04
    const val FRAME_SCREEN_FRAME = 0x05
    const val FRAME_CAMERA_CMD = 0x06
    const val FRAME_PING = 0x10
    const val FRAME_PONG = 0x11

    // 生态互联扩展帧类型（0x12 起）
    const val FRAME_FIND_DEVICE = 0x12
    const val FRAME_WATCH_STATUS = 0x13
    const val FRAME_FUSION_DEVICES = 0x14
    const val FRAME_FUSION_CONTROL = 0x15
    const val FRAME_CAMERA_STATE = 0x16
    const val FRAME_CAMERA_PREVIEW = 0x17
    const val FRAME_FUSION_EVENT = 0x18
    const val FRAME_SMS_SEND = 0x19
    const val FRAME_SMS_SEND_RESULT = 0x1A
    const val FRAME_SMS_SYNC = 0x1B
    const val FRAME_SMS_INCOMING = 0x1C
    const val FRAME_SYSTEM_SYNC = 0x1D
    const val FRAME_AUDIO_SYNC = 0x1E

    data class Frame(val type: Int, val payload: ByteArray) {
        fun text(): String = String(payload, Charsets.UTF_8)
    }

    fun writeFrame(out: DataOutputStream, type: Int, payload: ByteArray) {
        require(payload.size <= 0xFFFF) { "Frame payload too large: ${payload.size}" }
        out.writeByte(type)
        out.writeShort(java.lang.Short.reverseBytes(payload.size.toShort()).toInt())
        out.write(payload)
        out.flush()
    }

    fun writeJson(out: DataOutputStream, type: Int, json: JSONObject) {
        writeFrame(out, type, json.toString().toByteArray(Charsets.UTF_8))
    }

    fun readFrame(input: DataInputStream): Frame {
        val type = input.readUnsignedByte()
        val len = java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xFFFF
        val payload = ByteArray(len)
        input.readFully(payload)
        return Frame(type, payload)
    }
}

/** 灵动岛实时进度 / 小米超级岛焦点通知 / 短信验证码统一数据模型 */
data class IslandCard(
    val id: String,
    val type: String,
    val pkg: String,
    val title: String,
    val text: String,
    val steps: List<String> = emptyList(),
    val stepIndex: Int = 0,
    val stepTotal: Int = 0,
    val code: String? = null,
    val etaMinutes: Int? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val brand: String = "",
    val accentColor: String = "",
    val highlightText: String = "",
    val subTitle: String = "",
    val islandSummary: String = "",
    val plate: String? = null,
    val distance: String? = null,
    val progressPercent: Int = -1,
    val fromFocus: Boolean = false,
    val iconB64: String = "",
    val driverName: String? = null,
    val carModel: String? = null,
    val etaText: String? = null,
    val removed: Boolean = false
) {
    val categoryLabel: String
        get() = when (brand.lowercase()) {
            "meituan" -> "美团外卖"
            "eleme" -> "饿了么"
            "didi" -> "滴滴出行"
            "amap" -> "高德打车"
            "cainiao" -> "菜鸟裹裹"
            "fengchao" -> "丰巢快递"
            "sf" -> "顺丰速运"
            "luckin" -> "瑞幸咖啡"
            "starbucks" -> "星巴克"
            "chagee" -> "霸王茶姬"
            else -> when (type) {
                "food" -> "外卖"
                "ride" -> "打车"
                "parcel" -> "快递"
                "coffee" -> "饮品"
                "nav" -> "导航"
                "smscode" -> "验证码"
                else -> title.ifBlank { "超级岛" }
            }
        }

    val currentStepLabel: String
        get() = if (steps.isNotEmpty() && stepIndex > 0) {
            val idx = (stepIndex - 1).coerceIn(0, steps.lastIndex)
            steps[idx]
        } else {
            subTitle.ifBlank { text }
        }

    val progressFraction: Float
        get() = when {
            progressPercent in 0..100 -> progressPercent / 100f
            stepTotal > 0 && stepIndex > 0 -> (stepIndex.toFloat() / stepTotal.toFloat()).coerceIn(0f, 1f)
            steps.isNotEmpty() && stepIndex > 0 -> (stepIndex.toFloat() / steps.size.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val effectiveIslandSummary: String
        get() = islandSummary.ifBlank {
            when {
                type == "smscode" && !code.isNullOrBlank() -> "码 $code"
                !code.isNullOrBlank() -> "取码 $code"
                etaMinutes != null -> "${currentStepLabel.take(6)} ${etaMinutes}分"
                !plate.isNullOrBlank() -> plate
                highlightText.isNotBlank() -> highlightText.take(12)
                else -> currentStepLabel.take(12).ifBlank { categoryLabel }
            }
        }

    val isFinished: Boolean
        get() {
            val s = "$currentStepLabel $text"
            return s.contains("已送达") || s.contains("已签收") || s.contains("已取件") ||
                s.contains("行程结束") || s.contains("已取消") || s.contains("已完成") ||
                progressPercent >= 100
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("type", type)
        put("pkg", pkg)
        put("title", title)
        put("text", text)
        put("stepIndex", stepIndex)
        put("stepTotal", stepTotal)
        put("steps", JSONArray(steps))
        code?.let { put("code", it) }
        etaMinutes?.let { put("etaMinutes", it) }
        put("time", timestamp)
        if (brand.isNotBlank()) put("brand", brand)
        if (accentColor.isNotBlank()) put("accentColor", accentColor)
        if (highlightText.isNotBlank()) put("highlightText", highlightText)
        if (subTitle.isNotBlank()) put("subTitle", subTitle)
        if (islandSummary.isNotBlank()) put("islandSummary", islandSummary)
        plate?.let { put("plate", it) }
        distance?.let { put("distance", it) }
        if (progressPercent in 0..100) put("progressPercent", progressPercent)
        if (fromFocus) put("fromFocus", true)
        if (iconB64.isNotBlank()) put("iconB64", iconB64)
        driverName?.let { put("driverName", it) }
        carModel?.let { put("carModel", it) }
        etaText?.let { put("etaText", it) }
        if (removed) put("removed", true)
    }

    companion object {
        fun fromJson(raw: String): IslandCard? = try {
            val o = JSONObject(raw)
            val type = o.optString("type", "other")
            val pkg = o.optString("pkg", "")
            val title = o.optString("title", "")
            val text = o.optString("text", "")
            val stepsArr = o.optJSONArray("steps")
            val steps = buildList {
                if (stepsArr != null) {
                    for (i in 0 until stepsArr.length()) add(stepsArr.optString(i, ""))
                }
            }.filter { it.isNotBlank() }
            val time = o.optLong("time", System.currentTimeMillis())
            val code = if (o.has("code") && !o.isNull("code")) o.optString("code").takeIf { it.isNotBlank() } else null
            val eta = if (o.has("etaMinutes") && !o.isNull("etaMinutes")) o.optInt("etaMinutes") else null
            val plate = if (o.has("plate") && !o.isNull("plate")) o.optString("plate").takeIf { it.isNotBlank() } else null
            val distance = if (o.has("distance") && !o.isNull("distance")) o.optString("distance").takeIf { it.isNotBlank() } else null
            val stableId = o.optString("id").takeIf { it.isNotBlank() }
                ?: if (type == "smscode") "sms_${code ?: time}" else "${type}_${pkg.ifBlank { title }}"
            IslandCard(
                id = stableId,
                type = type,
                pkg = pkg,
                title = title.ifBlank { type },
                text = text,
                steps = steps,
                stepIndex = o.optInt("stepIndex", 0),
                stepTotal = o.optInt("stepTotal", steps.size),
                code = code,
                etaMinutes = eta,
                timestamp = time,
                brand = o.optString("brand", ""),
                accentColor = o.optString("accentColor", ""),
                highlightText = o.optString("highlightText", ""),
                subTitle = o.optString("subTitle", ""),
                islandSummary = o.optString("islandSummary", ""),
                plate = plate,
                distance = distance,
                progressPercent = o.optInt("progressPercent", -1),
                fromFocus = o.optBoolean("fromFocus", false),
                iconB64 = o.optString("iconB64", ""),
                driverName = if (o.has("driverName") && !o.isNull("driverName")) o.optString("driverName").takeIf { it.isNotBlank() } else null,
                carModel = if (o.has("carModel") && !o.isNull("carModel")) o.optString("carModel").takeIf { it.isNotBlank() } else null,
                etaText = if (o.has("etaText") && !o.isNull("etaText")) o.optString("etaText").takeIf { it.isNotBlank() } else null,
                removed = o.optBoolean("removed", false)
            )
        } catch (_: Throwable) {
            null
        }
    }
}

/** 融合设备中心设备模型（由手机端 Hook Mi Connect / Lyra 同步到手表） */
data class FusionDevice(
    val id: String,
    val name: String,
    val type: String, // phone | pad | tv | sound | pc | buds | iot | watch
    val online: Boolean = true,
    val battery: Int = -1,
    val activeAudio: Boolean = false,
    val capabilities: List<String> = emptyList()
) {
    val typeLabel: String
        get() = when (type) {
            "phone" -> "小米手机"
            "pad" -> "小米平板"
            "tv" -> "小米电视"
            "sound" -> "小爱音箱"
            "pc" -> "电脑"
            "buds" -> "耳机"
            "iot" -> "米家设备"
            else -> "互联设备"
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("type", type)
        put("online", online)
        put("battery", battery)
        put("activeAudio", activeAudio)
        put("capabilities", JSONArray(capabilities))
    }

    companion object {
        fun fromJson(o: JSONObject): FusionDevice {
            val capsArr = o.optJSONArray("capabilities")
            val caps = buildList {
                if (capsArr != null) {
                    for (i in 0 until capsArr.length()) add(capsArr.optString(i))
                }
            }
            return FusionDevice(
                id = o.optString("id", ""),
                name = o.optString("name", "未命名设备"),
                type = o.optString("type", "iot"),
                online = o.optBoolean("online", true),
                battery = o.optInt("battery", -1),
                activeAudio = o.optBoolean("activeAudio", false),
                capabilities = caps
            )
        }
    }
}

/** 融合设备快照（手机 → 手表） */
data class FusionSnapshot(
    val phoneName: String,
    val phoneBattery: Int,
    val fusionHookActive: Boolean,
    val devices: List<FusionDevice>,
    val mediaPlaying: Boolean = false,
    val mediaTitle: String = "",
    val mediaArtist: String = "",
    val mediaApp: String = "",
    val phoneIp: String = "",
    val mediaArtB64: String = "",
    val mediaPositionMs: Long = 0L,
    val mediaDurationMs: Long = 0L,
    val mediaUpdatedAt: Long = 0L,
    val phoneVolumePct: Int = -1
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("phoneName", phoneName)
        put("phoneBattery", phoneBattery)
        put("fusionHookActive", fusionHookActive)
        put("devices", JSONArray().apply { devices.forEach { put(it.toJson()) } })
        put("mediaPlaying", mediaPlaying)
        put("mediaTitle", mediaTitle)
        put("mediaArtist", mediaArtist)
        put("mediaApp", mediaApp)
        if (phoneIp.isNotBlank()) put("phoneIp", phoneIp)
        if (mediaArtB64.isNotBlank()) put("mediaArtB64", mediaArtB64)
        if (mediaPositionMs > 0L) put("mediaPositionMs", mediaPositionMs)
        if (mediaDurationMs > 0L) put("mediaDurationMs", mediaDurationMs)
        if (mediaUpdatedAt > 0L) put("mediaUpdatedAt", mediaUpdatedAt)
        if (phoneVolumePct in 0..100) put("phoneVolumePct", phoneVolumePct)
    }

    companion object {
        fun fromJson(raw: String): FusionSnapshot? = try {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("devices")
            val list = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(FusionDevice.fromJson(it)) }
                    }
                }
            }
            FusionSnapshot(
                phoneName = o.optString("phoneName", "小米手机"),
                phoneBattery = o.optInt("phoneBattery", -1),
                fusionHookActive = o.optBoolean("fusionHookActive", false),
                devices = list,
                mediaPlaying = o.optBoolean("mediaPlaying", false),
                mediaTitle = o.optString("mediaTitle", ""),
                mediaArtist = o.optString("mediaArtist", ""),
                mediaApp = o.optString("mediaApp", ""),
                phoneIp = o.optString("phoneIp", ""),
                mediaArtB64 = o.optString("mediaArtB64", ""),
                mediaPositionMs = o.optLong("mediaPositionMs", 0L),
                mediaDurationMs = o.optLong("mediaDurationMs", 0L),
                mediaUpdatedAt = o.optLong("mediaUpdatedAt", 0L),
                phoneVolumePct = o.optInt("phoneVolumePct", -1)
            )
        } catch (_: Throwable) {
            null
        }
    }
}

/** 手表状态上报（手表 → 手机，供真·小米融合设备中心注入显示） */
data class WatchStatusPayload(
    val did: String,
    val name: String,
    val model: String,
    val mac: String,
    val battery: Int,
    val charging: Boolean,
    val budsName: String = "",
    val budsBatteryL: Int = -1,
    val budsBatteryR: Int = -1,
    val budsBatteryC: Int = -1
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("did", did)
        put("name", name)
        put("model", model)
        put("mac", mac)
        put("battery", battery)
        put("charging", charging)
        put("budsName", budsName)
        put("budsBatteryL", budsBatteryL)
        put("budsBatteryR", budsBatteryR)
        put("budsBatteryC", budsBatteryC)
    }

    companion object {
        fun fromJson(raw: String): WatchStatusPayload? = try {
            val o = JSONObject(raw)
            WatchStatusPayload(
                did = o.optString("did", "gw_contact_watch"),
                name = o.optString("name", "Galaxy Watch"),
                model = o.optString("model", "SM-L300"),
                mac = o.optString("mac", ""),
                battery = o.optInt("battery", -1),
                charging = o.optBoolean("charging", false),
                budsName = o.optString("budsName", ""),
                budsBatteryL = o.optInt("budsBatteryL", -1),
                budsBatteryR = o.optInt("budsBatteryR", -1),
                budsBatteryC = o.optInt("budsBatteryC", -1)
            )
        } catch (_: Throwable) {
            null
        }
    }
}

/** 双向短信桥接记录（手机小米短信 content://sms <-> 手表原版 Google 短信 content://sms） */
data class SmsRecord(
    val id: String,
    val address: String,
    val contactName: String = "",
    val body: String,
    val date: Long = System.currentTimeMillis(),
    val box: Int = BOX_INBOX // 1=inbox(收件箱), 2=sent(已发送)
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("address", address)
        if (contactName.isNotBlank()) put("contactName", contactName)
        put("body", body)
        put("date", date)
        put("box", box)
    }

    companion object {
        const val BOX_INBOX = 1
        const val BOX_SENT = 2

        fun fromJson(o: JSONObject): SmsRecord? {
            val addr = o.optString("address", "").trim()
            val body = o.optString("body", "")
            if (addr.isBlank() || body.isBlank()) return null
            val date = o.optLong("date", System.currentTimeMillis())
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: "${addr}_${date}_${body.hashCode()}"
            return SmsRecord(
                id = id,
                address = addr,
                contactName = o.optString("contactName", ""),
                body = body,
                date = date,
                box = o.optInt("box", BOX_INBOX)
            )
        }

        fun listToJson(items: List<SmsRecord>): JSONObject = JSONObject().apply {
            put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
        }

        fun listFromJson(raw: String): List<SmsRecord> = try {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("items")
            buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { fromJson(it)?.let(::add) }
                    }
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }
}

/** 手表原版 Google 短信发信请求 */
data class SmsSendRequest(
    val reqId: String,
    val address: String,
    val body: String,
    val time: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("reqId", reqId)
        put("address", address)
        put("body", body)
        put("time", time)
    }

    companion object {
        fun fromJson(raw: String): SmsSendRequest? {
            return try {
                val o = JSONObject(raw)
                val addr = o.optString("address", "").trim()
                val body = o.optString("body", "")
                if (addr.isBlank() || body.isBlank()) return null
                SmsSendRequest(
                    reqId = o.optString("reqId", System.currentTimeMillis().toString()),
                    address = addr,
                    body = body,
                    time = o.optLong("time", System.currentTimeMillis())
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}

/** 手机发信回执 */
data class SmsSendResult(
    val reqId: String,
    val ok: Boolean,
    val error: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("reqId", reqId)
        put("ok", ok)
        if (error.isNotBlank()) put("error", error)
    }

    companion object {
        fun fromJson(raw: String): SmsSendResult? = try {
            val o = JSONObject(raw)
            SmsSendResult(
                reqId = o.optString("reqId", ""),
                ok = o.optBoolean("ok", false),
                error = o.optString("error", "")
            )
        } catch (_: Throwable) {
            null
        }
    }
}
