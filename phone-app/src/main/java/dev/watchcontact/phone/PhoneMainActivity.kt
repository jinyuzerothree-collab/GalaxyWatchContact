package dev.watchcontact.phone

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.core.view.WindowCompat
import dev.watchcontact.phone.ui.theme.ContactOneUiTokens
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.watchcontact.phone.hook.PhoneHookSelfStatus
import dev.watchcontact.phone.service.PhoneLinkHub
import dev.watchcontact.phone.service.PhoneLinkService
import dev.watchcontact.phone.service.PhoneSmsBridge
import dev.watchcontact.phone.service.PhoneStateProvider
import dev.watchcontact.phone.ui.theme.PhoneContactTheme
import dev.watchcontact.protocol.ContactProtocol
import dev.watchcontact.protocol.IslandCard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Galaxy Watch Contact 手机端主界面（对齐 Galaxy Watch Better 手机伴侣 Material 3 设计体系）：
 * - EdgeToEdge + Dynamic Color + CenterAlignedTopAppBar + 3 栏 NavigationBar（概览 / 联调 / 诊断）
 * - ElevatedCard(24.dp) + 48dp 状态圆标 + 实时权限状态胶囊 + 一键联调面板
 */
class PhoneMainActivity : ComponentActivity() {

    private val refreshTick = mutableIntStateOf(0)

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        PhoneLinkService.start(this)
        refreshTick.intValue++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
        }
        super.onCreate(savedInstanceState)
        requestBtIfNeeded()
        PhoneLinkService.start(this)

        setContent {
            PhoneContactTheme {
                PhoneContactAppRoot(
                    activity = this,
                    externalTick = refreshTick.intValue,
                    onRequestSmsPerms = { requestSmsAndContactsPermissions() },
                    onRequestBtPerms = { requestBtIfNeeded(force = true) }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshTick.intValue++
    }

    private fun requestSmsAndContactsPermissions() {
        permLauncher.launch(
            arrayOf(
                Manifest.permission.SEND_SMS,
                Manifest.permission.READ_SMS,
                Manifest.permission.RECEIVE_SMS,
                Manifest.permission.READ_CONTACTS
            )
        )
    }

    private fun requestBtIfNeeded(force: Boolean = false) {
        val missing = buildList {
            if (Build.VERSION.SDK_INT >= 31 &&
                (force || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            ) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33 &&
                (force || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            ) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            permLauncher.launch(missing.toTypedArray())
        }
    }
}

private data class PhoneDashboardSnapshot(
    val watchConnected: Boolean,
    val watchName: String,
    val watchMac: String,
    val watchBattery: Int,
    val lanConnected: Boolean,
    val hookActive: Boolean,
    val overlayGranted: Boolean,
    val notifListenerGranted: Boolean,
    val a11yGranted: Boolean,
    val smsGranted: Boolean,
    val btGranted: Boolean,
    val unlockEnabled: Boolean,
    val superIslandEnabled: Boolean,
    val dndSyncEnabled: Boolean,
    val alarmSyncEnabled: Boolean,
    val connectPopupEnabled: Boolean
)

private fun readDashboard(activity: PhoneMainActivity): PhoneDashboardSnapshot {
    val pkg = activity.packageName
    val enabledNotif = Settings.Secure.getString(activity.contentResolver, "enabled_notification_listeners").orEmpty()
    val enabledA11y = Settings.Secure.getString(activity.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
    val btOk = if (Build.VERSION.SDK_INT >= 31) {
        activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else true
    val smsOk = activity.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED &&
        activity.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
    return PhoneDashboardSnapshot(
        watchConnected = PhoneLinkHub.watchConnected,
        watchName = PhoneLinkHub.connectedWatchName.ifBlank { "Galaxy Watch" },
        watchMac = PhoneLinkHub.connectedWatchMac,
        watchBattery = PhoneLinkHub.lastWatchBattery,
        lanConnected = PhoneLinkHub.lanConnected,
        hookActive = PhoneHookSelfStatus.isModuleActive(),
        overlayGranted = Settings.canDrawOverlays(activity),
        notifListenerGranted = enabledNotif.contains(pkg),
        a11yGranted = enabledA11y.contains(pkg),
        smsGranted = smsOk,
        btGranted = btOk,
        unlockEnabled = PhoneStateProvider.isWatchUnlockEnabled(activity),
        superIslandEnabled = PhoneStateProvider.isFeatureEnabled(activity, PhoneStateProvider.KEY_SUPER_ISLAND, true),
        dndSyncEnabled = PhoneStateProvider.isFeatureEnabled(activity, PhoneStateProvider.KEY_DND_SYNC, true),
        alarmSyncEnabled = PhoneStateProvider.isFeatureEnabled(activity, PhoneStateProvider.KEY_ALARM_SYNC, true),
        connectPopupEnabled = PhoneStateProvider.isFeatureEnabled(activity, PhoneStateProvider.KEY_CONNECT_POPUP, true)
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhoneContactAppRoot(
    activity: PhoneMainActivity,
    externalTick: Int,
    onRequestSmsPerms: () -> Unit,
    onRequestBtPerms: () -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var snap by remember { mutableStateOf(readDashboard(activity)) }
    var ringingWatch by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    fun toast(msg: String) {
        scope.launch { snackbar.showSnackbar(msg) }
    }

    LaunchedEffect(externalTick) {
        snap = readDashboard(activity)
        while (true) {
            delay(2_500L)
            snap = readDashboard(activity)
        }
    }

    val tabTitle = when (selectedTab) {
        0 -> "Galaxy Watch Contact"
        1 -> "实况与联调"
        else -> "链路诊断"
    }

    // 100% 对齐 WatchBetter Companion 沉浸全面屏 + One UI 7/8 轻盈顶栏 + 底部磨砂白悬浮胶囊导航栏
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = tabTitle,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 2.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (snap.watchConnected) ContactOneUiTokens.Green else Color(0xFF9CA3AF)
                                )
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (snap.watchConnected) "手表直连" else "等待连接",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
            when (selectedTab) {
                0 -> OverviewTab(
                    snap = snap,
                    ringingWatch = ringingWatch,
                    onStartService = {
                        PhoneLinkService.start(activity)
                        snap = readDashboard(activity)
                        toast("互联服务端已启动（通知栏常驻）")
                    },
                    onToggleRingWatch = {
                        // 直接走互联通道在手表端拉起三星原生 FindMyWatch 全屏响铃页，不再跳转手机端三星穿戴首页
                        val next = !ringingWatch
                        val sent = PhoneLinkHub.sendFindWatch(next)
                        if (sent || !next) {
                            ringingWatch = next
                            toast(
                                if (next) "已直连拉起手表三星原生查找响铃（再次点击停止）"
                                else "已向手表发送停止响铃"
                            )
                        } else {
                            toast("手表当前未连接")
                        }
                    },
                    onToggleUnlock = { enabled ->
                        PhoneStateProvider.setWatchUnlockEnabled(activity, enabled)
                        snap = readDashboard(activity)
                        toast(if (enabled) "手表靠近自动解锁已开启" else "手表靠近自动解锁已关闭")
                    },
                    onToggleFeature = { key, label, enabled ->
                        PhoneStateProvider.setFeatureEnabled(activity, key, enabled)
                        snap = readDashboard(activity)
                        toast(if (enabled) "${label}已开启" else "${label}已关闭")
                    },
                    onOpenOverlay = {
                        activity.startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${activity.packageName}"))
                        )
                    },
                    onOpenNotifListener = {
                        activity.startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
                    },
                    onOpenA11y = {
                        activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onRequestBtPerms = onRequestBtPerms
                )
                1 -> DebugLabTab(
                    watchConnected = snap.watchConnected,
                    ringingWatch = ringingWatch,
                    onSendParcelTest = {
                        val sent = PhoneLinkHub.sendCard(
                            IslandCard(
                                id = "parcel_test_212783",
                                type = "parcel",
                                pkg = "sms",
                                title = "取件码 212783",
                                text = "【极兔快递】凭 212783 去菜鸟驿站取快递",
                                steps = listOf("已下单", "运输中", "派送中", "待取件", "已取件"),
                                stepIndex = 4,
                                stepTotal = 5,
                                progressPercent = 85,
                                code = "212783",
                                brand = "cainiao",
                                subTitle = "菜鸟驿站 · 极兔快递",
                                highlightText = "取件码 212783",
                                islandSummary = "取件码 212783",
                                fromFocus = true
                            )
                        )
                        toast(if (sent) "已推送快递取件码实况窗到手表" else "手表未连接，已缓存待补发")
                    },
                    onSendSmsTest = {
                        val sent = PhoneLinkHub.sendCard(
                            IslandCard(
                                id = "sms_test_482916",
                                type = "smscode",
                                pkg = "sms",
                                title = "测试验证码",
                                text = "【生态互联】您的验证码为 482916，90 秒内有效。",
                                code = "482916",
                                fromFocus = true
                            )
                        )
                        toast(if (sent) "已推送测试验证码到手表实况窗" else "手表未连接，已缓存待补发")
                    },
                    onSendNavDriveTest = {
                        val sent = PhoneLinkHub.sendCard(
                            IslandCard(
                                id = "nav_live_com.autonavi.minimap",
                                type = "nav",
                                pkg = "com.autonavi.minimap",
                                title = "前方 200 米左转",
                                text = "进入 深南大道 · 剩余 3.4 公里 · 预计 12 分钟",
                                brand = "amap_drive",
                                accentColor = "#00B86B",
                                highlightText = "前方 200 米左转",
                                subTitle = "进入 深南大道",
                                islandSummary = "200m 左转",
                                etaMinutes = 12,
                                distance = "3.4公里",
                                fromFocus = true
                            )
                        )
                        toast(if (sent) "已推送驾车导航实况窗到手表" else "手表未连接，已缓存待补发")
                    },
                    onSendNavTransitTest = {
                        val sent = PhoneLinkHub.sendCard(
                            IslandCard(
                                id = "nav_live_com.autonavi.minimap",
                                type = "nav",
                                pkg = "com.autonavi.minimap",
                                title = "下一站 科技园",
                                text = "当前 地铁2号线 · 3站后 高新园下车 · 约8分钟 · 换乘 地铁11号线",
                                brand = "amap_transit",
                                accentColor = "#2997FF",
                                highlightText = "下一站 科技园",
                                subTitle = "地铁2号线",
                                islandSummary = "2号线·3站下",
                                etaMinutes = 8,
                                fromFocus = true
                            )
                        )
                        toast(if (sent) "已推送地铁换乘导航到手表实况窗" else "手表未连接，已缓存待补发")
                    },
                    onSendFoodIsland = {
                        val sent = PhoneLinkHub.sendCard(
                            IslandCard(
                                id = "food_test",
                                type = "food",
                                pkg = "com.sankuai.meituan",
                                title = "霸王茶姬 · 万象城店",
                                text = "骑手正在配送中，距您 500 米，预计 8 分钟送达",
                                steps = listOf("已下单", "商家出餐", "骑手取餐", "骑手配送中", "已送达"),
                                stepIndex = 4,
                                stepTotal = 5,
                                etaMinutes = 8,
                                brand = "meituan",
                                subTitle = "霸王茶姬 · 万象城店",
                                distance = "距您 500m",
                                fromFocus = true
                            )
                        )
                        toast(if (sent) "已推送美团外卖到手表实况窗" else "手表未连接，已缓存待补发")
                    },
                    onSendRideIsland = {
                        val sent = PhoneLinkHub.sendCard(
                            IslandCard(
                                id = "ride_test",
                                type = "ride",
                                pkg = "com.sdu.didi.psnger",
                                title = "白色 · 比亚迪汉 EV",
                                text = "司机距您 400 米，预计 3 分钟到达上车点",
                                steps = listOf("呼叫中", "已接单", "赶往中", "已到达", "行程中"),
                                stepIndex = 3,
                                stepTotal = 5,
                                etaMinutes = 3,
                                brand = "didi",
                                subTitle = "白色 · 比亚迪汉 EV",
                                plate = "京AD·88612",
                                distance = "距您 400m",
                                fromFocus = true
                            )
                        )
                        toast(if (sent) "已推送滴滴打车（带车牌）到手表" else "手表未连接，已缓存待补发")
                    },
                    onToggleRingWatch = {
                        val next = !ringingWatch
                        val sent = PhoneLinkHub.sendFindWatch(next)
                        if (sent || !next) {
                            ringingWatch = next
                            toast(if (next) "已向手表发送响铃查找" else "已向手表发送停止响铃")
                        } else {
                            toast("手表当前未连接")
                        }
                    },
                    onPreviewConnectPopup = {
                        dev.watchcontact.phone.service.WatchConnectPopup.show(
                            activity,
                            snap.watchName,
                            if (snap.watchBattery in 0..100) snap.watchBattery else 86
                        )
                    },
                    onPreviewUnlockIsland = {
                        dev.watchcontact.phone.service.WatchConnectPopup.showUnlockIsland(
                            activity,
                            snap.watchName
                        )
                        toast("已触发手表解锁灵动岛测试")
                    },
                    onSendVoipCallTest = {
                        val sent = PhoneLinkHub.sendSystemSync(
                            "voip_caller",
                            org.json.JSONObject().apply {
                                put("name", "微信语音 · 张三")
                                put("pkg", "com.tencent.mm")
                                put("ts", System.currentTimeMillis())
                                put("is_test", true)
                            }
                        )
                        toast(
                            if (sent) "已向手表推送来电测试「微信语音 · 张三」（并写入 10000 替换缓存）"
                            else "手表未连接，请先确认互联已连接"
                        )
                    }
                )
                else -> DiagnosticsTab(snap = snap)
            }
        }
        }

        // 悬浮 One UI 磨砂白胶囊导航栏（100% 复用 WatchBetter Companion 风格）
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
            shadowElevation = 8.dp
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val tabs = listOf(
                    Triple(0, "概览", Icons.Rounded.Home),
                    Triple(1, "联调", Icons.Rounded.Build),
                    Triple(2, "诊断", Icons.Rounded.Info)
                )
                tabs.forEach { (idx, label, icon) ->
                    val sel = selectedTab == idx
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                else Color.Transparent
                            )
                            .clickable { selectedTab = idx }
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = label,
                            tint = if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                        if (sel) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 84.dp)
        )
    }
}

