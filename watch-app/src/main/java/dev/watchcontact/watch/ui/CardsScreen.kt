package dev.watchcontact.watch.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.watchcontact.watch.service.WatchCardNotifier
import dev.watchcontact.watch.state.WatchContactStore
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppCard
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.watchcontact.protocol.IslandCard
import dev.watchcontact.watch.state.WatchUiState
import dev.watchcontact.watch.ui.layout.rememberWearListPadding

/**
 * 实时动态 & 信息列表页：支持单条左右滑动清除 + 底部一键清除全部。
 */
@Composable
fun CardsScreen(
    uiState: WatchUiState,
    onOpenCard: (String) -> Unit
) {
    val ctx = LocalContext.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val hasCards = uiState.cards.isNotEmpty()
    val basePadding = rememberWearListPadding(hasEdgeButton = hasCards)

    ScreenScaffold(
        scrollState = listState,
        contentPadding = basePadding,
        edgeButton = {
            if (hasCards) {
                EdgeButton(
                    onClick = {
                        uiState.cards.forEach { card ->
                            WatchContactStore.removeCard(card.id)
                            WatchCardNotifier.dismissCard(ctx, card.id)
                        }
                    },
                    buttonSize = EdgeButtonSize.Small
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteSweep,
                        contentDescription = "清除全部",
                        modifier = Modifier.size(18.dp)
                    )
                }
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
                        .transformedHeight(this, transformationSpec),
                    transformation = SurfaceTransformation(transformationSpec)
                ) {
                    Text("实时动态")
                }
            }

            if (uiState.cards.isEmpty()) {
                item {
                    Card(
                        onClick = {},
                        enabled = false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Text(
                            text = "暂无实时动态",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "手机收到外卖、打车、快递进度或短信验证码后将自动同步到这里。",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            } else {
                val islands = uiState.cards.filter { it.fromFocus || it.type == "smscode" }
                val normals = uiState.cards.filter { !it.fromFocus && it.type != "smscode" }
                if (islands.isNotEmpty()) {
                    items(islands, key = { it.id }) { card ->
                        SwipeToClearBox(
                            onDismiss = {
                                WatchContactStore.removeCard(card.id)
                                WatchCardNotifier.dismissCard(ctx, card.id)
                            }
                        ) {
                            IslandSummaryCard(
                                card = card,
                                clickable = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val useNewUi = dev.watchcontact.watch.service.WatchSystemSync.isFeatureEnabled(
                                        ctx, "feat_card_ui_native", true
                                    )
                                    if (!useNewUi || !WatchCardNotifier.openInSamsungNowBarUi(ctx, card)) {
                                        onOpenCard(card.id)
                                    }
                                }
                            )
                        }
                    }
                }
                if (normals.isNotEmpty()) {
                    items(normals, key = { it.id }) { card ->
                        SwipeToClearBox(
                            onDismiss = {
                                WatchContactStore.removeCard(card.id)
                                WatchCardNotifier.dismissCard(ctx, card.id)
                            }
                        ) {
                            IslandSummaryCard(
                                card = card,
                                clickable = false,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {}
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 支持在信息列表内横向滑动（右滑/左滑超过阈值）即刻清除单条动态 */
@Composable
private fun SwipeToClearBox(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    var offsetX by remember { mutableFloatStateOf(0f) }
    val alpha = (1f - (abs(offsetX) / 220f)).coerceIn(0.2f, 1f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .offset { IntOffset(offsetX.roundToInt(), 0) }
            .alpha(alpha)
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        if (abs(offsetX) > 90f) {
                            onDismiss()
                        } else {
                            offsetX = 0f
                        }
                    },
                    onDragCancel = { offsetX = 0f },
                    onHorizontalDrag = { _, dragAmount ->
                        offsetX += dragAmount
                    }
                )
            }
    ) {
        content()
    }
}

@Composable
private fun IslandSummaryCard(
    card: IslandCard,
    clickable: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val accent = Color(WatchCardNotifier.resolveAccentInt(card))
    val realIcon = remember(card.iconB64) { CardIconCache.decode(card.iconB64) }
    val appHeader = if (card.fromFocus) card.categoryLabel else card.subTitle.ifBlank { card.categoryLabel }
    val cleanTitle = if (card.type == "parcel" && !card.code.isNullOrBlank()) {
        "取件码 ${card.code}"
    } else {
        card.title.trim()
    }
    val rideCompact = if (card.type == "ride") {
        listOfNotNull(
            card.plate?.takeIf { it.isNotBlank() },
            card.driverName?.takeIf { it.isNotBlank() },
            card.carModel?.takeIf { it.isNotBlank() }
        ).joinToString(" · ")
    } else ""
    val rawBody = rideCompact.ifBlank { card.currentStepLabel.ifBlank { card.text } }.trim()
    val cleanBody = if (rawBody.equals(cleanTitle, ignoreCase = true)) "" else rawBody

    AppCard(
        onClick = onClick,
        enabled = clickable,
        modifier = modifier,
        appImage = {
            if (realIcon != null) {
                Image(
                    bitmap = realIcon,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(accent),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = cardTypeIcon(card.type),
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        },
        appName = {
            Text(
                text = appHeader,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        time = {
            card.etaMinutes?.let { Text("${it}分") }
                ?: card.code?.let { Text(it) }
        },
        title = {
            Text(
                text = cleanTitle.ifBlank { appHeader },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (cleanBody.isNotBlank()) {
                Text(
                    text = cleanBody,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            // 小米手表通知栏同款横向进度轴（外卖/打车/快递/饮品/导航实时进度条 + 滑动图标）
            if (card.fromFocus) {
                Spacer(Modifier.height(6.dp))
                CompactIslandProgressAxis(
                    fraction = card.progressFraction.coerceIn(0.1f, 1f),
                    accent = accent,
                    icon = cardTypeIcon(card.type)
                )
            }
        }
    }
}

@Composable
private fun CompactIslandProgressAxis(
    fraction: Float,
    accent: Color,
    icon: ImageVector
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(20.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp)
                .padding(horizontal = 4.dp)
        ) {
            val cy = size.height / 2f
            val trackH = 4.dp.toPx()
            val trackTop = cy - trackH / 2f
            // 底轨
            drawRoundRect(
                color = Color(0x33FFFFFF),
                topLeft = Offset(0f, trackTop),
                size = Size(size.width, trackH),
                cornerRadius = CornerRadius(trackH / 2f, trackH / 2f)
            )
            // 已完成高亮段
            val activeW = (size.width * fraction).coerceIn(trackH, size.width)
            drawRoundRect(
                color = accent,
                topLeft = Offset(0f, trackTop),
                size = Size(activeW, trackH),
                cornerRadius = CornerRadius(trackH / 2f, trackH / 2f)
            )
            // 起点 / 终点小圆点
            drawCircle(color = accent, radius = 3.dp.toPx(), center = Offset(3.dp.toPx(), cy))
            drawCircle(
                color = if (fraction >= 0.98f) accent else Color(0x66FFFFFF),
                radius = 3.dp.toPx(),
                center = Offset(size.width - 3.dp.toPx(), cy)
            )
            // 进度滑块光晕圆标
            val thumbX = activeW.coerceIn(9.dp.toPx(), size.width - 9.dp.toPx())
            drawCircle(color = accent.copy(alpha = 0.28f), radius = 10.dp.toPx(), center = Offset(thumbX, cy))
            drawCircle(color = accent, radius = 8.dp.toPx(), center = Offset(thumbX, cy))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val w = fraction.coerceIn(0.06f, 0.94f)
            if (w > 0.06f) Spacer(Modifier.weight(w))
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(11.dp)
            )
            if (1f - w > 0.06f) Spacer(Modifier.weight(1f - w))
        }
    }
}

fun cardTypeIcon(type: String): ImageVector = when (type) {
    "food" -> Icons.Default.Restaurant
    "ride" -> Icons.Default.DirectionsCar
    "parcel" -> Icons.Default.LocalShipping
    "coffee" -> Icons.Default.LocalCafe
    "nav" -> Icons.Default.Navigation
    "smscode" -> Icons.Default.Password
    else -> Icons.Default.Notifications
}
