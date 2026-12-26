package dev.watchcontact.phone.service

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 手机端纯被动蓝牙触发器：
 * 平时不主动找手表，只有当系统蓝牙连上三星手表（ACL_CONNECTED）时才自动激活 PhoneLinkService。
 */
class PhoneBluetoothTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            try { PhoneLinkService.start(context.applicationContext) } catch (_: Throwable) {}
            return
        }
        if (intent.action == RoutinesTransportSync.ACTION_WATCH_MODE_EVENT) {
            val path = intent.getStringExtra("path").orEmpty()
            val json = intent.getStringExtra("json").orEmpty()
            RoutinesTransportSync.handleWatchModeEvent(context.applicationContext, path, json)
            return
        }
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val dev = try {
            if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
        } catch (_: Throwable) {
            null
        } ?: return

        val name = try { dev.name.orEmpty() } catch (_: SecurityException) { "" }
        val major = try { dev.bluetoothClass?.majorDeviceClass } catch (_: SecurityException) { null }
        val isWatch = major == BluetoothClass.Device.Major.WEARABLE ||
            name.contains("Galaxy Watch", ignoreCase = true) ||
            name.contains("Watch", ignoreCase = true) ||
            name.contains("SM-L", ignoreCase = true) ||
            name.contains("SM-R", ignoreCase = true)
        if (!isWatch) return

        try {
            PhoneLinkService.start(context.applicationContext)
        } catch (_: Throwable) {}
    }
}
