package dev.watchcontact.phone.hook

/**
 * 手机端 LSPosed Hook（com.xiaomi.mi_connect_service）与 PhoneLinkService 之间的广播契约。
 */
object PhoneHookContracts {
    const val PHONE_APP_PKG = "dev.watchcontact.phone"
    const val STATE_PROVIDER_URI = "content://dev.watchcontact.phone.state"
    const val METHOD_GET_WATCH_STATE = "get_watch_state"

    const val MI_CONNECT_PKG = "com.xiaomi.mi_connect_service"
    const val MI_HEALTH_CN_PKG = "com.mi.health"
    const val MI_FITNESS_GLOBAL_PKG = "com.xiaomi.wearable"
    const val MIUI_ASSISTANT_PKG = "com.miui.personalassistant"
    const val MIUI_SECURITY_PKG = "com.miui.securitycenter"
    const val SYSTEMUI_PKG = "com.android.systemui"
    const val SETTINGS_PKG = "com.android.settings"

    val BATTERY_WIDGET_TARGETS = listOf(
        MI_HEALTH_CN_PKG,
        MI_FITNESS_GLOBAL_PKG,
        MIUI_ASSISTANT_PKG,
        MIUI_SECURITY_PKG,
        SYSTEMUI_PKG,
        SETTINGS_PKG,
        "com.xiaomi.bluetooth",
        "com.android.bluetooth"
    )

    // PhoneLinkService -> MiConnectFusionHook：注入/更新/下线三星手表
    const val ACTION_INJECT_WATCH = "dev.watchcontact.phone.ACTION_INJECT_WATCH"
    const val ACTION_QUERY_NEARBY = "dev.watchcontact.phone.ACTION_QUERY_NEARBY"
    // PhoneLinkService -> MiBatteryWidgetHook：推送手表实时电量到小米电量小组件/状态栏
    const val ACTION_WATCH_BATTERY_UPDATE = "dev.watchcontact.phone.ACTION_WATCH_BATTERY_UPDATE"
    const val ACTION_WATCH_UNLOCK_TRIGGER = "dev.watchcontact.phone.ACTION_WATCH_UNLOCK_TRIGGER"

    // MiConnectFusionHook -> PhoneLinkService：回报 Hook 就绪、周边小米生态设备、原生融合中心下发命令
    const val ACTION_FUSION_HOOK_STATUS = "dev.watchcontact.phone.ACTION_FUSION_HOOK_STATUS"
    const val ACTION_NEARBY_DEVICES = "dev.watchcontact.phone.ACTION_NEARBY_DEVICES"
    const val ACTION_FUSION_DOWNLINK_CMD = "dev.watchcontact.phone.ACTION_FUSION_DOWNLINK_CMD"

    const val EXTRA_DID = "did"
    const val EXTRA_NAME = "name"
    const val EXTRA_MAC = "mac"
    const val EXTRA_ONLINE = "online"
    const val EXTRA_BATTERY = "battery"
    const val EXTRA_CHARGING = "charging"
    const val EXTRA_ACTIVE = "active"
    const val EXTRA_DEVICES_JSON = "devices_json"
    const val EXTRA_CALL_TYPE = "call_type"
    const val EXTRA_PAYLOAD = "payload"
}

object PhoneHookSelfStatus {
    fun isModuleActive(): Boolean = false
}
