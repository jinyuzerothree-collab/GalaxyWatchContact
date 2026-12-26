package com.hdz.wearcontrol

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.Context

/**
 * 暴露给 dev.watchcontact.watch 的公共桥接入口，避免修改原 wearcontrol Java 驱动包可见性。
 */
data class HeadsetSnapshot(
    val connected: Boolean = false,
    val address: String = "",
    val name: String = "",
    val brand: String = "",
    val left: Int = -1,
    val right: Int = -1,
    val box: Int = -1,
    val noiseMode: Int = -1,
    val caps: Int = 0,
    val spatial: Boolean? = null
) {
    val summaryLevel: Int
        get() = when {
            left >= 0 && right >= 0 -> minOf(left, right)
            left >= 0 -> left
            right >= 0 -> right
            box >= 0 -> box
            else -> -1
        }

    val samsungNoiseControlName: String
        get() = when (noiseMode) {
            TwsClient.MODE_ANC -> "anc"
            TwsClient.MODE_TRANS -> "ambient"
            else -> "off"
        }

    val supportsNoise: Boolean get() = (caps and TwsClient.CAP_NOISE) != 0
    val supportsSpatial: Boolean get() = (caps and TwsClient.CAP_SPATIAL) != 0
}

object HeadsetBridgeAccess {

    private var activeListener: TwsClient.Listener? = null

    fun snapshot(context: Context): HeadsetSnapshot {
        val c = HeadsetController.get(context.applicationContext)
        val s = c.state()
        return HeadsetSnapshot(
            connected = s.connected,
            address = s.address ?: "",
            name = s.name ?: "",
            brand = c.brandName() ?: "",
            left = s.left,
            right = s.right,
            box = s.box,
            noiseMode = s.mode,
            caps = s.caps,
            spatial = s.spatial
        )
    }

    fun attach(context: Context, onUpdate: (HeadsetSnapshot) -> Unit, onError: (String) -> Unit) {
        val c = HeadsetController.get(context.applicationContext)
        activeListener?.let { c.removeListener(it) }
        val listener = object : TwsClient.Listener {
            override fun onConnected(deviceName: String?) = onUpdate(snapshot(context))
            override fun onDisconnected(reason: String?) = onUpdate(snapshot(context))
            override fun onError(msg: String?) {
                if (!msg.isNullOrBlank()) onError(msg)
                onUpdate(snapshot(context))
            }
            override fun onBattery(left: Int, right: Int, box: Int, chargeFlags: Int) = onUpdate(snapshot(context))
            override fun onNoiseMode(mode: Int) = onUpdate(snapshot(context))
            override fun onSpatial(state: Boolean?) = onUpdate(snapshot(context))
            override fun onDeepX(mode: Int?) = onUpdate(snapshot(context))
            override fun onEqualizer(mode: Int?) = onUpdate(snapshot(context))
        }
        activeListener = listener
        c.addListener(listener)
        onUpdate(snapshot(context))
    }

    fun detach(context: Context) {
        val c = HeadsetController.get(context.applicationContext)
        activeListener?.let { c.removeListener(it) }
        activeListener = null
    }

    fun reconnect(context: Context) {
        HeadsetController.get(context.applicationContext).connect(null)
    }

    fun setNoiseControlByName(context: Context, modeName: String) {
        val c = HeadsetController.get(context.applicationContext)
        if ((c.caps() and TwsClient.CAP_NOISE) == 0) return
        val mode = when (modeName.lowercase()) {
            "anc", "noise_canceling", "active" -> TwsClient.MODE_ANC
            "ambient", "trans", "transparency" -> TwsClient.MODE_TRANS
            else -> TwsClient.MODE_OFF
        }
        c.setNoiseMode(mode)
    }

    fun setSpatial(context: Context, enabled: Boolean) {
        HeadsetController.get(context.applicationContext).setSpatial(enabled)
    }

    /** 查询当前通过 A2DP / HFP / LE Audio 连接到手表的非手机蓝牙音频设备（作为私有协议连接失败时的兜底） */
    fun queryConnectedAudioDevices(context: Context, onResult: (List<BluetoothDevice>) -> Unit) {
        AudioConnections.query(context.applicationContext, 0) { devices, _ ->
            val filtered = devices.filter { dev ->
                try {
                    val cls = dev.bluetoothClass
                    val isPhone = cls != null && cls.majorDeviceClass == BluetoothClass.Device.Major.PHONE
                    !isPhone && dev.address != null
                } catch (_: SecurityException) {
                    false
                }
            }
            onResult(filtered)
        }
    }

    fun brandLabelForName(name: String?): String = DriverRegistry.brandLabelForName(name) ?: "蓝牙耳机"
}
