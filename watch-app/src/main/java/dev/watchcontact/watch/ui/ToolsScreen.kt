package dev.watchcontact.watch.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Message
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ConfirmationDialogDefaults
import androidx.wear.compose.material3.FailureConfirmationDialog
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SuccessConfirmationDialog
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.confirmationDialogCurvedText
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.watchcontact.watch.service.CameraControllerLauncher
import dev.watchcontact.watch.service.CameraControllerStatus
import dev.watchcontact.watch.service.ScreenShareController
import dev.watchcontact.watch.service.WatchLinkClient
import dev.watchcontact.watch.service.WatchSmsSyncManager
import dev.watchcontact.watch.state.WatchContactStore
import dev.watchcontact.watch.state.WatchUiState
import dev.watchcontact.watch.ui.layout.rememberWearListPadding

/**
 * 互联工具页：屏幕共享推流 / 响铃查找手机 / 启动解禁后的三星原生相机控制器。
 */
@Composable
fun ToolsScreen(uiState: WatchUiState) {
    val ctx = LocalContext.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val basePadding = rememberWearListPadding(hasEdgeButton = false)

    var showShareConfirm by remember { mutableStateOf(false) }
    var successMsg by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var camStatus by remember { mutableStateOf(CameraControllerLauncher.inspectStatus(ctx)) }
    val hasMiCam = remember { CameraControllerLauncher.isMiWatchCameraInstalled(ctx) }
    val hasGoogleMsg = remember { WatchSmsSyncManager.isGoogleMessagesInstalled(ctx) }
    val hasSamsungFind = remember {
        ctx.packageManager.getLaunchIntentForPackage("com.samsung.android.watch.findmyphone") != null
    }
    val curvedStyle = ConfirmationDialogDefaults.curvedTextStyle

    ScreenScaffold(
        scrollState = listState,
        contentPadding = basePadding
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
                    Text("互联工具")
                }
            }

            // 已移除与 Galaxy Watch Better 冲突的极致省电/日常流畅省电，新增实况卡片详情风格切换
            item {
                var nativeCardUi by remember {
                    mutableStateOf(
                        dev.watchcontact.watch.service.WatchSystemSync.isFeatureEnabled(
                            ctx, "feat_card_ui_native", true
                        )
                    )
                }
                SwitchButton(
                    checked = nativeCardUi,
                    onCheckedChange = { on ->
                        nativeCardUi = on
                        dev.watchcontact.watch.service.WatchSystemSync.setFeatureEnabled(
                            ctx, "feat_card_ui_native", on
                        )
                        successMsg = if (on) "已切至新版三星实况详情页" else "已切至经典卡片详情页"
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("实况详情使用新版 UI") },
                    secondaryLabel = {
                        Text(if (nativeCardUi) "当前：新版三星实况风格（可随时切回经典）" else "当前：经典全量详情页")
                    }
                )
            }

            item {
                var dndSync by remember {
                    mutableStateOf(
                        dev.watchcontact.watch.service.WatchSystemSync.isFeatureEnabled(
                            ctx, dev.watchcontact.watch.service.WatchSystemSync.KEY_DND_SYNC, true
                        )
                    )
                }
                SwitchButton(
                    checked = dndSync,
                    onCheckedChange = { on ->
                        dndSync = on
                        dev.watchcontact.watch.service.WatchSystemSync.setFeatureEnabled(
                            ctx, dev.watchcontact.watch.service.WatchSystemSync.KEY_DND_SYNC, on
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("勿扰模式双向同步") },
                    secondaryLabel = { Text("手表与小米手机勿扰状态实时联动") }
                )
            }

            item {
                var alarmSync by remember {
                    mutableStateOf(
                        dev.watchcontact.watch.service.WatchSystemSync.isFeatureEnabled(
                            ctx, dev.watchcontact.watch.service.WatchSystemSync.KEY_ALARM_SYNC, true
                        )
                    )
                }
                SwitchButton(
                    checked = alarmSync,
                    onCheckedChange = { on ->
                        alarmSync = on
                        dev.watchcontact.watch.service.WatchSystemSync.setFeatureEnabled(
                            ctx, dev.watchcontact.watch.service.WatchSystemSync.KEY_ALARM_SYNC, on
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("闹钟响铃联动") },
                    secondaryLabel = { Text("手机响闹钟时手表提醒并可远程关闭") }
                )
            }

            // 一键补传手表未同步的截图 / 照片到小米手机相册（Pictures/GalaxyWatch）
            item {
                var unsyncedPhotos by remember {
                    mutableStateOf(dev.watchcontact.watch.service.WatchPhotoSync.countUnsynced(ctx))
                }
                var syncingPhotos by remember {
                    mutableStateOf(dev.watchcontact.watch.service.WatchPhotoSync.syncing)
                }
                FilledTonalButton(
                    onClick = {
                        if (!syncingPhotos) {
                            syncingPhotos = true
                            dev.watchcontact.watch.service.WatchPhotoSync.syncUnsyncedNow(ctx) { count ->
                                syncingPhotos = false
                                unsyncedPhotos = dev.watchcontact.watch.service.WatchPhotoSync.countUnsynced(ctx)
                                successMsg = if (count > 0) "已补传 $count 张照片到小米相册" else "所有手表照片已同步"
                            }
                        }
                    },
                    enabled = uiState.phoneLinked && !syncingPhotos,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (syncingPhotos) "正在同步手表照片…" else "一键同步未同步照片") },
                    secondaryLabel = {
                        Text(
                            when {
                                syncingPhotos -> "正在传输至手机 GalaxyWatch 相册"
                                unsyncedPhotos > 0 -> "发现 $unsyncedPhotos 张未同步截图/照片"
                                else -> "补传断联期间漏传的手表截图"
                            }
                        )
                    }
                )
            }

            // 已移除「按应用分区分流」（由 Galaxy Watch Better 负责），新增手表录音手动同步入口
            item {
                FilledTonalButton(
                    onClick = {
                        dev.watchcontact.watch.service.WatchRecorderSync.syncNow(ctx)
                        successMsg = "已触发手表录音同步到小米录音机"
                    },
                    enabled = uiState.phoneLinked,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("同步手表录音到手机") },
                    secondaryLabel = { Text("自动/手动同步至小米录音机") }
                )
            }

            item {
                Button(
                    onClick = {
                        if (hasSamsungFind && !uiState.ringingPhone) {
                            val launch = ctx.packageManager.getLaunchIntentForPackage("com.samsung.android.watch.findmyphone")
                            if (launch != null) {
                                launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                ctx.startActivity(launch)
                                return@Button
                            }
                        }
                        val next = !uiState.ringingPhone
                        WatchContactStore.setRingingPhone(next)
                        val sent = WatchLinkClient.sendFindPhone(next)
                        if (sent) {
                            successMsg = if (next) "手机响铃中" else "已停止响铃"
                        } else {
                            WatchContactStore.setRingingPhone(false)
                            errorMsg = "未连接手机"
                        }
                    },
                    enabled = hasSamsungFind || uiState.phoneLinked || uiState.ringingPhone,
                    modifier = Modifier
                        .fillMaxWidth(),
                    icon = { Icon(Icons.Default.NotificationsActive, contentDescription = null) },
                    label = {
                        Text(
                            when {
                                uiState.ringingPhone -> "停止找手机"
                                hasSamsungFind -> "查找手机（三星官方通道）"
                                else -> "响铃找手机"
                            }
                        )
                    }
                )
            }

            item {
                FilledTonalButton(
                    onClick = {
                        val res = CameraControllerLauncher.enableAndLaunch(ctx)
                        camStatus = CameraControllerLauncher.inspectStatus(ctx)
                        if (res.isFailure) {
                            errorMsg = if (camStatus == CameraControllerStatus.NOT_INSTALLED) "请补装原版包" else "恢复失败"
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth(),
                    icon = { Icon(Icons.Default.CameraAlt, contentDescription = null) },
                    label = {
                        Text(
                            if (camStatus == CameraControllerStatus.READY) "三星相机控制器"
                            else "恢复三星相机控制器"
                        )
                    },
                    secondaryLabel = {
                        Text(
                            if (uiState.phoneLinked) camStatus.label
                            else "${camStatus.label} · 需连手机端"
                        )
                    }
                )
            }

            if (hasMiCam) {
                item {
                    FilledTonalButton(
                        onClick = {
                            val res = CameraControllerLauncher.launchMiWatchCamera(ctx)
                            if (res.isFailure) errorMsg = "启动小米相机失败"
                        },
                        modifier = Modifier.fillMaxWidth(),
                        icon = { Icon(Icons.Default.CameraAlt, contentDescription = null) },
                        label = { Text("小米手表相机") },
                        secondaryLabel = {
                            Text(if (uiState.phoneLinked) "已移植接管 · 直连手机" else "需连接手机伴侣")
                        }
                    )
                }
            }

            // 已移除残留的 Google 短信入口（已统一走三星原生短信同步）
        }
    }

    AlertDialog(
        visible = showShareConfirm,
        onDismissRequest = { showShareConfirm = false },
        title = { Text("开启屏幕共享") },
        text = { Text("将手表画面以白弹窗形式实时投送到小米手机（需要 root 截屏权限）。") },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(
                onClick = {
                    showShareConfirm = false
                    ScreenShareController.start(ctx)
                }
            )
        },
        dismissButton = {
            AlertDialogDefaults.DismissButton(
                onClick = { showShareConfirm = false }
            )
        }
    )

    SuccessConfirmationDialog(
        visible = successMsg != null,
        onDismissRequest = { successMsg = null },
        curvedText = { confirmationDialogCurvedText(successMsg.orEmpty(), curvedStyle) }
    )

    FailureConfirmationDialog(
        visible = errorMsg != null,
        onDismissRequest = { errorMsg = null },
        curvedText = { confirmationDialogCurvedText(errorMsg.orEmpty(), curvedStyle) }
    )
}
