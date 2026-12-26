package dev.watchcontact.watch.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Headset
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Watch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ConfirmationDialogDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListSubHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SuccessConfirmationDialog
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import androidx.wear.compose.material3.confirmationDialogCurvedText
import dev.watchcontact.protocol.FusionDevice
import dev.watchcontact.watch.service.WatchLinkClient
import dev.watchcontact.watch.state.WatchContactStore
import dev.watchcontact.watch.state.WatchUiState
import dev.watchcontact.watch.ui.layout.rememberWearListPadding
import kotlinx.coroutines.delay

/**
 * 融合设备单机操控页（谷歌原生 Wear Material 3 / 莫奈动态取色风格，与全 App 视觉完全统一）：
 * - 小米手机：莫奈风格一体化媒体卡片（封面缩略图 + 实时进度条 + 切歌/播放 + 内置音量与流转到手表）+ 三星原生找手机；
 * - 蓝牙耳机：真实切换手机 A2DP 音频输出；
 * - 平板/电脑/其他：仅展示真实在线状态与电量。
 */
@Composable
fun DeviceControlScreen(
    uiState: WatchUiState,
    deviceId: String
) {
    val ctx = LocalContext.current
    val isPhone = deviceId == PHONE_DEVICE_ID
    val device = if (isPhone) {
        FusionDevice(
            id = PHONE_DEVICE_ID,
            name = uiState.phoneName,
            type = "phone",
            online = uiState.phoneLinked,
            battery = uiState.phoneBattery,
            capabilities = listOf("ring", "audio_handoff", "media")
        )
    } else {
        uiState.fusionDevices.firstOrNull { it.id == deviceId }
    }

    val listState = rememberTransformingLazyColumnState()
    val basePadding = rememberWearListPadding(hasEdgeButton = false)
    var confirmMessage by remember { mutableStateOf<String?>(null) }
    val curvedStyle = ConfirmationDialogDefaults.curvedTextStyle
    val hasSamsungFind = remember {
        ctx.packageManager.getLaunchIntentForPackage("com.samsung.android.watch.findmyphone") != null ||
            ctx.packageManager.getLaunchIntentForPackage("com.samsung.android.app.find") != null
    }

    ScreenScaffold(
        scrollState = listState,
        contentPadding = basePadding
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding
        ) {
            item {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text(device?.name ?: "设备已离线")
                }
            }

            if (device != null) {
                val canControl = uiState.phoneLinked && device.online

                item {
                    ListSubHeader(modifier = Modifier.fillMaxWidth()) {
                        val bat = if (device.online && device.battery in 0..100) " · ${device.battery}%" else ""
                        Text("${device.typeLabel} · ${if (canControl) "在线" else "离线"}$bat")
                    }
                }

                if (!canControl) {
                    item {
                        TitleCard(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier.fillMaxWidth(),
                            title = { Text(if (!uiState.phoneLinked) "未连接手机端" else "设备已离线") },
                            subtitle = {
                                Text(
                                    if (!uiState.phoneLinked) "请先在小米手机连接伴侣服务"
                                    else "该设备当前离线，暂不可操作"
                                )
                            }
                        )
                    }
                }

                if (isPhone) {
                    // 1. 极简莫奈音乐播放卡片（只保留封面、歌名、进度条与播控，不再堆叠杂项）
                    item {
                        MaterialYouMediaCard(
                            uiState = uiState,
                            enabled = canControl,
                            onPrev = { WatchLinkClient.sendFusionControl(PHONE_DEVICE_ID, "media_prev") },
                            onToggle = { WatchLinkClient.sendFusionControl(PHONE_DEVICE_ID, "media_toggle") },
                            onNext = { WatchLinkClient.sendFusionControl(PHONE_DEVICE_ID, "media_next") }
                        )
                    }

                    // 2. 独立音量控制横条
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(99.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainer)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                    .clickable(enabled = canControl) {
                                        WatchLinkClient.sendFusionControl(PHONE_DEVICE_ID, "vol_down")
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.VolumeDown,
                                    contentDescription = "音量减",
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Text(
                                text = if (uiState.phoneVolumePct in 0..100) "音量 ${uiState.phoneVolumePct}%" else "媒体音量",
                                color = MaterialTheme.colorScheme.onSurface,
                                style = MaterialTheme.typography.labelMedium,
                                textAlign = TextAlign.Center
                            )
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                    .clickable(enabled = canControl) {
                                        WatchLinkClient.sendFusionControl(PHONE_DEVICE_ID, "vol_up")
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                                    contentDescription = "音量加",
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    // 3. 查找手机（优先走三星原生通道）
                    item {
                        Button(
                            onClick = {
                                if (hasSamsungFind && !uiState.ringingPhone) {
                                    val launch = ctx.packageManager.getLaunchIntentForPackage("com.samsung.android.watch.findmyphone")
                                        ?: ctx.packageManager.getLaunchIntentForPackage("com.samsung.android.app.find")
                                    if (launch != null) {
                                        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        try {
                                            ctx.startActivity(launch)
                                            return@Button
                                        } catch (_: Throwable) {}
                                    }
                                }
                                val next = !uiState.ringingPhone
                                WatchContactStore.setRingingPhone(next)
                                WatchLinkClient.sendFindPhone(next)
                                confirmMessage = if (next) "已响铃查找手机" else "已停止响铃"
                            },
                            enabled = hasSamsungFind || canControl || uiState.ringingPhone,
                            modifier = Modifier.fillMaxWidth(),
                            icon = { Icon(Icons.Default.NotificationsActive, contentDescription = null) },
                            label = {
                                Text(
                                    when {
                                        uiState.ringingPhone -> "停止响铃"
                                        hasSamsungFind -> "查找手机（三星原生）"
                                        else -> "响铃查找手机"
                                    }
                                )
                            }
                        )
                    }
                } else if (device.type == "headset" || device.type == "earbuds") {
                    item {
                        Button(
                            onClick = {
                                WatchLinkClient.sendFusionControl(device.id, "audio_handoff", device.name)
                                confirmMessage = "已切换音频到 ${device.name}"
                            },
                            enabled = uiState.phoneLinked,
                            modifier = Modifier.fillMaxWidth(),
                            icon = { Icon(Icons.Default.Headset, contentDescription = null) },
                            label = { Text("切换手机音频到此耳机") },
                            secondaryLabel = { Text("设为手机当前蓝牙音频输出") }
                        )
                    }
                } else {
                    if (device.type == "pad" || device.type == "tablet") {
                        item {
                            // 平板音乐远程控制栏（莫奈风格，直控平板播放/切歌/音量）
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(22.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainer)
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "控制${device.name}音乐",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 4.dp)
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                            .clickable(enabled = canControl) {
                                                WatchLinkClient.sendFusionControl(device.id, "media_prev", device.name)
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.SkipPrevious, contentDescription = "上一首", modifier = Modifier.size(20.dp))
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primaryContainer)
                                            .clickable(enabled = canControl) {
                                                WatchLinkClient.sendFusionControl(device.id, "media_toggle", device.name)
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Default.PlayArrow,
                                            contentDescription = "播放/暂停",
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                            .clickable(enabled = canControl) {
                                                WatchLinkClient.sendFusionControl(device.id, "media_next", device.name)
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.SkipNext, contentDescription = "下一首", modifier = Modifier.size(20.dp))
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(30.dp)
                                            .clip(RoundedCornerShape(15.dp))
                                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                            .clickable(enabled = canControl) {
                                                WatchLinkClient.sendFusionControl(device.id, "vol_down", device.name)
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.VolumeDown, contentDescription = "音量-", modifier = Modifier.size(16.dp))
                                    }
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(30.dp)
                                            .clip(RoundedCornerShape(15.dp))
                                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                            .clickable(enabled = canControl) {
                                                WatchLinkClient.sendFusionControl(device.id, "vol_up", device.name)
                                            },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = "音量+", modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                        item {
                            Button(
                                onClick = {
                                    WatchLinkClient.sendFusionControl(device.id, "ring", device.name)
                                    confirmMessage = "已向 ${device.name} 发送响铃查找"
                                },
                                enabled = canControl,
                                modifier = Modifier.fillMaxWidth(),
                                icon = { Icon(Icons.Default.NotificationsActive, contentDescription = null) },
                                label = { Text("响铃查找平板") }
                            )
                        }
                    }
                    item {
                        Button(
                            onClick = {
                                WatchLinkClient.sendFusionControl(device.id, "audio_handoff", device.name)
                                confirmMessage = "已请求将音乐流转到 ${device.name}"
                            },
                            enabled = canControl,
                            modifier = Modifier.fillMaxWidth(),
                            icon = { Icon(Icons.Default.MusicNote, contentDescription = null) },
                            label = { Text("音乐流转到此${device.typeLabel}") },
                            secondaryLabel = { Text("通过小米妙播流转手机音频") }
                        )
                    }
                    item {
                        Button(
                            onClick = {
                                WatchLinkClient.sendFusionControl(device.id, "audio_handoff_cancel", device.name)
                                confirmMessage = "已请求切回手机播放"
                            },
                            enabled = canControl,
                            modifier = Modifier.fillMaxWidth(),
                            icon = { Icon(Icons.Default.Watch, contentDescription = null) },
                            label = { Text("切回手机播放") },
                            secondaryLabel = { Text("停止向 ${device.name} 流转") }
                        )
                    }
                }
            }
        }
    }

    SuccessConfirmationDialog(
        visible = confirmMessage != null,
        onDismissRequest = { confirmMessage = null },
        curvedText = {
            confirmationDialogCurvedText(confirmMessage.orEmpty(), curvedStyle)
        }
    )
}

