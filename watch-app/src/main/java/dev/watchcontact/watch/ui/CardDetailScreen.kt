package dev.watchcontact.watch.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeliveryDining
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.ui.layout.ContentScale
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.ConfirmationDialogDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SuccessConfirmationDialog
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.confirmationDialogCurvedText
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.watchcontact.protocol.IslandCard
import dev.watchcontact.watch.service.WatchCardNotifier
import dev.watchcontact.watch.ui.layout.rememberWearListPadding

/**
 * 小米超级岛同款点开详情页（按用户要求：点开三星实时窗 / 通知后高度还原小米超级岛卡片样式）：
 * - 外层仍保持 OLED 纯黑底、顶部 TimeText、圆屏百分比安全边距与滑动返回；
 * - 内部还原小米超级岛核心结构：
 *   1. 顶部品牌圆标 + 品牌名 + 右侧状态药丸（或打车绿/蓝车牌徽章）；
 *   2. 超级岛圆角深色大卡（#16181E + 柔和描边）：主状态大字 + 品牌高亮 ETA / 距离；
 *   3. 超级岛标志性横向节点进度轨（已完成段高亮、节点圆点、当前进度滑块发光圆标）；
 *   4. 取件码 / 取餐码 / 短信验证码超大高亮胶囊区 + 底部弧形 EdgeButton 一键复制；
 *   5. 一键结束当前三星实时窗驻留。
 */
@Composable
fun CardDetailScreen(card: IslandCard?) {
    val ctx = LocalContext.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val hasCopyableCode = !card?.code.isNullOrBlank()
    val basePadding = rememberWearListPadding(hasEdgeButton = hasCopyableCode)
    var confirmText by remember { mutableStateOf<String?>(null) }
    val curvedStyle = ConfirmationDialogDefaults.curvedTextStyle

    // 真正的小米超级岛（fromFocus == true）：1:1 复刻小米 Watch 5 原厂 MiWearHome miwear_focus_full_v2_t1 全屏贴边环形进度布局
    if (card != null && card.fromFocus) {
        XiaomiWatch5FocusFullScreen(
            card = card,
            onCopyCode = { code ->
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("code", code))
                confirmText = "已复制"
            },
            onDismiss = {
                dev.watchcontact.watch.state.WatchContactStore.removeCard(card.id)
                WatchCardNotifier.dismissCard(ctx, card.id)
                confirmText = "已结束"
            }
        )
        SuccessConfirmationDialog(
            visible = confirmText != null,
            onDismissRequest = { confirmText = null },
            curvedText = { confirmationDialogCurvedText(confirmText.orEmpty(), curvedStyle) }
        )
        return
    }

    val body: @Composable (androidx.compose.foundation.layout.PaddingValues) -> Unit = { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding
        ) {
            if (card == null) {
                item {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Text("通知已结束")
                    }
                }
                return@TransformingLazyColumn
            }

            // 普通手机通知（非超级岛、非验证码）：采用三星手表原生通知详情样式，不套超级岛外壳
            if (!card.fromFocus && card.type != "smscode") {
                val timeStr = try {
                    java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                        .format(java.util.Date(card.timestamp))
                } catch (_: Throwable) { "" }
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp, bottom = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF2B6BF3)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Notifications,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = card.subTitle.ifBlank { "手机通知" },
                            color = Color(0xFF9AA4B2),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (timeStr.isNotBlank()) {
                            Text(
                                text = timeStr,
                                color = Color(0xFF6B7380),
                                fontSize = 11.sp
                            )
                        }
                    }
                }
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .background(Color(0xFF16181E))
                            .border(1.dp, Color(0xFF262A33), RoundedCornerShape(22.dp))
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Text(
                            text = card.title.ifBlank { card.subTitle.ifBlank { "新通知" } },
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            lineHeight = 20.sp
                        )
                        if (card.text.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = card.text,
                                color = Color(0xFFD0D5DD),
                                fontSize = 13.sp,
                                lineHeight = 18.sp
                            )
                        }
                    }
                }
                item {
                    FilledTonalButton(
                        onClick = {
                            dev.watchcontact.watch.state.WatchContactStore.removeCard(card.id)
                            WatchCardNotifier.dismissCard(ctx, card.id)
                            confirmText = "已清除"
                        },
                        modifier = Modifier.fillMaxWidth(),
                        icon = { Icon(Icons.Default.Close, contentDescription = null) },
                        label = { Text("清除通知") }
                    )
                }
                return@TransformingLazyColumn
            }

            val accent = Color(WatchCardNotifier.resolveAccentInt(card))
            val onAccent = if (isLightColor(accent)) Color(0xFF14161A) else Color.White

            // 1. 小米超级岛顶部胶囊头（品牌标 + 名称 + 车牌/状态药丸）
            item {
                SuperIslandHeaderPill(
                    card = card,
                    accent = accent,
                    onAccent = onAccent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                )
            }

            // 2. 超级岛核心展示大卡（进度 + ETA / 距离 / 节点轨 或 超大验证码/取码）
            item {
                SuperIslandMainCard(
                    card = card,
                    accent = accent,
                    onAccent = onAccent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                )
            }

            // 3. 详细文案卡（若存在完整通知正文）
            if (card.text.isNotBlank()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .clip(RoundedCornerShape(22.dp))
                            .background(Color(0xFF14161B))
                            .border(1.dp, Color(0xFF262A33), RoundedCornerShape(22.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = card.text,
                            color = Color(0xFFB8BEC9),
                            fontSize = 12.sp,
                            lineHeight = 16.sp
                        )
                    }
                }
            }

            // 4. 非验证码实时窗提供“结束实时窗”操作，避免订单结束后常驻表盘底部
            if (card.type != "smscode") {
                item {
                    FilledTonalButton(
                        onClick = {
                            WatchCardNotifier.dismissCard(ctx, card.id)
                            confirmText = "已关闭实时窗"
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec),
                        icon = { Icon(Icons.Default.Close, contentDescription = null) },
                        label = { Text("结束实时窗") }
                    )
                }
            }
        }
    }

    if (hasCopyableCode) {
        ScreenScaffold(
            scrollState = listState,
            contentPadding = basePadding,
            edgeButton = {
                EdgeButton(
                    onClick = {
                        val code = card?.code ?: return@EdgeButton
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("code", code))
                        confirmText = "已复制"
                    },
                    buttonSize = EdgeButtonSize.Medium
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = "复制")
                }
            }
        ) { contentPadding ->
            body(contentPadding)
        }
    } else {
        ScreenScaffold(
            scrollState = listState,
            contentPadding = basePadding
        ) { contentPadding ->
            body(contentPadding)
        }
    }

    SuccessConfirmationDialog(
        visible = confirmText != null,
        onDismissRequest = { confirmText = null },
        curvedText = {
            confirmationDialogCurvedText(confirmText.orEmpty(), curvedStyle)
        }
    )
}

