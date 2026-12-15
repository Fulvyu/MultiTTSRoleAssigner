package com.multitts.assigner.ui.components

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.data.model.TierCutoffs
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.ui.theme.LocalBentoPalette
import com.multitts.assigner.ui.theme.tierTextColor
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * 图二同款 Bento 极简大圆角卡片。
 */
@Composable
fun BentoCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 22.dp,
    borderColor: Color? = null,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = LocalBentoPalette.current
    val shape = RoundedCornerShape(cornerRadius)
    val baseModifier = modifier
        .clip(shape)
        .let { if (onClick != null) it.clickable(onClick = onClick) else it }

    Surface(
        modifier = baseModifier,
        shape = shape,
        color = palette.card,
        border = BorderStroke(if (borderColor != null) 1.5.dp else 1.dp, borderColor ?: palette.border),
        shadowElevation = if (palette.isDark) 0.dp else 1.5.dp
    ) {
        Column(modifier = Modifier.padding(contentPadding), content = content)
    }
}

/**
 * 嵌于 Bento 卡片内部的极浅灰圆角子项条。
 */
@Composable
fun BentoNestedTile(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 14.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val palette = LocalBentoPalette.current
    val shape = RoundedCornerShape(cornerRadius)
    Surface(
        modifier = modifier
            .clip(shape)
            .let { if (onClick != null) it.clickable(onClick = onClick) else it },
        shape = shape,
        color = palette.nestedTile
    ) {
        content()
    }
}

/**
 * 图二同款“规则 | 全局 | 直连”分段胶囊选择器。
 */
@Composable
fun <T> BentoSegmentedBar(
    items: List<T>,
    selected: T,
    labelProvider: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalBentoPalette.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = palette.card,
        border = BorderStroke(1.dp, palette.border)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items.forEach { item ->
                val isSelected = item == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (isSelected) palette.accent else Color.Transparent)
                        .clickable { onSelect(item) }
                        .padding(vertical = 8.dp, horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = labelProvider(item),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (isSelected) Color.White else palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * 图二同款“系统代理 / 虚拟网卡”双行圆角开关卡。
 */
@Composable
fun BentoToggleCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalBentoPalette.current
    BentoCard(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        onClick = { onCheckedChange(!checked) }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(if (checked) palette.accent else palette.nestedTile),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (checked) Color.White else palette.textSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = palette.accent,
                    uncheckedThumbColor = Color.White,
                    uncheckedTrackColor = palette.border,
                    uncheckedBorderColor = Color.Transparent
                )
            )
        }
    }
}

/**
 * 图二同款顶部状态仪表主卡：左显示绿点引擎运行状态与核心数字，右绘柔和浅蓝云朵波浪+大圆天蓝导入操作钮。
 */
@Composable
fun BentoStatusHeroCard(
    availableVoiceCount: Int,
    enabledEngineCount: Int,
    totalEngineCount: Int,
    onImportClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalBentoPalette.current
    val shape = RoundedCornerShape(24.dp)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = palette.card,
        border = BorderStroke(1.dp, palette.border),
        shadowElevation = if (palette.isDark) 0.dp else 2.dp
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            // 右侧淡冰蓝有机波浪云朵背景装饰
            Canvas(
                modifier = Modifier
                    .matchParentSize()
                    .clip(shape)
            ) {
                val w = size.width
                val h = size.height
                val path = Path().apply {
                    moveTo(w * 0.56f, 0f)
                    cubicTo(w * 0.46f, h * 0.35f, w * 0.62f, h * 0.62f, w * 0.45f, h)
                    lineTo(w, h)
                    lineTo(w, 0f)
                    close()
                }
                drawPath(path = path, color = palette.accentSoft.copy(alpha = 0.72f))
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "识别引擎",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textSecondary
                        )
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = palette.statusGreenBg
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(palette.statusGreen)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = "12层NER就绪",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.statusGreen
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = "$availableVoiceCount",
                            fontSize = 34.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = palette.textPrimary
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "可用音色",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary,
                            modifier = Modifier.padding(bottom = 5.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StatusTagChip(text = "引擎 $enabledEngineCount/$totalEngineCount")
                        StatusTagChip(text = "本地离线")
                    }
                }

                // 右侧大圆天蓝导入操作钮
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Surface(
                        modifier = Modifier
                            .size(66.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onImportClick),
                        shape = CircleShape,
                        color = palette.accent,
                        shadowElevation = 6.dp
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "导入小说",
                                tint = Color.White,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "导入小说",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.accent
                    )
                }
            }
        }
    }
}

@Composable
fun StatusTagChip(
    text: String,
    modifier: Modifier = Modifier,
    containerColor: Color? = null,
    textColor: Color? = null
) {
    val palette = LocalBentoPalette.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        color = containerColor ?: palette.nestedTile
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = textColor ?: palette.textSecondary
        )
    }
}

/**
 * 图二同款柔和圆角胶囊搜索栏。
 */
