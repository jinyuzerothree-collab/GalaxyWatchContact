package dev.watchcontact.phone.service

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import dev.watchcontact.protocol.FusionDevice
import java.util.concurrent.ConcurrentHashMap

/**
 * 手机端局域网 mDNS (NsdManager) + 已配对小米音频/生态蓝牙设备兜底发现器：
 * 即使 com.xiaomi.mi_connect_service 尚未完成 Lyra 扫描，也能直接发现同一 Wi-Fi 下的
 * 米家/小米音箱/电视/路由器（_miio._udp / _milink._tcp / _xiaomi._tcp）与蓝牙设备。
 */
object PhoneLanDiscovery {

    private const val TAG = "GWContact/LanDisc"
    private val SERVICE_TYPES = listOf(
        "_miio._udp.",
        "_milink._tcp.",
        "_xiaomi._tcp.",
        "_mi-connect._tcp."
    )

    private val found = ConcurrentHashMap<String, FusionDevice>()
    private val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    @Volatile private var started = false
    @Volatile private var nsd: NsdManager? = null
    @Volatile private var onChanged: (() -> Unit)? = null

    fun snapshot(): List<FusionDevice> = found.values.toList()

    fun start(context: Context, onChanged: () -> Unit) {
        this.onChanged = onChanged
        val appCtx = context.applicationContext
        // 省电模式：不再常驻 4 路 24/7 mDNS 组播扫描（会阻止 Wi-Fi 深度休眠），仅读取系统已配对蓝牙设备缓存
        scanPairedBluetooth(appCtx)
        started = true
    }

    fun refresh(context: Context) {
        scanPairedBluetooth(context.applicationContext)
    }

    fun stop() {
        started = false
        val mgr = nsd
        for (l in listeners) {
            try { mgr?.stopServiceDiscovery(l) } catch (_: Throwable) {}
        }
        listeners.clear()
    }

    private fun scanPairedBluetooth(ctx: Context) {
        try {
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
            val bonded = bm.adapter?.bondedDevices ?: return
            var changed = false
            for (d in bonded) {
                val name = d.name?.trim().orEmpty()
                val addr = d.address?.trim().orEmpty()
                if (name.isBlank() || addr.isBlank()) continue
                if (name.contains("Galaxy Watch", true) || name.contains("SM-L", true)) continue
                val major = d.bluetoothClass?.majorDeviceClass
                val lower = name.lowercase()
                val type = when {
                    lower.contains("sound") || lower.contains("音箱") || lower.contains("speaker") || lower.contains("xiaoai") || lower.contains("小爱") -> "sound"
                    lower.contains("tv") || lower.contains("电视") -> "tv"
                    lower.contains("pad") || lower.contains("平板") -> "pad"
                    lower.contains("buds") || lower.contains("airdots") || lower.contains("耳机") -> "buds"
                    major == BluetoothClass.Device.Major.COMPUTER -> "pc"
                    else -> null
                } ?: continue
                val id = "bt_$addr"
                val dev = FusionDevice(
                    id = id,
                    name = name,
                    type = type,
                    online = true,
                    battery = -1,
                    activeAudio = false,
                    capabilities = defaultCaps(type)
                )
                if (found.put(id, dev) != dev) changed = true
            }
            if (changed) onChanged?.invoke()
        } catch (_: SecurityException) {
        } catch (_: Throwable) {}
    }

    private fun inferType(name: String, svcType: String): String {
        val n = name.lowercase()
        return when {
            n.contains("tv") || n.contains("mitv") || n.contains("电视") -> "tv"
            n.contains("sound") || n.contains("speaker") || n.contains("lx0") || n.contains("s12") || n.contains("xiaoai") || n.contains("小爱") -> "sound"
            n.contains("pad") || n.contains("平板") -> "pad"
            n.contains("book") || n.contains("pc") || n.contains("laptop") || n.contains("mac") -> "pc"
            svcType.contains("milink") -> "tv"
            else -> "iot"
        }
    }

    private fun beautifyName(raw: String): String {
        val clean = raw.substringBefore("_miio").replace('_', ' ').trim()
        return clean.ifBlank { raw }
    }

    private fun defaultCaps(type: String): List<String> = when (type) {
        "sound" -> listOf("media", "audio_handoff")
        "tv" -> listOf("media", "toggle")
        "pad" -> listOf("ring", "media")
        "pc" -> listOf("media")
        "buds" -> listOf("audio_handoff")
        else -> listOf("toggle")
    }
}