@Composable
private fun SuperIslandHeaderPill(
    card: IslandCard,
    accent: Color,
    onAccent: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0xFF1A1D24))
            .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(accent),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = islandHeroIcon(card.type),
                    contentDescription = null,
                    tint = onAccent,
                    modifier = Modifier.size(14.dp)
                )
            }
            Spacer(Modifier.width(7.dp))
            Text(
                text = card.categoryLabel,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // 打车优先显示车牌号胶囊；其余显示简短实时状态胶囊
        val badgeText = card.plate ?: card.etaMinutes?.let { "${it}分钟" } ?: if (card.fromFocus) "超级岛" else ""
        if (badgeText.isNotBlank()) {
            val isPlate = card.plate != null
            val isEvPlate = isPlate && badgeText.replace("·", "").length >= 8
            val badgeBg = when {
                isEvPlate -> Color(0xFF1DB954)
                isPlate -> Color(0xFF1677FF)
                else -> accent.copy(alpha = 0.2f)
            }
            val badgeFg = if (isPlate) Color.White else accent
            Box(
                modifier = Modifier
                    .padding(start = 6.dp)
                    .clip(RoundedCornerShape(if (isPlate) 6.dp else 999.dp))
                    .background(badgeBg)
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = badgeText,
                    color = badgeFg,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun SuperIslandMainCard(
    card: IslandCard,
    accent: Color,
    onAccent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xFF16181E))
            .border(BorderStroke(1.dp, Color(0xFF2B303B)), RoundedCornerShape(24.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 验证码 / 取餐码 / 取件码专区（小米超级岛居中高亮大字卡）
        if (!card.code.isNullOrBlank()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = card.title,
                    color = Color(0xFFB5BCC8),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(accent.copy(alpha = 0.14f))
                        .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                        .padding(vertical = 8.dp, horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = formatCodeReadable(card.code!!),
                        color = accent,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 2.sp,
                        textAlign = TextAlign.Center,
                        maxLines = 1
                    )
                }
            }
        }

        // 外卖 / 打车 / 快递 / 饮品 主进度区
        val hasProgress = card.steps.isNotEmpty() || card.progressFraction > 0f || card.etaMinutes != null
        if (hasProgress) {
            val headline = card.currentStepLabel.ifBlank { card.title }
            Text(
                text = headline,
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            // 副标题 / ETA + 距离 高亮行
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                if (card.etaMinutes != null) {
                    val etaSuffix = when (card.type) {
                        "food" -> "分钟后送达"
                        "ride" -> "分钟后到达"
                        "coffee" -> "分钟后取餐"
                        else -> "分钟"
                    }
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = "${card.etaMinutes}",
                            color = accent,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            lineHeight = 24.sp
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = etaSuffix,
                            color = Color(0xFFD6DCE6),
                            fontSize = 12.sp,
                            modifier = Modifier.padding(bottom = 2.dp)
                        )
                    }
                } else if (card.highlightText.isNotBlank() && card.code == null) {
                    Text(
                        text = card.highlightText,
                        color = accent,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                card.distance?.let { dist ->
                    Text(
                        text = dist,
                        color = Color(0xFF9EA6B4),
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
            }

            // 小米超级岛标志性横向带节点滑块进度轨
            val fraction = card.progressFraction.coerceIn(0.08f, 1f)
            val nodeCount = card.steps.size.coerceIn(3, 5)
            SuperIslandProgressTrack(
                fraction = fraction,
                nodeCount = nodeCount,
                accent = accent,
                onAccent = onAccent,
                icon = islandHeroIcon(card.type)
            )

            // 底部商家名 / 阶段比
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = card.subTitle.ifBlank { card.title },
                    color = Color(0xFF98A0AE),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (card.stepIndex > 0 && card.stepTotal > 0) {
                    Text(
                        text = "${card.stepIndex}/${card.stepTotal}",
                        color = accent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
            }
        }
    }
}

/**
 * 小米超级岛标志性多节点滑块进度轨道（已走高亮轨 + 阶段圆点 + 发光滑块图标）。
 */
@Composable
private fun SuperIslandProgressTrack(
    fraction: Float,
    nodeCount: Int,
    accent: Color,
    onAccent: Color,
    icon: ImageVector
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(24.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(24.dp)
        ) {
            val trackH = 6.dp.toPx()
            val cy = size.height / 2f
            val pad = 11.dp.toPx()
            val usableW = (size.width - pad * 2f).coerceAtLeast(1f)

            // 背景轨道
            drawRoundRect(
                color = Color(0xFF2D323D),
                topLeft = Offset(pad, cy - trackH / 2f),
                size = Size(usableW, trackH),
                cornerRadius = CornerRadius(trackH / 2f, trackH / 2f)
            )

            // 已完成高亮段
            val fillW = (usableW * fraction).coerceIn(trackH, usableW)
            drawRoundRect(
                color = accent,
                topLeft = Offset(pad, cy - trackH / 2f),
                size = Size(fillW, trackH),
                cornerRadius = CornerRadius(trackH / 2f, trackH / 2f)
            )

            // 阶段节点圆点
            if (nodeCount >= 2) {
                for (i in 0 until nodeCount) {
                    val t = i.toFloat() / (nodeCount - 1).toFloat()
                    val nx = pad + usableW * t
                    val reached = t <= fraction + 0.02f
                    drawCircle(
                        color = if (reached) accent else Color(0xFF4D5463),
                        radius = 3.dp.toPx(),
                        center = Offset(nx, cy)
                    )
                }
            }

            // 滑块发光外圈与高亮底圆
            val thumbX = pad + usableW * fraction
            drawCircle(
                color = accent.copy(alpha = 0.28f),
                radius = 12.dp.toPx(),
                center = Offset(thumbX, cy)
            )
            drawCircle(
                color = accent,
                radius = 9.5.dp.toPx(),
                center = Offset(thumbX, cy)
            )
        }

        // 在滑块圆内放置对应场景矢量图标（骑手/小车/包裹/咖啡）
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val safeWeight = fraction.coerceIn(0.05f, 0.95f)
            if (safeWeight > 0.06f) Spacer(Modifier.weight(safeWeight))
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = onAccent,
                modifier = Modifier.size(12.dp)
            )
            if (1f - safeWeight > 0.06f) Spacer(Modifier.weight(1f - safeWeight))
        }
    }
}