@Composable
private fun OverviewTab(
    snap: PhoneDashboardSnapshot,
    ringingWatch: Boolean,
    onStartService: () -> Unit,
    onToggleRingWatch: () -> Unit,
    onToggleUnlock: (Boolean) -> Unit,
    onToggleFeature: (String, String, Boolean) -> Unit,
    onOpenOverlay: () -> Unit,
    onOpenNotifListener: () -> Unit,
    onOpenA11y: () -> Unit,
    onRequestBtPerms: () -> Unit
) {
    var showDevDialog by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val versionName = remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull().orEmpty().ifBlank { "1.0.0" }
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 108.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. 顶部 Hero 手表互联状态卡（对齐 WatchBetter WatchConnectionHeroCard）
        item {
            val badgeColor = when {
                !snap.btGranted -> MaterialTheme.colorScheme.error
                snap.watchConnected -> Color(0xFF16A34A)
                else -> MaterialTheme.colorScheme.primary
            }
            val badgeIcon = when {
                !snap.btGranted -> Icons.Rounded.Warning
                snap.watchConnected -> Icons.Rounded.CheckCircle
                else -> Icons.Rounded.Phone
            }
            val title = when {
                !snap.btGranted -> "缺少蓝牙连接权限"
                snap.watchConnected -> "已连接 · ${snap.watchName}"
                else -> "监听中 · 等待手表连入"
            }
            val subtitle = when {
                !snap.btGranted -> "请授予「附近设备」权限以建立专属 RFCOMM 通道"
                snap.watchConnected -> {
                    val bat = if (snap.watchBattery in 0..100) "手表电量 ${snap.watchBattery}% · " else ""
                    val lan = if (snap.lanConnected) "局域网高速通道已就绪" else "低功耗蓝牙通道在线"
                    "$bat$lan"
                }
                else -> "专属 UUID 通道已监听，手表亮屏自动秒连"
            }

            ElevatedCard(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(badgeColor.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = badgeIcon,
                                contentDescription = null,
                                tint = badgeColor,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (snap.watchConnected && snap.watchBattery in 0..100) {
                            StatusPill(text = "${snap.watchBattery}%", ok = true)
                        }
                    }

                    Spacer(Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (!snap.btGranted) {
                            Button(
                                onClick = onRequestBtPerms,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("授予蓝牙权限")
                            }
                        } else {
                            FilledTonalButton(
                                onClick = onStartService,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("启动/保活")
                            }
                            OutlinedButton(
                                onClick = onToggleRingWatch,
                                enabled = snap.watchConnected || ringingWatch,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Rounded.Notifications, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (ringingWatch) "停止响铃" else "查找手表")
                            }
                        }
                    }
                }
            }
        }

        // 2. 核心功能与 LSPosed 增强控制卡
        item {
            ElevatedCard(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "生态互联与系统增强",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        StatusPill(
                            text = if (snap.hookActive) "LSPosed 已激活" else "LSPosed 未激活",
                            ok = snap.hookActive
                        )
                    }
                    Spacer(Modifier.height(12.dp))

                    FeatureSwitchRow(
                        title = "手表靠近自动解锁手机",
                        subtitle = "走 HyperOS 原厂蓝牙解锁通道（需勾选 SystemUI）",
                        checked = snap.unlockEnabled,
                        onCheckedChange = onToggleUnlock
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    FeatureSwitchRow(
                        title = "HyperOS 手表连接动画弹窗",
                        subtitle = "手表连上小米手机时底部弹出生态连接动画卡片",
                        checked = snap.connectPopupEnabled,
                        onCheckedChange = { onToggleFeature(PhoneStateProvider.KEY_CONNECT_POPUP, "连接动画弹窗", it) }
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    FeatureSwitchRow(
                        title = "小米超级岛同步到手表实时窗",
                        subtitle = "仅同步外卖/打车/快递超级岛，不混入普通聊天消息",
                        checked = snap.superIslandEnabled,
                        onCheckedChange = { onToggleFeature(PhoneStateProvider.KEY_SUPER_ISLAND, "超级岛同步", it) }
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    FeatureSwitchRow(
                        title = "勿扰模式双向同步",
                        subtitle = "手机与手表任一端开关勿扰，另一端秒同步",
                        checked = snap.dndSyncEnabled,
                        onCheckedChange = { onToggleFeature(PhoneStateProvider.KEY_DND_SYNC, "勿扰模式同步", it) }
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    FeatureSwitchRow(
                        title = "小米闹钟响铃联动手表",
                        subtitle = "手机闹钟响起时手表震动提醒并支持远程关闭",
                        checked = snap.alarmSyncEnabled,
                        onCheckedChange = { onToggleFeature(PhoneStateProvider.KEY_ALARM_SYNC, "闹钟联动", it) }
                    )
                }
            }
        }

        // 3. 权限引导卡（点击直达系统设置页）
        item {
            ElevatedCard(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(vertical = 14.dp)) {
                    Text(
                        text = "必要权限配置",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                    )
                    PermissionRow(
                        title = "悬浮窗权限",
                        subtitle = "用于手表屏幕共享 1:1 实时弹窗",
                        granted = snap.overlayGranted,
                        onClick = onOpenOverlay
                    )
                    PermissionRow(
                        title = "通知使用权",
                        subtitle = "用于抓取小米超级岛焦点通知与普通通知",
                        granted = snap.notifListenerGranted,
                        onClick = onOpenNotifListener
                    )
                    PermissionRow(
                        title = "无障碍服务",
                        subtitle = "用于三星手表相机控制器取景与快门遥控",
                        granted = snap.a11yGranted,
                        onClick = onOpenA11y
                    )
                }
            }
        }

        // 4. 开发者详情卡（对齐 Galaxy WatchBetter Companion）
        item {
            ElevatedCard(
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showDevDialog = true }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(ContactOneUiTokens.Emerald.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Star,
                            contentDescription = null,
                            tint = ContactOneUiTokens.Emerald
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "开发者详情",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Galaxy Watch Contact · v$versionName · 酷安 @雪糕Ovo",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    if (showDevDialog) {
        AlertDialog(
            onDismissRequest = { showDevDialog = false },
            title = { Text("Galaxy Watch Contact") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("版本：v$versionName", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text("开发者：酷安 @雪糕Ovo", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "生态互联伴侣 · 对齐 Galaxy WatchBetter One UI 7/8 设计语言。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showDevDialog = false }) { Text("知道了") }
            }
        )
    }
}

@Composable
private fun DebugLabTab(
    watchConnected: Boolean,
    ringingWatch: Boolean,
    onSendParcelTest: () -> Unit,
    onSendSmsTest: () -> Unit,
    onSendNavDriveTest: () -> Unit,
    onSendNavTransitTest: () -> Unit,
    onSendFoodIsland: () -> Unit,
    onSendRideIsland: () -> Unit,
    onToggleRingWatch: () -> Unit,
    onPreviewConnectPopup: () -> Unit,
    onPreviewUnlockIsland: () -> Unit,
    onSendVoipCallTest: () -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 108.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            ElevatedCard(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "手表实况窗全类型手动测试",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (watchConnected) "手表在线，点击按钮立即推到手表表盘底部实况窗" else "手表当前未连接，发送后将在重连时补发",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ActionRowButton("测试快递取件码实况窗（212783）", Icons.Rounded.PlayArrow, onSendParcelTest)
                    ActionRowButton("测试短信验证码实况窗（482916）", Icons.Rounded.Notifications, onSendSmsTest)
                    ActionRowButton("测试驾车转向导航（200m 左转）", Icons.Rounded.PlayArrow, onSendNavDriveTest)
                    ActionRowButton("测试地铁换乘导航（2号线→11号线）", Icons.Rounded.PlayArrow, onSendNavTransitTest)
                    ActionRowButton("测试美团外卖实况窗", Icons.Rounded.PlayArrow, onSendFoodIsland)
                    ActionRowButton("测试滴滴打车实况窗（带车牌）", Icons.Rounded.PlayArrow, onSendRideIsland)
                    ActionRowButton("测试微信语音 / 腾讯会议来电（替换 10000）", Icons.Rounded.Phone, onSendVoipCallTest)
                }
            }
        }

        item {
            ElevatedCard(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "手机端弹窗与查找手动测试",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    ActionRowButton("测试 HyperOS 手表连接弹窗 + 灵动岛", Icons.Rounded.PlayArrow, onPreviewConnectPopup)
                    ActionRowButton("测试手表靠近解锁手机灵动岛", Icons.Rounded.PlayArrow, onPreviewUnlockIsland)
                    ActionRowButton(
                        if (ringingWatch) "停止三星手表响铃" else "响铃查找三星手表",
                        Icons.Rounded.Notifications,
                        onToggleRingWatch
                    )
                }
            }
        }
    }
}