@Composable
private fun MaterialYouMediaCard(
    uiState: WatchUiState,
    enabled: Boolean,
    onPrev: () -> Unit,
    onToggle: () -> Unit,
    onNext: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val cardShape = RoundedCornerShape(24.dp)
    val artBitmap = remember(uiState.mediaArtB64) { CardIconCache.decode(uiState.mediaArtB64) }

    var livePosMs by remember(uiState.mediaPositionMs, uiState.mediaUpdatedAt, uiState.mediaPlaying) {
        val elapsed = if (uiState.mediaPlaying && uiState.mediaUpdatedAt > 0L) {
            (System.currentTimeMillis() - uiState.mediaUpdatedAt).coerceAtLeast(0L)
        } else 0L
        val initPos = uiState.mediaPositionMs + elapsed
        mutableLongStateOf(
            if (uiState.mediaDurationMs > 0L) initPos.coerceIn(0L, uiState.mediaDurationMs) else initPos
        )
    }
    LaunchedEffect(uiState.mediaPlaying, uiState.mediaPositionMs, uiState.mediaUpdatedAt, uiState.mediaDurationMs) {
        if (!uiState.mediaPlaying) return@LaunchedEffect
        while (true) {
            delay(1000L)
            val elapsed = (System.currentTimeMillis() - uiState.mediaUpdatedAt).coerceAtLeast(0L)
            val next = uiState.mediaPositionMs + elapsed
            livePosMs = if (uiState.mediaDurationMs > 0L) next.coerceIn(0L, uiState.mediaDurationMs) else next
        }
    }

    val duration = uiState.mediaDurationMs
    val progress = if (duration > 0L) (livePosMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
    val title = uiState.mediaTitle.ifBlank { if (uiState.mediaPlaying) "正在播放媒体" else "未在播放" }
    val artist = uiState.mediaArtist

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(cs.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 顶部：圆角专辑封面缩略图 + 莫奈配色歌名/歌手
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(cs.secondaryContainer),
                contentAlignment = Alignment.Center
            ) {
                if (artBitmap != null) {
                    Image(
                        bitmap = artBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.MusicNote,
                        contentDescription = null,
                        tint = cs.onSecondaryContainer,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = cs.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (artist.isNotBlank()) {
                    Text(
                        text = artist,
                        color = cs.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Material You 实时播放进度条 + 时间
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(99.dp))
                .background(cs.surfaceContainerHigh)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress)
                    .height(4.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .background(cs.primary)
            )
        }
        if (duration > 0L) {
            Spacer(Modifier.height(3.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(formatDurationMs(livePosMs), color = cs.onSurfaceVariant, fontSize = 9.sp)
                Text(formatDurationMs(duration), color = cs.onSurfaceVariant, fontSize = 9.sp)
            }
        }

        Spacer(Modifier.height(8.dp))

        // Material 3 莫奈色调播控行：[上一首 | 播放/暂停主胶囊 | 下一首]
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(cs.secondaryContainer)
                    .clickable(enabled = enabled, onClick = onPrev),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.SkipPrevious,
                    contentDescription = "上一首",
                    tint = cs.onSecondaryContainer,
                    modifier = Modifier.size(19.dp)
                )
            }
            Box(
                modifier = Modifier
                    .size(width = 48.dp, height = 38.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(cs.primaryContainer)
                    .clickable(enabled = enabled, onClick = onToggle),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (uiState.mediaPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = "播放/暂停",
                    tint = cs.onPrimaryContainer,
                    modifier = Modifier.size(22.dp)
                )
            }
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(cs.secondaryContainer)
                    .clickable(enabled = enabled, onClick = onNext),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.SkipNext,
                    contentDescription = "下一首",
                    tint = cs.onSecondaryContainer,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
    }
}

private fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format("%d:%02d", min, sec)
}
