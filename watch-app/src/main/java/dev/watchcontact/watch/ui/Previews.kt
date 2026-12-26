package dev.watchcontact.watch.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.tooling.preview.devices.WearDevices
import com.hdz.wearcontrol.HeadsetSnapshot
import dev.watchcontact.protocol.FusionDevice
import dev.watchcontact.protocol.IslandCard
import dev.watchcontact.watch.state.WatchUiState
import dev.watchcontact.watch.ui.theme.ContactTheme

private val sampleState = WatchUiState(
    phoneLinked = true,
    phoneName = "Xiaomi 15 Pro",
    phoneBattery = 84,
    phoneFusionHookActive = true,
    fusionDevices = listOf(
        FusionDevice("sound_1", "客厅小爱音箱 Pro", "sound", true, -1, true, listOf("media", "audio_handoff")),
        FusionDevice("tv_1", "小米电视 S Pro", "tv", true, -1, false, listOf("media", "toggle")),
        FusionDevice("pad_1", "Xiaomi Pad 8 Pro", "pad", true, 76, false, listOf("ring", "media"))
    ),
    cards = listOf(
        IslandCard(
            id = "food_1",
            type = "food",
            pkg = "com.sankuai.meituan",
            title = "霸王茶姬 · 万象城店",
            text = "骑手距离你还有 500 米，预计 8 分钟送达",
            steps = listOf("已下单", "商家出餐", "骑手取餐", "骑手配送中", "已送达"),
            stepIndex = 4,
            stepTotal = 5,
            etaMinutes = 8,
            brand = "meituan",
            subTitle = "霸王茶姬 · 万象城店",
            distance = "距您 500m",
            fromFocus = true
        ),
        IslandCard(
            id = "ride_1",
            type = "ride",
            pkg = "com.sdu.didi.psnger",
            title = "白色比亚迪汉",
            text = "司机距上车点 400 米，预计 3 分钟到达",
            steps = listOf("呼叫中", "已接单", "赶往中", "已到达", "行程中"),
            stepIndex = 3,
            stepTotal = 5,
            etaMinutes = 3,
            brand = "didi",
            subTitle = "白色 · 比亚迪汉 EV",
            plate = "京AD·88612",
            distance = "距您 400m",
            fromFocus = true
        ),
        IslandCard(
            id = "sms_1",
            type = "smscode",
            pkg = "sms",
            title = "中国银行",
            text = "【中国银行】您的手机验证码为 482916，5分钟内有效。",
            code = "482916",
            brand = "sms"
        )
    ),
    buds = HeadsetSnapshot(
        connected = true,
        address = "AA:BB:CC:DD:EE:FF",
        name = "Xiaomi Buds 5 Pro",
        left = 92,
        right = 88,
        box = 65,
        noiseMode = 0
    )
)

@Preview(device = WearDevices.LARGE_ROUND, showSystemUi = true, name = "Home Round 227dp")
@Preview(device = WearDevices.SMALL_ROUND, showSystemUi = true, name = "Home Round 192dp")
@Preview(device = WearDevices.SQUARE, showSystemUi = true, name = "Home Square")
@Composable
fun PreviewHomeScreen() {
    ContactTheme {
        AppScaffold {
            HomeScreen(
                uiState = sampleState,
                onOpenDevice = {},
                onOpenCards = {},
                onOpenTools = {},
                onOpenStatus = {},
                onSyncDevices = {}
            )
        }
    }
}

@Preview(device = WearDevices.LARGE_ROUND, showSystemUi = true, name = "Super Island Food Round")
@Preview(device = WearDevices.SQUARE, showSystemUi = true, name = "Super Island Food Square")
@Composable
fun PreviewSuperIslandFoodScreen() {
    ContactTheme {
        AppScaffold {
            CardDetailScreen(card = sampleState.cards[0])
        }
    }
}

@Preview(device = WearDevices.LARGE_ROUND, showSystemUi = true, name = "Super Island Ride Round")
@Composable
fun PreviewSuperIslandRideScreen() {
    ContactTheme {
        AppScaffold {
            CardDetailScreen(card = sampleState.cards[1])
        }
    }
}

@Preview(device = WearDevices.LARGE_ROUND, showSystemUi = true, name = "Super Island SMS Round")
@Composable
fun PreviewCardDetailScreen() {
    ContactTheme {
        AppScaffold {
            CardDetailScreen(card = sampleState.cards.last())
        }
    }
}

@Preview(device = WearDevices.LARGE_ROUND, showSystemUi = true, name = "Tools Round")
@Preview(device = WearDevices.SQUARE, showSystemUi = true, name = "Tools Square")
@Composable
fun PreviewToolsScreen() {
    ContactTheme {
        AppScaffold {
            ToolsScreen(uiState = sampleState)
        }
    }
}

@Preview(device = WearDevices.LARGE_ROUND, showSystemUi = true, name = "Bridge Status Round")
@Preview(device = WearDevices.SQUARE, showSystemUi = true, name = "Bridge Status Square")
@Composable
fun PreviewBridgeStatusScreen() {
    ContactTheme {
        AppScaffold {
            BridgeStatusScreen(uiState = sampleState)
        }
    }
}