@Composable
private fun DiagnosticsTab(snap: PhoneDashboardSnapshot) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 108.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            ElevatedCard(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Settings, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "通道与模块诊断",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    DiagLine("专属 RFCOMM UUID", ContactProtocol.SPP_UUID.toString())
                    DiagLine("当前手表", if (snap.watchConnected) "${snap.watchName} (${snap.watchMac})" else "未连接")
                    DiagLine("手表电量", if (snap.watchBattery in 0..100) "${snap.watchBattery}%" else "未知")
                    DiagLine("局域网高速通道 :19876", if (snap.lanConnected) "投屏/取景已连接" else "空闲省电待机（按需连接）")
                    DiagLine("LSPosed 模块状态", if (snap.hookActive) "已激活" else "未激活")
                    DiagLine("推荐勾选作用域", "小米互联服务 · 负一屏/安全中心 · 系统界面(SystemUI)")
                }
            }
        }
    }
}

@Composable
private fun FeatureSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(10.dp))
        StatusPill(text = if (granted) "已授权" else "去开启", ok = granted)
    }
}

@Composable
private fun ActionRowButton(label: String, icon: ImageVector, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(text = label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StatusPill(text: String, ok: Boolean) {
    val bg = if (ok) Color(0xFF16A34A).copy(alpha = 0.14f) else Color(0xFFD97706).copy(alpha = 0.16f)
    val fg = if (ok) Color(0xFF16A34A) else Color(0xFFD97706)
    Surface(
        color = bg,
        shape = RoundedCornerShape(999.dp)
    ) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun DiagLine(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
    }
}
