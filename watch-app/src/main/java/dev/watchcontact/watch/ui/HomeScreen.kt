package dev.watchcontact.watch.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.TabletAndroid
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppCard
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListSubHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.watchcontact.protocol.FusionDevice
import dev.watchcontact.watch.service.ContactLinkService
import dev.watchcontact.watch.service.WatchLinkClient
import dev.watchcontact.watch.state.WatchUiState
import dev.watchcontact.watch.ui.layout.rememberWearListPadding

/**
 * 融合中心首页（Wear Material 3 原生风格）：
 * 1. 小米手机互联主卡片（在线状态、电量、融合中心注入状态）
 * 2. 同步自小米融合中心的周边生态设备列表（可点进操控）
 * 3. 核心入口：实时动态（灵动岛/验证码）、互联工具（投屏/查找/相机）、互联状态（原生 Hook 诊断）
 */
@Composable
fun HomeScreen(
    uiState: WatchUiState,
    onOpenDevice: (String) -> Unit,
    onOpenCards: () -> Unit,
    onOpenTools: () -> Unit,
    onOpenStatus: () -> Unit,
    onSyncDevices: () -> Unit = { WatchLinkClient.sendFusionControl("self", "sync_devices") }
) {
    val ctx = LocalContext.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val basePadding = rememberWearListPadding(hasEdgeButton = true)

    ScreenScaffold(
        scrollState = listState,
        contentPadding = basePadding,
        edgeButton = {
            EdgeButton(
                onClick = {
                    if (uiState.phoneLinked) {
                        onSyncDevices()
                    } else {
                        ContactLinkService.start(ctx, ContactLinkService.ACTION_RECONNECT)
                    }
                },
                buttonSize = EdgeButtonSize.Small
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = if (uiState.phoneLinked) "同步设备" else "重连手机",
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding
        ) {
            item {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                ) {
                    Text("融合中心")
                }
            }

            // 小米手机主卡片（未连接手机伴侣时不可进入操控，仅提示安装连接手机端）
            item {
                AppCard(
                    onClick = { if (uiState.phoneLinked) onOpenDevice(PHONE_DEVICE_ID) },
                    enabled = uiState.phoneLinked,
                    modifier = Modifier
                        .fillMaxWidth(),
                    appImage = {
                        Icon(
                            imageVector = Icons.Default.PhoneAndroid,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    appName = { Text(if (uiState.phoneLinked) "已互联" else "未连接") },
                    time = {
                        if (uiState.phoneLinked && uiState.phoneBattery in 0..100) {
                            Text("${uiState.phoneBattery}%")
                        }
                    },
                    title = {
                        Text(
                            text = uiState.phoneName,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                ) {
                    Text(
                        text = when {
                            uiState.phoneLinked && uiState.phoneFusionHookActive -> "已接入小米融合设备中心"
                            uiState.phoneLinked -> "蓝牙链路已通 · 点此控制"
                            else -> "未连接手机端，暂不可操作（请先在小米手机安装伴侣模块）"
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // 同步过来的小米生态设备
            if (uiState.phoneLinked) {
                item {
                    ListSubHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Text(
                            if (uiState.fusionDevices.isEmpty()) "小米生态设备"
                            else "小米生态设备 (${uiState.fusionDevices.size})"
                        )
                    }
                }
                if (uiState.fusionDevices.isEmpty()) {
                    item {
                        TitleCard(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec),
                            transformation = SurfaceTransformation(transformationSpec),
                            title = { Text("暂未发现周边设备") },
                            subtitle = { Text("请确认手机端已勾选 Mi Connect 作用域并点底部刷新") }
                        )
                    }
                } else {
                    items(uiState.fusionDevices, key = { it.id }) { dev ->
                        TitleCard(
                            onClick = { if (dev.online) onOpenDevice(dev.id) },
                            enabled = dev.online,
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec),
                            transformation = SurfaceTransformation(transformationSpec),
                            title = {
                                Text(
                                    text = dev.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            subtitle = {
                                val statusText = if (dev.online) "" else " · 离线"
                                val bat = if (dev.battery in 0..100) " · ${dev.battery}%" else ""
                                val audio = if (dev.activeAudio) " · 音频中" else ""
                                Text(
                                    text = "${dev.typeLabel}$statusText$bat$audio",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }
            }

            item {
                ListSubHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                ) {
                    Text("生态功能")
                }
            }

            // 实时动态（灵动岛进度 + 短信验证码）
            item {
                FilledTonalButton(
                    onClick = onOpenCards,
                    modifier = Modifier
                        .fillMaxWidth(),
                    icon = { Icon(Icons.Default.NotificationsActive, contentDescription = null) },
                    label = { Text("实时动态") },
                    secondaryLabel = {
                        Text(
                            if (uiState.cards.isEmpty()) "灵动岛与验证码"
                            else "${uiState.cards.size} 条动态"
                        )
                    }
                )
            }

            // 互联工具（屏幕共享 / 响铃找手机 / 相机控制器）
            item {
                FilledTonalButton(
                    onClick = onOpenTools,
                    modifier = Modifier
                        .fillMaxWidth(),
                    icon = { Icon(Icons.Default.Build, contentDescription = null) },
                    label = { Text("互联工具") },
                    secondaryLabel = {
                        Text("查找 · 相机")
                    }
                )
            }

            // 原生 Hook 与桥接诊断（三星 BudsController / 相机 / MiConnect）
            item {
                FilledTonalButton(
                    onClick = onOpenStatus,
                    modifier = Modifier
                        .fillMaxWidth(),
                    icon = { Icon(Icons.Default.VerifiedUser, contentDescription = null) },
                    label = { Text("原生桥接状态") },
                    secondaryLabel = {
                        Text(
                            if (uiState.buds.connected) "耳机已桥接 ${uiState.buds.name}"
                            else "Buds · 相机 · 融合诊断"
                        )
                    }
                )
            }
        }
    }
}

const val PHONE_DEVICE_ID = "__xiaomi_phone__"

fun deviceTypeIcon(type: String): ImageVector = when (type) {
    "phone" -> Icons.Default.PhoneAndroid
    "pad" -> Icons.Default.TabletAndroid
    "tv" -> Icons.Default.Tv
    "sound" -> Icons.Default.Speaker
    "pc" -> Icons.Default.Laptop
    "iot" -> Icons.Default.Router
    else -> Icons.Default.Devices
}
