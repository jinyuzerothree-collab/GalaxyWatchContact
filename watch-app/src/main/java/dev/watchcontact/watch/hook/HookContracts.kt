package dev.watchcontact.watch.hook

/**
 * 手表端 LSPosed Hook 与本地桥接服务之间的广播契约常量。
 */
object HookContracts {
    const val WATCH_APP_PKG = "dev.watchcontact.watch"
    const val STATE_PROVIDER_AUTHORITY = "dev.watchcontact.watch.state"
    const val STATE_PROVIDER_URI = "content://dev.watchcontact.watch.state"
    const val METHOD_GET_SNAPSHOT = "get_snapshot"
    const val METHOD_BUDS_COMMAND = "buds_command"
    const val METHOD_CAMERA_COMMAND = "camera_command"

    const val PKG_BUDS = "com.samsung.android.watch.budscontroller"
    const val PKG_BATTERY_TILE = "com.samsung.android.watch.batterytile"
    const val PKG_WEAR_SETTINGS = "com.google.android.apps.wearable.settings"
    const val PKG_SAMSUNG_SYSUI = "com.samsung.android.wearable.sysui"
    const val PKG_WEAR_SYSUI = "com.google.android.apps.wearable.systemui"
    const val PKG_ANDROID_SETTINGS = "com.android.settings"
    const val PKG_ANDROID_SYSUI = "com.android.systemui"
    const val PKG_MI_CAMERA = "com.xiaomi.wear.camera"

    val BUDS_BROADCAST_TARGETS = listOf(
        PKG_BUDS,
        PKG_BATTERY_TILE,
        PKG_WEAR_SETTINGS,
        PKG_SAMSUNG_SYSUI,
        PKG_WEAR_SYSUI,
        PKG_ANDROID_SETTINGS,
        PKG_ANDROID_SYSUI
    )

    // ---- 耳机桥（HeadsetBridgeService <-> BudsControllerHook / BatteryTile / SysUI / Settings） ----
    const val ACTION_BUDS_STATE = "dev.watchcontact.ACTION_BUDS_STATE"
    const val ACTION_BUDS_COMMAND = "dev.watchcontact.ACTION_BUDS_COMMAND"
    const val ACTION_PHONE_BATTERY = "dev.watchcontact.ACTION_PHONE_BATTERY"
    // 三星原生 BatteryTile 接收手表直连耳机电量的官方广播
    const val ACTION_SAMSUNG_TILE_BUDS_DATA = "com.samsung.android.watch.batterytile.BUDS_DATA_CHANGED"
    // 兼容旧版 WatchBetter 电池广播
    const val ACTION_LEGACY_EARBUDS_BATTERY = "com.watchbetter.EARBUDS_BATTERY"

    const val EXTRA_ADDRESS = "address"
    const val EXTRA_NAME = "name"
    const val EXTRA_BRAND = "brand"
    const val EXTRA_CONNECTED = "connected"
    const val EXTRA_LEVEL = "level"
    const val EXTRA_BATTERY_L = "battery_l"
    const val EXTRA_BATTERY_R = "battery_r"
    const val EXTRA_BATTERY_C = "battery_c"
    const val EXTRA_NOISE_MODE = "noise_mode" // "anc" | "off" | "ambient"
    const val EXTRA_SUPPORTS_NOISE = "supports_noise"
    const val EXTRA_SPATIAL_SUPPORTED = "spatial_supported"
    const val EXTRA_SPATIAL_ENABLED = "spatial_enabled"
    const val EXTRA_PHONE_LINKED = "phone_linked"
    const val EXTRA_PHONE_NAME = "phone_name"
    const val EXTRA_PHONE_BATTERY = "phone_battery"

    const val EXTRA_CMD_TYPE = "cmd_type"     // "noise" | "spatial" | "refresh"
    const val EXTRA_CMD_VALUE = "cmd_value"

    // ---- 三星相机控制器桥（SamsungCameraHook <-> ContactLinkService） ----
    const val ACTION_CAMERA_CMD = "dev.watchcontact.ACTION_CAMERA_CMD"
    const val ACTION_CAMERA_STATE = "dev.watchcontact.ACTION_CAMERA_STATE"
    const val ACTION_CAMERA_PREVIEW = "dev.watchcontact.ACTION_CAMERA_PREVIEW"

    const val EXTRA_CAMERA_MSG_ID = "msg_id"
    const val EXTRA_CAMERA_VALUE = "value"
    const val EXTRA_CAMERA_RAW_JSON = "raw_json"
    const val EXTRA_PREVIEW_BYTES = "preview_bytes"
    const val EXTRA_PREVIEW_TYPE = "preview_type"

    // ---- 手表原版 Google 短信 <-> 小米手机短信双向桥 ----
    const val GOOGLE_MESSAGES_PKG = "com.google.android.apps.messaging"
    const val ACTION_WATCH_SMS_SEND = "dev.watchcontact.ACTION_WATCH_SMS_SEND"
    const val ACTION_WATCH_SMS_RESULT = "dev.watchcontact.ACTION_WATCH_SMS_RESULT"

    const val EXTRA_SMS_REQ_ID = "sms_req_id"
    const val EXTRA_SMS_ADDRESS = "sms_address"
    const val EXTRA_SMS_BODY = "sms_body"
    const val EXTRA_SMS_OK = "sms_ok"
    const val EXTRA_SMS_ERROR = "sms_error"
}

/**
 * 供手表端诊断页检测 LSPosed 模块是否已激活（ContactWatchHook 会把 isModuleActive 返回值置 true）。
 */
object HookSelfStatus {
    fun isModuleActive(): Boolean = false
}