private fun islandHeroIcon(type: String): ImageVector = when (type) {
    "food" -> Icons.Default.DeliveryDining
    "ride", "nav" -> Icons.Default.DirectionsCar
    "parcel" -> Icons.Default.LocalShipping
    "coffee" -> Icons.Default.LocalCafe
    "smscode" -> Icons.Default.Password
    else -> Icons.Default.Notifications
}

private fun formatCodeReadable(code: String): String =
    if (code.length == 6 && code.all { it.isDigit() }) "${code.substring(0, 3)} ${code.substring(3)}"
    else code

private fun isLightColor(color: Color): Boolean {
    val luma = 0.299f * color.red + 0.587f * color.green + 0.114f * color.blue
    return luma > 0.62f
}

/**
 * 1:1 像素级复刻小米 Watch 5 HyperOS 3.0 原厂 MiWearHome `miwear_focus_full_v2_t1` + `MiWearProgressRound`：
 * - 从 MiWearHome.apk 实提参数：
 *   - 容器：fillMaxSize() 纯黑底，padding = 4dp + 11dp（严格正圆 minOf(w,h)，彻底杜绝椭圆变形）
 *   - 环形轨：miwear_prog_round_width = 8dp，底轨 miwear_focus_prog_bc = #24FFFFFF
 *   - 进度末端：miwear_prog_taxi_state_icon_size = 24dp 圆形状态徽章随进度沿圆环滑动
 *   - 居中文本：20sp #FFFFFF 主标题 / 20sp #E5E5E5 高亮状态(ETA/车牌/取码) / 12dp 间距 / 14sp #CCFFFFFF 详情
 */