@Composable
fun BentoSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier
) {
    val palette = LocalBentoPalette.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = palette.card,
        border = BorderStroke(1.dp, palette.border)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = palette.textSecondary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Box(modifier = Modifier.weight(1f)) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary.copy(alpha = 0.7f)
                    )
                }
                    BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = TextStyle(
                        color = palette.textPrimary,
                        fontSize = 15.sp
                    ),
                    cursorBrush = SolidColor(palette.accent),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

/**
 * 贴合仪表盘参考图的 Bento / M3 Expressive 圆角分段滑块：
 * 天蓝激活圆角轨 + 两侧留白缝隙的竖直胶囊手柄 + 浅灰未激活轨 + 右端精致蓝止点。
 */
@Composable
fun BentoExpressiveSlider(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    stepSize: Float = 1f,
    enabled: Boolean = true,
    activeColor: Color? = null,
    trackHeight: Dp = 12.dp,
    onValueChangeFinished: (() -> Unit)? = null
) {
    val palette = LocalBentoPalette.current
    val haptic = LocalHapticFeedback.current
    val accent = activeColor ?: palette.accent
    val effectiveAccent = if (enabled) accent else palette.textSecondary.copy(alpha = 0.4f)
    val inactiveTrackColor = if (palette.isDark) {
        palette.nestedTile
    } else {
        accent.copy(alpha = 0.14f)
    }

    var isDragging by remember { mutableStateOf(false) }
    val thumbWidth by animateDpAsState(
        targetValue = if (isDragging) 6.5.dp else 4.5.dp,
        label = "sliderThumbWidth"
    )

    val latestValue by rememberUpdatedState(value)
    val latestRange by rememberUpdatedState(valueRange)
    val latestStep by rememberUpdatedState(stepSize)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)

    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-5f)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)

    fun computeSnappedFromX(xPx: Float, widthPx: Float): Float {
        val usable = widthPx.coerceAtLeast(1f)
        val rawFrac = (xPx / usable).coerceIn(0f, 1f)
        val r = latestRange
        val s = (r.endInclusive - r.start).coerceAtLeast(1e-5f)
        val raw = r.start + rawFrac * s
        val step = latestStep
        return if (step > 0f) {
            val steps = round((raw - r.start) / step)
            (r.start + steps * step).coerceIn(r.start, r.endInclusive)
        } else {
            raw.coerceIn(r.start, r.endInclusive)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    if (!latestEnabled) return@detectTapGestures
                    val snapped = computeSnappedFromX(offset.x, size.width.toFloat())
                    if (snapped != latestValue) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        latestOnChange(snapped)
                    }
                    latestOnFinished?.invoke()
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        if (!latestEnabled) return@detectHorizontalDragGestures
                        isDragging = true
                        val snapped = computeSnappedFromX(offset.x, size.width.toFloat())
                        if (snapped != latestValue) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            latestOnChange(snapped)
                        }
                    },
                    onHorizontalDrag = { change, _ ->
                        if (!latestEnabled) return@detectHorizontalDragGestures
                        change.consume()
                        val snapped = computeSnappedFromX(change.position.x, size.width.toFloat())
                        if (snapped != latestValue) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            latestOnChange(snapped)
                        }
                    },
                    onDragEnd = {
                        if (isDragging) {
                            isDragging = false
                            latestOnFinished?.invoke()
                        }
                    },
                    onDragCancel = {
                        if (isDragging) {
                            isDragging = false
                            latestOnFinished?.invoke()
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val cy = size.height / 2f
            val trackH = trackHeight.toPx()
            val trackR = trackH / 2f
            val thumbW = thumbWidth.toPx()
            val thumbH = 24.dp.toPx()
            val thumbR = thumbW / 2f
            val gapPx = 5.dp.toPx()

            val padX = thumbW / 2f + 2.dp.toPx()
            val usableW = (w - padX * 2f).coerceAtLeast(1f)
            val thumbCenterX = padX + fraction * usableW

            // 1. 左侧天蓝激活圆角轨道（在手柄左侧预留 gapPx 空白缝隙）
            val activeEnd = (thumbCenterX - thumbW / 2f - gapPx).coerceAtLeast(0f)
            if (activeEnd > 2f) {
                drawRoundRect(
                    color = effectiveAccent,
                    topLeft = Offset(0f, cy - trackR),
                    size = Size(activeEnd, trackH),
                    cornerRadius = CornerRadius(trackR, trackR)
                )
            }

            // 2. 右侧浅灰未激活圆角轨道（从手柄右侧预留 gapPx 空白缝隙延伸至末端）
            val inactiveStart = (thumbCenterX + thumbW / 2f + gapPx).coerceAtMost(w)
            val inactiveW = (w - inactiveStart).coerceAtLeast(0f)
            if (inactiveW > 2f) {
                drawRoundRect(
                    color = inactiveTrackColor,
                    topLeft = Offset(inactiveStart, cy - trackR),
                    size = Size(inactiveW, trackH),
                    cornerRadius = CornerRadius(trackR, trackR)
                )
            }

            // 3. 右端小圆止点装饰（与参考图“配置”卡进度条右端蓝色圆点一致）
            if (fraction < 0.96f && inactiveW > trackH) {
                drawCircle(
                    color = effectiveAccent,
                    radius = 2.2.dp.toPx(),
                    center = Offset(w - trackR, cy)
                )
            }

            // 4. 中央竖直圆角胶囊手柄
            drawRoundRect(
                color = effectiveAccent,
                topLeft = Offset(thumbCenterX - thumbW / 2f, cy - thumbH / 2f),
                size = Size(thumbW, thumbH),
                cornerRadius = CornerRadius(thumbR, thumbR)
            )
        }
    }
}

