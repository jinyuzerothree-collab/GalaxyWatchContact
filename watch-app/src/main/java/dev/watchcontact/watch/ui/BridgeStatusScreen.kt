package dev.watchcontact.watch.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headset
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.watchcontact.watch.hook.HookSelfStatus
import dev.watchcontact.watch.service.CameraControllerLauncher
import dev.watchcontact.watch.service.ContactLinkService
import dev.watchcontact.watch.service.HeadsetBridgeService
import dev.watchcontact.watch.service.WatchSmsSyncManager
import dev.watchcontact.watch.state.WatchUiState
import dev.watchcontact.watch.ui.layout.rememberWearListPadding

/**
 * 原生 Hook 与后台桥接诊断页：
 * 不做独立山寨耳机 App，此页仅展示 LSPosed 激活状态、三星原生 BudsController 桥接状态与相机 Hook 状态。
 */
@Composable
fun BridgeStatusScreen(
    uiState: WatchUiState,
    onRequestPermissions: () -> Unit = {}
) {
    val ctx = LocalContext.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val basePadding = rememberWearListPadding(hasEdgeButton = true)
    val hookActive = HookSelfStatus.isModuleActive()
    var camStatus by remember { mutableStateOf(CameraControllerLauncher.inspectStatus(ctx)) }

    ScreenScaffold(
        scrollState = listState,
        contentPadding = basePadding,
        edgeButton = {
            EdgeButton(
                onClick = {
                    ContactLinkService.start(ctx, ContactLinkService.ACTION_RECONNECT)
                    HeadsetBridgeService.start(ctx, refresh = true)
                },
                buttonSize = EdgeButtonSize.Small
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "重新连接",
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
                    Text("原生桥接状态")
                }
            }

            item {
                TitleCard(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier
                        .fillMaxWidth(),
                    title = { Text("LSPosed 模块") },
                    subtitle = {
                        Text(if (hookActive) "已激活（Buds / 相机 Hook 就绪）" else "未激活，请在 LSPosed 勾选作用域")
                    }
                )
            }

            item {
                val buds = uiState.buds
                val detail = if (buds.connected) {
                    val l = if (buds.left >= 0) "${buds.left}%" else "--"
                    val r = if (buds.right >= 0) "${buds.right}%" else "--"
                    val c = if (buds.box >= 0) "${buds.box}%" else "--"
                    "${buds.name}\nL $l · R $r · 盒 $c\n${uiState.budsDriverNote}"
                } else {
                    "${uiState.budsDriverNote}（连接蓝牙耳机后自动注入三星原生耳机与电池磁贴）"
                }
                TitleCard(
                    onClick = { HeadsetBridgeService.start(ctx, refresh = true) },
                    modifier = Modifier
                        .fillMaxWidth(),
                    title = { Text("三星耳机与电池磁贴桥") },
                    subtitle = { Text(detail) }
                )
            }

            item {
                val miCamInstalled = remember { CameraControllerLauncher.isMiWatchCameraInstalled(ctx) }
                TitleCard(
                    onClick = {
                        camStatus = CameraControllerLauncher.restoreInBackground(ctx)
                    },
                    modifier = Modifier
                        .fillMaxWidth(),
                    title = { Text("手表相机控制器") },
                    subtitle = {
                        val miPart = if (miCamInstalled) "\n小米手表相机：已安装（Hook 就绪）" else ""
                        Text("三星原生：${camStatus.label}（点此恢复）$miPart")
                    }
                )
            }

            item {
                TitleCard(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier
                        .fillMaxWidth(),
                    title = { Text("小米手机融合中心") },
                    subtitle = {
                        Text(
                            when {
                                uiState.phoneLinked && uiState.phoneFusionHookActive ->
                                    "已注入真实小米融合设备中心（${uiState.fusionDevices.size} 台周边设备）"
                                uiState.phoneLinked ->
                                    "蓝牙链路已连，请在小米手机端 LSPosed 激活 Mi Connect 作用域"
                                else -> "未连接手机伴侣"
                            }
                        )
                    }
                )
            }

            item {
                FilledTonalButton(
                    onClick = onRequestPermissions,
                    modifier = Modifier
                        .fillMaxWidth(),
                    icon = { Icon(Icons.Default.Security, contentDescription = null) },
                    label = { Text("检查蓝牙与通知权限") }
                )
            }

            item {
                FilledTonalButton(
                    onClick = { HeadsetBridgeService.start(ctx, refresh = true) },
                    modifier = Modifier
                        .fillMaxWidth(),
                    icon = { Icon(Icons.Default.Headset, contentDescription = null) },
                    label = { Text("刷新耳机电量桥") }
                )
            }
        }
    }
}
