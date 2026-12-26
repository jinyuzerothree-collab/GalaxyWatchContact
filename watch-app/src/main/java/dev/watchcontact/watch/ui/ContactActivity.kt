package dev.watchcontact.watch.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import dev.watchcontact.watch.service.ContactLinkService
import dev.watchcontact.watch.service.HeadsetBridgeService
import dev.watchcontact.watch.state.WatchContactStore
import dev.watchcontact.watch.ui.theme.ContactTheme

/**
 * Galaxy Watch Contact 手表端唯一主入口（Wear OS Compose Material 3）。
 *
 * 全局单一 AppScaffold 承载顶部官方 TimeText，包裹 SwipeDismissableNavHost 支持系统级右滑返回。
 */
class ContactActivity : ComponentActivity() {

    private val pendingOpenCardId = mutableStateOf<String?>(null)
    private val pendingOpenFromNotif = mutableStateOf(false)
    private val pendingOpenCardsList = mutableStateOf(false)
    private val pendingOpenDeviceId = mutableStateOf<String?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        startBackgroundServices()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        extractDeepLink(intent)
        ensurePermissionsAndStart()

        setContent {
            ContactTheme {
                ContactNavApp(
                    pendingCardId = pendingOpenCardId.value,
                    openedFromNotification = pendingOpenFromNotif.value,
                    onConsumePendingCard = { pendingOpenCardId.value = null },
                    onFinishToSystem = {
                        pendingOpenFromNotif.value = false
                        finish()
                    },
                    pendingOpenCardsList = pendingOpenCardsList.value,
                    onConsumePendingCardsList = { pendingOpenCardsList.value = false },
                    pendingDeviceId = pendingOpenDeviceId.value,
                    onConsumePendingDevice = { pendingOpenDeviceId.value = null },
                    onStopWatchRing = {
                        ContactLinkService.start(this, ContactLinkService.ACTION_STOP_RING)
                    },
                    onRequestPermissions = { requestMissingPermissions() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        dev.watchcontact.watch.service.WatchLinkClient.probeAliveAndSync(this)
        if (WatchContactStore.state.value.phoneLinked) {
            dev.watchcontact.watch.service.WatchRecorderSync.syncNow(this)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        extractDeepLink(intent)
    }

    private fun extractDeepLink(intent: Intent?) {
        val cardId = intent?.getStringExtra(EXTRA_OPEN_CARD_ID)
        if (!cardId.isNullOrBlank()) {
            // 若从三星生活助手 Now Bar 点入且本地暂未缓存该卡片，按 Intent 携带的详情即时合成，确保 100% 展示详细数据
            val nbPrimary = intent.getStringExtra("nowbar_primary")
            if (!nbPrimary.isNullOrBlank() && WatchContactStore.state.value.cards.none { it.id == cardId }) {
                val nbType = intent.getStringExtra("nowbar_type") ?: "ride"
                val nbSecondary = intent.getStringExtra("nowbar_secondary").orEmpty()
                val nbPill = intent.getStringExtra("nowbar_pill").orEmpty()
                val nbIcon = intent.getStringExtra("nowbar_icon_b64").orEmpty()
                val accentInt = intent.getIntExtra("nowbar_accent", 0xFF3B82F6.toInt())
                val accentHex = String.format("#%06X", 0xFFFFFF and accentInt)
                WatchContactStore.upsertCard(
                    dev.watchcontact.protocol.IslandCard(
                        id = cardId,
                        pkg = "com.samsung.android.app.sreminder",
                        type = nbType,
                        title = nbPrimary,
                        text = nbSecondary.ifBlank { nbPill },
                        subTitle = nbPill,
                        fromFocus = true,
                        accentColor = accentHex,
                        iconB64 = nbIcon,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
            pendingOpenFromNotif.value = intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)
            pendingOpenCardId.value = cardId
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_CARDS_LIST, false) == true) {
            pendingOpenFromNotif.value = false
            pendingOpenCardsList.value = true
        }
        val devId = intent?.getStringExtra(EXTRA_OPEN_DEVICE_ID)
        if (!devId.isNullOrBlank()) {
            pendingOpenDeviceId.value = devId
        }
    }

    private fun ensurePermissionsAndStart() {
        val missing = collectMissingPermissions()
        if (missing.isEmpty()) {
            startBackgroundServices()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun requestMissingPermissions() {
        val missing = collectMissingPermissions()
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            startBackgroundServices()
        }
    }

    private fun collectMissingPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun startBackgroundServices() {
        try {
            ContactLinkService.start(this)
            HeadsetBridgeService.start(this)
        } catch (_: Throwable) {}
    }

    companion object {
        const val EXTRA_OPEN_CARD_ID = "open_card_id"
        const val EXTRA_OPEN_CARDS_LIST = "open_cards_list"
        const val EXTRA_FROM_NOTIFICATION = "from_notification"
        const val EXTRA_OPEN_DEVICE_ID = "open_device_id"
    }
}

object ContactRoutes {
    const val HOME = "home"
    const val DEVICE = "device/{deviceId}"
    const val CARDS = "cards"
    const val CARD_DETAIL = "card_detail/{cardId}"
    const val TOOLS = "tools"
    const val STATUS = "status"

    fun device(deviceId: String) = "device/${Uri.encode(deviceId)}"
    fun cardDetail(cardId: String) = "card_detail/${Uri.encode(cardId)}"
}

@Composable
fun ContactNavApp(
    pendingCardId: String? = null,
    openedFromNotification: Boolean = false,
    onConsumePendingCard: () -> Unit = {},
    onFinishToSystem: () -> Unit = {},
    pendingOpenCardsList: Boolean = false,
    onConsumePendingCardsList: () -> Unit = {},
    pendingDeviceId: String? = null,
    onConsumePendingDevice: () -> Unit = {},
    onStopWatchRing: () -> Unit = {},
    onRequestPermissions: () -> Unit = {}
) {
    val navController = rememberSwipeDismissableNavController()
    val uiState by WatchContactStore.state.collectAsState()

    LaunchedEffect(pendingCardId) {
        if (!pendingCardId.isNullOrBlank()) {
            if (openedFromNotification) {
                // 从手表原生通知/实时窗点进来：直接弹掉 HOME，保证右滑返回直达手表通知列表，绝不经过融合控制中心
                navController.navigate(ContactRoutes.cardDetail(pendingCardId)) {
                    popUpTo(ContactRoutes.HOME) { inclusive = true }
                    launchSingleTop = true
                }
            } else {
                val curRoute = navController.currentDestination?.route
                if (curRoute != ContactRoutes.CARDS && curRoute?.startsWith("card_detail/") != true) {
                    navController.navigate(ContactRoutes.CARDS) { launchSingleTop = true }
                }
                navController.navigate(ContactRoutes.cardDetail(pendingCardId)) { launchSingleTop = true }
            }
            onConsumePendingCard()
        }
    }

    LaunchedEffect(pendingOpenCardsList) {
        if (pendingOpenCardsList) {
            navController.navigate(ContactRoutes.CARDS) {
                popUpTo(ContactRoutes.HOME) { inclusive = true }
                launchSingleTop = true
            }
            onConsumePendingCardsList()
        }
    }

    LaunchedEffect(pendingDeviceId) {
        if (!pendingDeviceId.isNullOrBlank()) {
            navController.navigate(ContactRoutes.device(pendingDeviceId)) {
                popUpTo(ContactRoutes.HOME) { inclusive = true }
                launchSingleTop = true
            }
            onConsumePendingDevice()
        }
    }

    val backStackEntry by navController.currentBackStackEntryFlow.collectAsState(initial = null)
    val inFocusFullScreen = backStackEntry?.destination?.route == ContactRoutes.CARD_DETAIL

    // 兜底：若从通知打开详情后退回到了 HOME，立即 finish() 回到手表通知列表
    LaunchedEffect(backStackEntry?.destination?.route, openedFromNotification, pendingCardId) {
        if (openedFromNotification && pendingCardId == null && backStackEntry?.destination?.route == ContactRoutes.HOME) {
            onFinishToSystem()
        }
    }

    AppScaffold(
        timeText = {
            if (!inFocusFullScreen) {
                androidx.wear.compose.material3.TimeText()
            }
        }
    ) {
        SwipeDismissableNavHost(
            navController = navController,
            startDestination = ContactRoutes.HOME
        ) {
            composable(ContactRoutes.HOME) {
                HomeScreen(
                    uiState = uiState,
                    onOpenDevice = { id -> navController.navigate(ContactRoutes.device(id)) },
                    onOpenCards = { navController.navigate(ContactRoutes.CARDS) },
                    onOpenTools = { navController.navigate(ContactRoutes.TOOLS) },
                    onOpenStatus = { navController.navigate(ContactRoutes.STATUS) }
                )
            }
            composable(ContactRoutes.DEVICE) { backStack ->
                val rawId = backStack.arguments?.getString("deviceId").orEmpty()
                val deviceId = Uri.decode(rawId)
                DeviceControlScreen(
                    uiState = uiState,
                    deviceId = deviceId
                )
            }
            composable(ContactRoutes.CARDS) {
                CardsScreen(
                    uiState = uiState,
                    onOpenCard = { cardId -> navController.navigate(ContactRoutes.cardDetail(cardId)) }
                )
            }
            composable(ContactRoutes.CARD_DETAIL) { backStack ->
                val rawId = backStack.arguments?.getString("cardId").orEmpty()
                val cardId = Uri.decode(rawId)
                CardDetailScreen(
                    card = uiState.cards.firstOrNull { it.id == cardId }
                )
            }
            composable(ContactRoutes.TOOLS) {
                ToolsScreen(uiState = uiState)
            }
            composable(ContactRoutes.STATUS) {
                BridgeStatusScreen(
                    uiState = uiState,
                    onRequestPermissions = onRequestPermissions
                )
            }
        }

        // 手机触发响铃找表时弹官方 AlertDialog 供一键静音
        AlertDialog(
            visible = uiState.ringingWatch,
            onDismissRequest = onStopWatchRing,
            icon = { Icon(Icons.Default.NotificationsOff, contentDescription = null) },
            title = { Text("正在响铃查找手表") },
            text = { Text("来自小米手机的查找请求") },
            edgeButton = {
                AlertDialogDefaults.EdgeButton(onClick = onStopWatchRing) {
                    Text("停止响铃")
                }
            }
        )
    }
}