/**
 * 仿参考图“内存信息”的多段留白圆角胶囊占比条，实时预览 S/A/B/C/D 五档所占音色池比例。
 */
@Composable
fun BentoTierDistributionBar(
    cutoffs: TierCutoffs,
    modifier: Modifier = Modifier
) {
    val palette = LocalBentoPalette.current
    val c = cutoffs.normalized()
    val sShare = c.sPercent
    val aShare = (c.aPercent - c.sPercent).coerceAtLeast(1)
    val bShare = (c.bPercent - c.aPercent).coerceAtLeast(1)
    val cShare = (c.cPercent - c.bPercent).coerceAtLeast(1)
    val dShare = (100 - c.cPercent).coerceAtLeast(1)

    val segments = listOf(
        Triple(VoiceTier.S, sShare, tierTextColor(VoiceTier.S, palette.isDark)),
        Triple(VoiceTier.A, aShare, tierTextColor(VoiceTier.A, palette.isDark)),
        Triple(VoiceTier.B, bShare, tierTextColor(VoiceTier.B, palette.isDark)),
        Triple(VoiceTier.C, cShare, tierTextColor(VoiceTier.C, palette.isDark)),
        Triple(VoiceTier.D, dShare, palette.border)
    )

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            segments.forEach { (_, weightVal, segColor) ->
                Box(
                    modifier = Modifier
                        .weight(weightVal.toFloat())
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(segColor)
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            segments.forEach { (tier, share, segColor) ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (tier == VoiceTier.D) palette.textSecondary.copy(alpha = 0.5f) else segColor)
                    )
                    Text(
                        text = "${tier.badge} $share%",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

/**
 * 可复用的 S/A/B/C/D 百分比切线滑块组，在设置页与音色库弹窗间共用。
 */
@Composable
fun TierCutoffsEditorContent(
    cutoffs: TierCutoffs,
    onChange: (TierCutoffs) -> Unit,
    onResetDefault: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalBentoPalette.current
    val c = cutoffs.normalized()

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BentoTierDistributionBar(cutoffs = c)

        TierCutoffSliderRow(
            tier = VoiceTier.S,
            title = "S 级（前 ${c.sPercent}%）",
            shareText = "占 ${c.sPercent}%",
            value = c.sPercent.toFloat(),
            onValueChange = { v -> onChange(c.withUpdatedS(v.roundToInt())) }
        )
        TierCutoffSliderRow(
            tier = VoiceTier.A,
            title = "A 级（累计前 ${c.aPercent}%）",
            shareText = "占 ${c.aPercent - c.sPercent}%",
            value = c.aPercent.toFloat(),
            onValueChange = { v -> onChange(c.withUpdatedA(v.roundToInt())) }
        )
        TierCutoffSliderRow(
            tier = VoiceTier.B,
            title = "B 级（累计前 ${c.bPercent}%）",
            shareText = "占 ${c.bPercent - c.aPercent}%",
            value = c.bPercent.toFloat(),
            onValueChange = { v -> onChange(c.withUpdatedB(v.roundToInt())) }
        )
        TierCutoffSliderRow(
            tier = VoiceTier.C,
            title = "C 级（累计前 ${c.cPercent}%）",
            shareText = "占 ${c.cPercent - c.bPercent}%",
            value = c.cPercent.toFloat(),
            onValueChange = { v -> onChange(c.withUpdatedC(v.roundToInt())) }
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "D 级兜底占剩余 ${100 - c.cPercent}%",
                style = MaterialTheme.typography.labelSmall,
                color = palette.textSecondary
            )
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onResetDefault),
                shape = RoundedCornerShape(10.dp),
                color = palette.accentSoft
            ) {
                Text(
                    text = "恢复默认比例",
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.accent
                )
            }
        }
    }
}

@Composable
private fun TierCutoffSliderRow(
    tier: VoiceTier,
    title: String,
    shareText: String,
    value: Float,
    onValueChange: (Float) -> Unit
) {
    val palette = LocalBentoPalette.current
    val tierAccent = tierTextColor(tier, palette.isDark)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary
            )
            StatusTagChip(
                text = shareText,
                containerColor = palette.nestedTile,
                textColor = tierAccent
            )
        }
        BentoExpressiveSlider(
            value = value,
            valueRange = 5f..95f,
            stepSize = 1f,
            activeColor = tierAccent,
            trackHeight = 10.dp,
            onValueChange = onValueChange
        )
    }
}