@Composable
private fun XiaomiWatch5FocusFullScreen(
    card: IslandCard,
    onCopyCode: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val accent = Color(WatchCardNotifier.resolveAccentInt(card))
    val accentStart = when (card.brand.lowercase()) {
        "didi" -> Color(0xFFFF8000)
        "meituan" -> Color(0xFFFFD54F)
        else -> accent
    }
    val accentEnd = when (card.brand.lowercase()) {
        "didi" -> Color(0xFFFF6300)
        "meituan" -> Color(0xFFFFB300)
        else -> accent
    }
    val onAccent = if (isLightColor(accentStart)) Color(0xFF14161A) else Color.White
    val progressPct = (card.progressFraction * 100f).coerceIn(5f, 100f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(4.dp),
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.foundation.layout.BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            val squareSide = minOf(maxWidth, maxHeight)
            Box(
                modifier = Modifier.size(squareSide),
                contentAlignment = Alignment.Center
            ) {
                // 1. 逐行照搬 MiWearProgressRound.java (lines 138-236)：135° 起，总跨度 240° 均分左右双弧，12 点正上方精准留 30° 缺口
                Canvas(modifier = Modifier.matchParentSize()) {
                    val widthPx = minOf(size.width, size.height)
                    val padPx = 11.dp.toPx()
                    val strokePx = 8.dp.toPx()
                    val arcSize = Size(widthPx - padPx * 2f, widthPx - padPx * 2f)
                    val topLeft = Offset((size.width - arcSize.width) / 2f, (size.height - arcSize.height) / 2f)

                    val capDeg = ((strokePx / (widthPx * Math.PI / 360.0)) + 0.5).toFloat()
                    val totalSpan = (240f - capDeg * 4f).coerceAtLeast(180f)
                    val halfSpan = totalSpan / 2f
                    val seg1Start = capDeg
                    val seg1End = seg1Start + halfSpan
                    val seg2Start = seg1End + capDeg * 2f + 30f
                    val seg2End = seg2Start + halfSpan
                    val progSweep = (progressPct / 100f) * totalSpan

                    val strokeStyle = androidx.compose.ui.graphics.drawscope.Stroke(
                        width = strokePx,
                        cap = androidx.compose.ui.graphics.StrokeCap.Round
                    )

                    fun drawSplitArc(startDeg: Float, endDeg: Float, drawSeg: (Float, Float) -> Unit) {
                        var s = startDeg
                        var e = endDeg
                        if (s < seg1End) {
                            val firstLen = (minOf(seg1End, e) - s).coerceAtLeast(0f)
                            if (firstLen > 0.5f) drawSeg(135f + s, firstLen)
                            e = ((e + seg2Start) - s) - firstLen
                            s = seg2Start
                        }
                        if (s < e) {
                            val secondStart = maxOf(seg2Start, s)
                            val secondLen = minOf(halfSpan, e - secondStart)
                            if (secondLen > 0.5f) drawSeg(135f + secondStart, secondLen)
                        }
                    }

                    // 底轨 (#24FFFFFF)
                    if (progressPct < 100f) {
                        val remainStart = maxOf(seg1Start, seg2End - ((capDeg * 2f) + (totalSpan - progSweep) + 30f))
                        drawSplitArc(remainStart, seg2End) { aStart, aSweep ->
                            drawArc(
                                color = Color(0x24FFFFFF),
                                startAngle = aStart,
                                sweepAngle = aSweep,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = strokeStyle
                            )
                        }
                    }

                    // 进度高亮弧（品牌渐变）
                    val brush = androidx.compose.ui.graphics.Brush.linearGradient(
                        colors = listOf(accentStart, accentEnd)
                    )
                    drawSplitArc(seg1Start, seg1Start + progSweep) { aStart, aSweep ->
                        drawArc(
                            brush = brush,
                            startAngle = aStart,
                            sweepAngle = aSweep,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = strokeStyle
                        )
                    }
                }

                // 2. 顶部 12 点钟 30° 缺口正中固定 24dp 场景状态图标（原厂 lines 231-234，>=50% 点亮）
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 3.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(if (progressPct >= 50f) accentStart else Color(0xFF2B2F38)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = islandHeroIcon(card.type),
                        contentDescription = null,
                        tint = if (progressPct >= 50f) onAccent else Color(0xCCFFFFFF),
                        modifier = Modifier.size(14.dp)
                    )
                }
                // 3. 中央信息区（打车专项紧凑三行：主状态 + 车牌/到达时间高亮胶囊 + 师傅/车型/距离；其余类型去重精简）
                val realIcon = remember(card.iconB64) { CardIconCache.decode(card.iconB64) }
                val primaryTitle = if (card.type == "parcel" && !card.code.isNullOrBlank()) {
                    card.code!!
                } else {
                    card.title.trim().ifBlank { card.categoryLabel }
                }
                val etaDisplay = card.etaText?.takeIf { it.isNotBlank() }
                    ?: card.etaMinutes?.let { "约${it}分钟" }
                val rawHeroSub = if (card.type == "ride") {
                    listOfNotNull(card.plate?.takeIf { it.isNotBlank() }, etaDisplay)
                        .joinToString(" · ")
                        .ifBlank { card.highlightText.trim().ifBlank { card.currentStepLabel.trim() } }
                } else {
                    card.plate
                        ?: card.code?.let { "取码 $it" }
                        ?: etaDisplay
                        ?: card.highlightText.trim().ifBlank { card.currentStepLabel.trim() }
                }
                val heroSub = rawHeroSub.trim().takeIf { sub ->
                    sub.isNotBlank() &&
                        !sub.equals(primaryTitle, ignoreCase = true) &&
                        !(primaryTitle.contains(sub, ignoreCase = true) && sub.length >= primaryTitle.length - 2)
                }.orEmpty()
                val rideMetaLine = if (card.type == "ride") {
                    listOfNotNull(
                        card.driverName?.takeIf { it.isNotBlank() },
                        card.carModel?.takeIf { it.isNotBlank() },
                        card.distance?.takeIf { it.isNotBlank() }
                    ).joinToString(" · ")
                } else ""
                val detailLine = rideMetaLine.ifBlank {
                    card.text.trim().takeIf { txt ->
                        txt.isNotBlank() &&
                            !txt.equals(primaryTitle, ignoreCase = true) &&
                            !txt.equals(heroSub, ignoreCase = true)
                    }.orEmpty()
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = primaryTitle,
                        color = Color(0xFFFFFFFF),
                        fontSize = if (card.type == "ride") 17.sp else 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                    if (heroSub.isNotBlank()) {
                        Spacer(Modifier.height(5.dp))
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(accentStart.copy(alpha = 0.22f))
                                .border(1.dp, accentStart.copy(alpha = 0.5f), RoundedCornerShape(50))
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = if (card.etaMinutes != null && card.plate == null) Icons.Default.Schedule else islandHeroIcon(card.type),
                                contentDescription = null,
                                tint = accentStart,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = heroSub,
                                color = Color(0xFFFFFFFF),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                    if (detailLine.isNotBlank()) {
                        Spacer(Modifier.height(5.dp))
                        Text(
                            text = detailLine,
                            color = Color(0xD6FFFFFF),
                            fontSize = 12.5.sp,
                            lineHeight = 16.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                // 4. 底部居中真实手机应用图标（无真实图标时回退到品牌场景圆标；右滑返回通知列表）
                if (realIcon != null) {
                    Image(
                        bitmap = realIcon,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 14.dp)
                            .size(30.dp)
                            .clip(CircleShape)
                            .border(1.dp, Color(0x33FFFFFF), CircleShape)
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 14.dp)
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(accentStart),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = islandHeroIcon(card.type),
                            contentDescription = null,
                            tint = onAccent,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
            }
        }
    }
}
