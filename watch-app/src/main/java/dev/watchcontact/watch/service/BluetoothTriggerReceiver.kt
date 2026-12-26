package dev.watchcontact.watch.service

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 纯被动蓝牙事件触发器（零主动扫描、零后台轮询）：
 * - 仅在蓝牙耳机真正连入（A2DP / HFP / LE Audio STATE_CONNECTED）时才拉起 HeadsetBridgeService；
 * - 仅在手机蓝牙 ACL 连入时唤醒 ContactLinkService 接入手机；
 * - 开机时不盲目拉起耳机服务，避免无耳机常驻耗电。
 */
class BluetoothTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        try {
            when (action) {
                "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED",
                "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED",
                "android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED" -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        HeadsetBridgeService.start(context, refresh = true)
                    }
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val dev = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val major = try { dev?.bluetoothClass?.majorDeviceClass } catch (_: SecurityException) { null }
                    if (major == BluetoothClass.Device.Major.AUDIO_VIDEO) {
                        HeadsetBridgeService.start(context, refresh = true)
                    } else {
                        ContactLinkService.start(context, ContactLinkService.ACTION_PHONE_ACL_CONNECTED)
                    }
                }
                Intent.ACTION_BOOT_COMPLETED -> {
                    ContactLinkService.start(context)
                }
            }
        } catch (_: Throwable) {}
    }
}
