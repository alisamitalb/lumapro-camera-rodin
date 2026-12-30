package com.lumapro.camera.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.NightlightRound
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumapro.camera.camera.LiveTrackingOverlay
import com.lumapro.camera.camera.NativeFeatureVerdict
import com.lumapro.camera.camera.RodinFeatureStatus
import com.lumapro.camera.model.AiSceneSuggestion
import com.lumapro.camera.model.CaptureStage
import com.lumapro.camera.model.CustomCameraPreset
import com.lumapro.camera.model.GridStyle
import com.lumapro.camera.model.LongExposureDuration
import com.lumapro.camera.model.NightModeSetting
import com.lumapro.camera.model.PhotographicStylePalette
import com.lumapro.camera.model.PortraitBokehShape
import com.lumapro.camera.model.PortraitEngineMode
import com.lumapro.camera.model.PortraitLightingMode
import com.lumapro.camera.model.PreserveSettingsConfig
import com.lumapro.camera.model.ShotQueueStatus
import com.lumapro.camera.model.TopBarTool
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt

// Shared Flagship Liquid Glass Tokens
internal val GlassSurfaceBg = Color(0xB8141418)
internal val GlassCardBg = Color(0xD41C1C20)
internal val GlassBorderBright = Color(0x2EFFFFFF)
internal val FlagshipYellow = Color(0xFFFFD60A)
internal val FlagshipYellowSoft = Color(0x30FFD60A)
internal val FlagshipGreen = Color(0xFF30D158)
internal val FlagshipRed = Color(0xFFFF3B30)
internal val FlagshipText = Color(0xFFFFFFFF)
internal val FlagshipMuted = Color(0xFF98989F)

internal val TabularNumStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum",
)

/**
 * Thicker High-Visibility Dual-Tone Composition Grids (Thirds / Golden / Diagonal / Square)
 * + Dual-Axis Pro Horizon Leveler with pitch dot & yellow level snap.
 */
@Composable
internal fun FlagshipCompositionOverlay(
    gridStyle: GridStyle,
    showLevel: Boolean,
    rollDeg: Float,
    pitchDeg: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val shadowColor = Color.Black.copy(alpha = 0.44f)
        val strokeColor = Color.White.copy(alpha = 0.56f)
        val shadowW = 2.8f
        val lineW = 1.25f

        fun drawDualLine(start: Offset, end: Offset) {
            drawLine(shadowColor, start, end, strokeWidth = shadowW)
            drawLine(strokeColor, start, end, strokeWidth = lineW)
        }

        when (gridStyle) {
            GridStyle.OFF -> Unit
            GridStyle.THIRDS -> {
                drawDualLine(Offset(w / 3f, 0f), Offset(w / 3f, h))
                drawDualLine(Offset(w * 2f / 3f, 0f), Offset(w * 2f / 3f, h))
                drawDualLine(Offset(0f, h / 3f), Offset(w, h / 3f))
                drawDualLine(Offset(0f, h * 2f / 3f), Offset(w, h * 2f / 3f))
            }
            GridStyle.GOLDEN -> {
                val g1 = 0.382f
                val g2 = 0.618f
                drawDualLine(Offset(w * g1, 0f), Offset(w * g1, h))
                drawDualLine(Offset(w * g2, 0f), Offset(w * g2, h))
                drawDualLine(Offset(0f, h * g1), Offset(w, h * g1))
                drawDualLine(Offset(0f, h * g2), Offset(w, h * g2))
            }
            GridStyle.DIAGONAL -> {
                drawDualLine(Offset(0f, 0f), Offset(w, h))
                drawDualLine(Offset(w, 0f), Offset(0f, h))
                drawDualLine(Offset(w / 2f, 0f), Offset(w / 2f, h))
                drawDualLine(Offset(0f, h / 2f), Offset(w, h / 2f))
            }
            GridStyle.SQUARE -> {
                val sq = minOf(w, h)
                val left = (w - sq) * 0.5f
                val top = (h - sq) * 0.5f
                drawDualLine(Offset(left, top), Offset(left + sq, top))
                drawDualLine(Offset(left, top + sq), Offset(left + sq, top + sq))
                drawDualLine(Offset(left, top), Offset(left, top + sq))
                drawDualLine(Offset(left + sq, top), Offset(left + sq, top + sq))
                // Inner 3x3 inside square
                drawDualLine(Offset(left + sq / 3f, top), Offset(left + sq / 3f, top + sq))
                drawDualLine(Offset(left + sq * 2f / 3f, top), Offset(left + sq * 2f / 3f, top + sq))
                drawDualLine(Offset(left, top + sq / 3f), Offset(left + sq, top + sq / 3f))
                drawDualLine(Offset(left, top + sq * 2f / 3f), Offset(left + sq, top + sq * 2f / 3f))
            }
        }

        if (showLevel && abs(rollDeg) < 22f && abs(pitchDeg) < 48f) {
            val center = Offset(w / 2f, h / 2f)
            val isLevel = abs(rollDeg) <= 0.85f && abs(pitchDeg) <= 14f
            val activeCol = if (isLevel) FlagshipYellow else Color.White.copy(alpha = 0.82f)
            val outerTick = 54f
            val innerGap = 28f

            // Fixed outer reference horizon ticks (dual-tone for legibility over sky/shadows)
            drawLine(shadowColor, Offset(center.x - outerTick, center.y), Offset(center.x - innerGap, center.y), 3.6f, StrokeCap.Round)
            drawLine(Color.White.copy(alpha = 0.45f), Offset(center.x - outerTick, center.y), Offset(center.x - innerGap, center.y), 1.6f, StrokeCap.Round)
            drawLine(shadowColor, Offset(center.x + innerGap, center.y), Offset(center.x + outerTick, center.y), 3.6f, StrokeCap.Round)
            drawLine(Color.White.copy(alpha = 0.45f), Offset(center.x + innerGap, center.y), Offset(center.x + outerTick, center.y), 1.6f, StrokeCap.Round)

            // Rotating roll horizon bar
            val pitchShiftY = (pitchDeg.coerceIn(-25f, 25f) * 1.15f)
            val barPivot = Offset(center.x, center.y + pitchShiftY)
            rotate(degrees = -rollDeg, pivot = barPivot) {
                val barHalf = if (isLevel) 26f else 22f
                drawLine(shadowColor, Offset(barPivot.x - barHalf, barPivot.y), Offset(barPivot.x + barHalf, barPivot.y), if (isLevel) 4.8f else 3.8f, StrokeCap.Round)
                drawLine(activeCol, Offset(barPivot.x - barHalf, barPivot.y), Offset(barPivot.x + barHalf, barPivot.y), if (isLevel) 2.8f else 1.8f, StrokeCap.Round)
            }
            // Center pitch alignment dot
            drawCircle(shadowColor, radius = 4.2f, center = center)
            drawCircle(if (isLevel) FlagshipYellow else Color.White.copy(alpha = 0.72f), radius = 2.4f, center = center)
        }
    }
}

/**
 * 100% LTR-Anchored iOS Focus Reticle + Vertical EV Sun Rail + Independently Draggable AE Metering Dot
 * + AE/AF Lock Badge. Uses `absoluteOffset` so Arabic RTL layout NEVER mirrors horizontal touch positions!
 */
@Composable
internal fun FlagshipFocusAndAeOverlay(
    focusPos: Offset,
    aePos: Offset?,
    tapId: Int,
    vfWidth: Float,
    vfHeight: Float,
    evComp: Int,
    aeAfLocked: Boolean,
    isManualFocus: Boolean,
    isDraggingEv: Boolean,
    onDragAeMeter: (Offset) -> Unit,
) {
    val density = LocalDensity.current
    val scaleAnim = remember(tapId) { Animatable(1.36f) }
    LaunchedEffect(tapId) {
        scaleAnim.animateTo(1.0f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium))
    }
    val pulseTransition = rememberInfiniteTransition(label = "focusPulseV15")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.68f,
        animationSpec = infiniteRepeatable(tween(520), RepeatMode.Reverse),
        label = "pulseAlphaV15"
    )

    val boxPx = with(density) { 74.dp.toPx() }
    val halfBox = boxPx * 0.5f
    val sunOnLeft = focusPos.x > vfWidth * 0.72f
    val railWidthPx = with(density) { 26.dp.toPx() }
    val decoupled = aePos != null

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(modifier = Modifier.fillMaxSize()) {
            // Subtle dashed link between Focus Box and independently dragged AE Metering Dot
            if (aePos != null) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawLine(
                        color = FlagshipYellow.copy(alpha = 0.45f),
                        start = focusPos,
                        end = aePos,
                        strokeWidth = 1.4f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
                    )
                }
            }

            // Focus Box + attached EV rail (absolute physical LTR pixel coordinates!)
            val leftX = if (sunOnLeft) (focusPos.x - halfBox - railWidthPx - 6f) else (focusPos.x - halfBox)
            val topY = focusPos.y - halfBox
            Box(
                modifier = Modifier.absoluteOffset {
                    IntOffset(
                        leftX.coerceIn(4f, (vfWidth - boxPx - 8f).coerceAtLeast(4f)).roundToInt(),
                        topY.coerceIn(4f, (vfHeight - boxPx - 24f).coerceAtLeast(4f)).roundToInt(),
                    )
                }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (sunOnLeft && !decoupled) {
                        FlagshipEvSunRail(
                            evComp = evComp,
                            active = isDraggingEv,
                            onStartDecoupleDrag = { delta ->
                                val next = Offset(
                                    (focusPos.x - 42f + delta.x).coerceIn(28f, vfWidth - 28f),
                                    (focusPos.y + delta.y).coerceIn(28f, vfHeight - 28f),
                                )
                                onDragAeMeter(next)
                            }
                        )
                    }

                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier
                                .size(74.dp)
                                .scale(scaleAnim.value)
                                .alpha(if (isDraggingEv || aeAfLocked) 1f else pulseAlpha)
                        ) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val s = size.width
                                val stroke = 1.7.dp.toPx()
                                val tick = 7.5.dp.toPx()
                                val col = FlagshipYellow
                                // Outer crisp shadow for legibility on white surfaces
                                drawRect(color = Color.Black.copy(alpha = 0.35f), style = Stroke(width = stroke + 1.4f))
                                drawRect(color = col, style = Stroke(width = stroke))
                                drawLine(col, Offset(s / 2f, 0f), Offset(s / 2f, tick), stroke)
                                drawLine(col, Offset(s / 2f, s - tick), Offset(s / 2f, s), stroke)
                                drawLine(col, Offset(0f, s / 2f), Offset(tick, s / 2f), stroke)
                                drawLine(col, Offset(s - tick, s / 2f), Offset(s, s / 2f), stroke)
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Surface(
                            color = GlassSurfaceBg,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(0.6.dp, FlagshipYellow.copy(alpha = if (aeAfLocked) 0.9f else 0.55f))
                        ) {
                            val prefix = when {
                                aeAfLocked -> "AE/AF LOCK"
                                isManualFocus -> "MF"
                                else -> "AF"
                            }
                            val evStr = if (evComp != 0) " ${if (evComp > 0) "+" else ""}$evComp" else ""
                            Text(
                                text = prefix + evStr,
                                color = FlagshipYellow,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                style = TabularNumStyle,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }

                    if (!sunOnLeft && !decoupled) {
                        FlagshipEvSunRail(
                            evComp = evComp,
                            active = isDraggingEv,
                            onStartDecoupleDrag = { delta ->
                                val next = Offset(
                                    (focusPos.x + 42f + delta.x).coerceIn(28f, vfWidth - 28f),
                                    (focusPos.y + delta.y).coerceIn(28f, vfHeight - 28f),
                                )
                                onDragAeMeter(next)
                            }
                        )
                    }
                }
            }

            // Independently Draggable Decoupled AE Metering Dot (when dragged away from focus!)
            if (aePos != null) {
                val dotHalf = with(density) { 21.dp.toPx() }
                var liveAePos by remember(aePos) { mutableStateOf(aePos) }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .absoluteOffset {
                            IntOffset(
                                (liveAePos.x - dotHalf).coerceIn(4f, (vfWidth - dotHalf * 2f).coerceAtLeast(4f)).roundToInt(),
                                (liveAePos.y - dotHalf).coerceIn(4f, (vfHeight - dotHalf * 2f).coerceAtLeast(4f)).roundToInt(),
                            )
                        }
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(GlassSurfaceBg)
                        .border(1.4.dp, FlagshipYellow, CircleShape)
                        .pointerInput(vfWidth, vfHeight) {
                            detectDragGestures { change, drag ->
                                change.consume()
                                val next = Offset(
                                    (liveAePos.x + drag.x).coerceIn(24f, vfWidth - 24f),
                                    (liveAePos.y + drag.y).coerceIn(24f, vfHeight - 24f),
                                )
                                liveAePos = next
                                onDragAeMeter(next)
                            }
                        }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WbSunny,
                        contentDescription = "AE Meter",
                        tint = FlagshipYellow,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun FlagshipEvSunRail(
    evComp: Int,
    active: Boolean,
    onStartDecoupleDrag: (Offset) -> Unit,
) {
    val norm = ((evComp + 12) / 24f).coerceIn(0f, 1f)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(24.dp)
            .height(84.dp)
            .pointerInput(Unit) {
                var accum = Offset.Zero
                detectDragGestures(
                    onDragStart = { accum = Offset.Zero },
                    onDrag = { change, drag ->
                        // Horizontal drag on the sun icon detaches it into independent AE metering dot!
                        accum += drag
                        if (abs(accum.x) > 16f && abs(accum.x) > abs(accum.y) * 1.15f) {
                            change.consume()
                            onStartDecoupleDrag(accum)
                        }
                    }
                )
            }
    ) {
        if (active || evComp != 0) {
            Box(
                modifier = Modifier
                    .width(1.4.dp)
                    .height(74.dp)
                    .background(FlagshipYellow.copy(alpha = 0.72f))
            )
        }
        val yOffsetDp = ((0.5f - norm) * 56f).dp
        Icon(
            imageVector = Icons.Rounded.WbSunny,
            contentDescription = "EV / AE",
            tint = FlagshipYellow,
            modifier = Modifier
                .absoluteOffset(y = yOffsetDp)
                .size(17.dp)
        )
    }
}

/**
 * Quick Focal-Length Optical Pills (`0.6x` · `24` · `28` · `35` · `48` mm) in strict LTR order
 * with spring scale transitions & physical device-orientation icon rotation!
 */
@Composable
internal fun FlagshipFocalLengthBar(
    activeZoom: Float,
    isUltrawide: Boolean,
    hasUltrawide: Boolean,
    isFront: Boolean,
    wheelOpen: Boolean,
    iconRotationDeg: Float,
    onSelectFocalMm: (Int) -> Unit,
    onToggleWheel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    data class FocalItem(val mm: Int, val label: String, val ratio: Float)

    val items = remember(hasUltrawide, isFront) {
        if (isFront) {
            listOf(FocalItem(24, "1x", 1.0f))
        } else {
            buildList {
                if (hasUltrawide) add(FocalItem(0, ".6", 0.6f))
                add(FocalItem(24, "24", 1.0f))
                add(FocalItem(28, "28", 1.17f))
                add(FocalItem(35, "35", 1.46f))
                add(FocalItem(48, "48", 2.0f))
            }
        }
    }

    val effectiveRatio = if (isUltrawide) 0.6f else activeZoom
    val selectedIdx = remember(items, effectiveRatio) {
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        items.forEachIndexed { idx, it ->
            val d = abs(effectiveRatio - it.ratio)
            if (d < bestDist) {
                bestDist = d
                bestIdx = idx
            }
        }
        bestIdx
    }

    val rotAnim by animateFloatAsState(
        targetValue = iconRotationDeg,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow),
        label = "focalRot"
    )

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Surface(
            color = GlassSurfaceBg,
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(0.7.dp, if (wheelOpen) FlagshipYellow.copy(alpha = 0.72f) else GlassBorderBright),
            modifier = modifier
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.5.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items.forEachIndexed { idx, item ->
                    val isSelected = idx == selectedIdx
                    val bg by animateColorAsState(if (isSelected) Color(0xFF2D2D32) else Color.Transparent, label = "fBg")
                    val scale by animateFloatAsState(
                        targetValue = if (isSelected) 1.06f else 0.94f,
                        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                        label = "fScale"
                    )
                    val displayLabel = when {
                        isSelected && effectiveRatio > 2.25f -> "${"%.1f".format(effectiveRatio)}x"
                        isSelected && item.mm == 0 -> ".6x"
                        isSelected && item.mm > 0 -> "${item.mm}mm"
                        else -> item.label
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .height(31.dp)
                            .scale(scale)
                            .clip(RoundedCornerShape(999.dp))
                            .background(bg)
                            .border(
                                width = if (isSelected) 0.85.dp else 0.dp,
                                color = if (isSelected) FlagshipYellow.copy(alpha = 0.65f) else Color.Transparent,
                                shape = RoundedCornerShape(999.dp)
                            )
                            .clickable {
                                if (isSelected && !isFront && item.mm != 0) {
                                    onToggleWheel()
                                } else {
                                    onSelectFocalMm(item.mm)
                                }
                            }
                            .padding(horizontal = if (isSelected) 9.dp else 7.dp)
                    ) {
                        Text(
                            text = displayLabel,
                            color = if (isSelected) FlagshipYellow else FlagshipText.copy(alpha = 0.86f),
                            fontSize = if (isSelected) 10.sp else 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            style = TabularNumStyle,
                            maxLines = 1,
                            modifier = Modifier.graphicsLayer { rotationZ = rotAnim }
                        )
                    }
                }
            }
        }
    }
}

/**
 * Leica/Sony-inspired C1 / C2 / C3 Custom Camera Presets Pill Strip:
 * Tap = Recall saved rig · Long-press = Save current camera rig into that slot.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FlagshipCustomPresetsStrip(
    presets: List<CustomCameraPreset>,
    activeSlot: Int?,
    enabled: Boolean,
    onRecall: (Int) -> Unit,
    onSaveLongPress: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            presets.forEach { p ->
                val selected = activeSlot == p.slotId
                val bg by animateColorAsState(if (selected) FlagshipYellowSoft else GlassSurfaceBg, label = "cSlotBg")
                val brd by animateColorAsState(if (selected) FlagshipYellow else GlassBorderBright, label = "cSlotBrd")
                Surface(
                    color = bg,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(0.7.dp, brd),
                    modifier = Modifier
                        .height(26.dp)
                        .combinedClickable(
                            enabled = enabled,
                            onClick = { onRecall(p.slotId) },
                            onLongClick = { onSaveLongPress(p.slotId) },
                        )
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(horizontal = 8.dp)
                    ) {
                        Text(
                            text = "C${p.slotId}",
                            color = if (selected) FlagshipYellow else FlagshipText,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            style = TabularNumStyle,
                        )
                        if (selected) {
                            Text(
                                text = p.name,
                                color = FlagshipYellow.copy(alpha = 0.88f),
                                fontSize = 9.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Tactile Curved Haptic Precision Rotary Dial (EV, ISO, Shutter, WB Kelvin, WB Tint, MF):
 * Always LTR so dragging left decreases and dragging right increases naturally!
 */
@Composable
internal fun HapticRotaryDial(
    label: String,
    valueText: String,
    normalizedValue: Float,
    tickCount: Int = 41,
    accentBrush: Brush? = null,
    onValueChange: (Float) -> Unit,
    onHapticTick: () -> Unit,
    onDragStateChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var lastDetentIdx by remember { mutableIntStateOf((normalizedValue * tickCount).roundToInt()) }
    var currentNorm by remember { mutableFloatStateOf(normalizedValue.coerceIn(0f, 1f)) }
    LaunchedEffect(normalizedValue) {
        currentNorm = normalizedValue.coerceIn(0f, 1f)
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(label, color = FlagshipMuted, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                Text(
                    text = valueText,
                    color = FlagshipYellow,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    style = TabularNumStyle,
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF1C1C20))
                    .border(0.6.dp, GlassBorderBright, RoundedCornerShape(14.dp))
                    .pointerInput(tickCount) {
                        detectHorizontalDragGestures(
                            onDragStart = { onDragStateChanged(true) },
                            onDragEnd = { onDragStateChanged(false) },
                            onDragCancel = { onDragStateChanged(false) },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val deltaNorm = dragAmount / (size.width.toFloat().coerceAtLeast(1f) * 0.85f)
                                val next = (currentNorm + deltaNorm).coerceIn(0f, 1f)
                                currentNorm = next
                                val idx = (next * tickCount).roundToInt()
                                if (idx != lastDetentIdx) {
                                    lastDetentIdx = idx
                                    onHapticTick()
                                }
                                onValueChange(next)
                            }
                        )
                    }
            ) {
                // Optional color gradient rail (for Kelvin / Green-Magenta Tint)
                if (accentBrush != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(accentBrush)
                    )
                }

                Canvas(modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 5.dp)) {
                    val w = size.width
                    val h = size.height
                    val centerX = w * 0.5f
                    val spacing = w / 22f
                    val offsetUnits = currentNorm * tickCount

                    for (i in 0..tickCount) {
                        val rel = i - offsetUnits
                        val x = centerX + rel * spacing
                        if (x < 0f || x > w) continue
                        val edgeRatio = (abs(x - centerX) / (w * 0.5f)).coerceIn(0f, 1f)
                        val curveFactor = cos(edgeRatio * 1.32f).coerceIn(0.15f, 1f)
                        val isMajor = i % 5 == 0
                        val tickH = (if (isMajor) h * 0.68f else h * 0.42f) * curveFactor
                        val yBot = h * 0.88f
                        val alpha = (0.18f + 0.72f * curveFactor) * (if (isMajor) 1f else 0.72f)
                        drawLine(
                            color = Color.White.copy(alpha = alpha),
                            start = Offset(x, yBot - tickH),
                            end = Offset(x, yBot),
                            strokeWidth = if (isMajor) 2.2f else 1.3f,
                            cap = StrokeCap.Round
                        )
                    }
                    // Center yellow precision needle
                    drawLine(
                        color = FlagshipYellow,
                        start = Offset(centerX, 2f),
                        end = Offset(centerX, h * 0.94f),
                        strokeWidth = 3.0f,
                        cap = StrokeCap.Round
                    )
                }
            }
        }
    }
}

/**
 * Compact Liquid Glass Shot Queue & Minimal Corner Status Pill (replaces noisy full-width Toasts).
 */
@Composable
internal fun FlagshipCornerStatusPills(
    queue: ShotQueueStatus,
    aeAfLocked: Boolean,
    cornerStatus: String?,
    onUnlockAeAf: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        if (aeAfLocked) {
            Surface(
                color = FlagshipYellow,
                shape = RoundedCornerShape(999.dp),
                modifier = Modifier.clickable(onClick = onUnlockAeAf)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                ) {
                    Icon(Icons.Rounded.Lock, contentDescription = null, tint = Color.Black, modifier = Modifier.size(11.dp))
                    Text("AE/AF LOCK", color = Color.Black, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold, style = TabularNumStyle)
                }
            }
        }

        if (queue.totalInFlight > 0) {
            Surface(
                color = GlassSurfaceBg,
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(0.7.dp, FlagshipYellow.copy(alpha = 0.7f))
            ) {
                val label = buildString {
                    append("⚡ ")
                    append(queue.totalInFlight)
                    if (queue.thermalThrottleNote != null) {
                        append(" · ")
                        append(queue.thermalThrottleNote)
                    }
                }
                Text(
                    text = label,
                    color = FlagshipYellow,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    style = TabularNumStyle,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                )
            }
        } else if (cornerStatus != null) {
            Surface(
                color = GlassSurfaceBg,
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(0.6.dp, GlassBorderBright)
            ) {
                Text(
                    text = cornerStatus,
                    color = FlagshipText.copy(alpha = 0.92f),
                    fontSize = 9.5.sp,
                    maxLines = 1,
                    style = TabularNumStyle,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                )
            }
        }
    }
}

/**
 * Settings Panel: Customize Top Toolbar (add, remove, reorder quick toggles).
 */
@Composable
internal fun CustomizeTopBarSettingsCard(
    activeTools: List<TopBarTool>,
    onToggleTool: (TopBarTool) -> Unit,
    onMoveTool: (TopBarTool, Int) -> Unit,
    onReset: () -> Unit,
) {
    Surface(
        color = GlassCardBg,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(0.5.dp, GlassBorderBright),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("تخصيص الشريط العلوي", color = FlagshipYellow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(
                    text = "افتراضي",
                    color = FlagshipMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.clickable(onClick = onReset).padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }

            // Show active tools first in exact order (with up/down reorder arrows), then inactive tools
            val orderedAll = activeTools + TopBarTool.entries.filter { it !in activeTools }
            orderedAll.forEach { tool ->
                val activeIdx = activeTools.indexOf(tool)
                val isActive = activeIdx >= 0
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (isActive) {
                            Icon(
                                Icons.Rounded.KeyboardArrowUp,
                                contentDescription = "أعلى",
                                tint = if (activeIdx > 0) FlagshipText else FlagshipMuted.copy(alpha = 0.3f),
                                modifier = Modifier
                                    .size(20.dp)
                                    .clickable(enabled = activeIdx > 0) { onMoveTool(tool, -1) }
                            )
                            Icon(
                                Icons.Rounded.KeyboardArrowDown,
                                contentDescription = "أسفل",
                                tint = if (activeIdx < activeTools.lastIndex) FlagshipText else FlagshipMuted.copy(alpha = 0.3f),
                                modifier = Modifier
                                    .size(20.dp)
                                    .clickable(enabled = activeIdx < activeTools.lastIndex) { onMoveTool(tool, 1) }
                            )
                        } else {
                            Spacer(Modifier.width(46.dp))
                        }
                        Text(
                            text = "${tool.labelAr} (${tool.shortLabel})",
                            color = if (isActive) FlagshipText else FlagshipMuted,
                            fontSize = 11.5.sp
                        )
                    }
                    Switch(
                        checked = isActive,
                        onCheckedChange = { onToggleTool(tool) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = FlagshipYellow,
                            uncheckedThumbColor = FlagshipMuted,
                            uncheckedTrackColor = Color(0xFF2C2C30),
                        )
                    )
                }
            }
        }
    }
}

/**
 * Settings Panel: iPhone-style Preserve Settings switches.
 */
@Composable
internal fun PreserveSettingsCard(
    config: PreserveSettingsConfig,
    onUpdate: ((PreserveSettingsConfig) -> PreserveSettingsConfig) -> Unit,
) {
    Surface(
        color = GlassCardBg,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(0.5.dp, GlassBorderBright),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("حفظ الإعدادات (Preserve Settings)", color = FlagshipYellow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            FlagshipSwitchItem("تذكر آخر وضع تصوير", config.preserveMode) { v -> onUpdate { it.copy(preserveMode = v) } }
            FlagshipSwitchItem("تذكر تعريض EV", config.preserveExposure) { v -> onUpdate { it.copy(preserveExposure = v) } }
            FlagshipSwitchItem("تذكر الفلتر / الستايل", config.preserveStyleAndLut) { v -> onUpdate { it.copy(preserveStyleAndLut = v) } }
            FlagshipSwitchItem("تذكر إعدادات Pro (ISO / WB)", config.preserveProControls) { v -> onUpdate { it.copy(preserveProControls = v) } }
            FlagshipSwitchItem("تذكر ملف ألوان الفيديو Natural", config.preserveVideoNatural) { v -> onUpdate { it.copy(preserveVideoNatural = v) } }
        }
    }
}

@Composable
private fun FlagshipSwitchItem(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(title, color = FlagshipText, fontSize = 11.5.sp)
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = FlagshipYellow,
                uncheckedThumbColor = FlagshipMuted,
                uncheckedTrackColor = Color(0xFF2C2C30),
            )
        )
    }
}

/**
 * Phase 5B Two-Stage Capture Feedback Banner:
 * - Stage 1 (HOLD_STILL): "ابقَ ثابتاً · Hold still (5/15)" while sensor collects RAW frames
 * - Stage 2 (PROCESSING): Instantly switches to "جارٍ المعالجة… · Processing…" after DetachedBurst handoff
 *   so the user knows it is 100% safe to move the phone or fire the next shot!
 */
@Composable
internal fun CaptureStageBanner(
    stage: CaptureStage,
    collected: Int,
    target: Int,
    fastUi: Boolean,
    modifier: Modifier = Modifier,
) {
    if (stage == CaptureStage.IDLE) return
    val isHold = stage == CaptureStage.HOLD_STILL
    val bgColor = when {
        fastUi && isHold -> Color(0xEE2B2308)
        fastUi -> Color(0xEE0D2618)
        isHold -> Color(0xCC241C06)
        else -> Color(0xCC0A1F14)
    }
    val accent = if (isHold) FlagshipYellow else FlagshipGreen
    val frac = if (target > 0) (collected.toFloat() / target.toFloat()).coerceIn(0f, 1f) else 0f

    Surface(
        color = bgColor,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.72f)),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accent)
                )
                Text(
                    text = if (isHold) {
                        if (target > 1) "ابقَ ثابتاً · Hold still ($collected/$target)" else "ابقَ ثابتاً · Hold still"
                    } else {
                        "جارٍ المعالجة… · يمكنك التحرك"
                    },
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    style = TabularNumStyle,
                )
            }
            if (isHold && target > 1) {
                LinearProgressIndicator(
                    progress = { frac },
                    color = FlagshipYellow,
                    trackColor = Color.White.copy(alpha = 0.16f),
                    modifier = Modifier
                        .width(152.dp)
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                )
            }
        }
    }
}

/**
 * Lightweight One-Tap AI Scene Advisor Suggestion Pill (NEVER auto-switches without user tap!).
 */
@Composable
internal fun AiSceneAdvisorPill(
    suggestion: AiSceneSuggestion,
    fastUi: Boolean,
    onApply: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = if (fastUi) Color(0xEC16161B) else Color(0xCC14141A),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, FlagshipYellow.copy(alpha = 0.55f)),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = FlagshipYellow,
                modifier = Modifier.size(15.dp)
            )
            Column(
                modifier = Modifier.clickable(onClick = onApply),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = suggestion.type.titleAr,
                        color = FlagshipText,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Surface(
                        color = FlagshipYellow,
                        shape = RoundedCornerShape(9.dp)
                    ) {
                        Text(
                            text = suggestion.type.actionAr,
                            color = Color.Black,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.5.dp)
                        )
                    }
                }
                Text(
                    text = suggestion.detailAr,
                    color = FlagshipMuted,
                    fontSize = 9.5.sp,
                    maxLines = 1
                )
            }
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.12f))
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "تجاهل",
                    tint = FlagshipMuted,
                    modifier = Modifier.size(13.dp)
                )
            }
        }
    }
}

/**
 * Compact Smart Night (Off/Auto/Max) + Gyro Tripod Stability Badge Pill.
 */
@Composable
internal fun SmartNightAndTripodPill(
    setting: NightModeSetting,
    autoNightRecommended: Boolean,
    isTripodStable: Boolean,
    fastUi: Boolean,
    onCycleNight: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = setting == NightModeSetting.MAX || (setting == NightModeSetting.AUTO && autoNightRecommended)
    val bg = if (fastUi) Color(0xE816161A) else GlassSurfaceBg
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Surface(
            color = if (active) Color(0xCC2C2305) else bg,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(0.75.dp, if (active) FlagshipYellow else GlassBorderBright),
            modifier = Modifier.clickable(onClick = onCycleNight)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.NightlightRound,
                    contentDescription = "ليلي",
                    tint = if (active) FlagshipYellow else FlagshipMuted,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = if (setting == NightModeSetting.AUTO && autoNightRecommended) "ليلي تلقائي ●"
                    else "ليلي: ${setting.badge}",
                    color = if (active) FlagshipYellow else FlagshipText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    style = TabularNumStyle,
                )
            }
        }
        if (isTripodStable) {
            Surface(
                color = Color(0xCC0C2618),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(0.75.dp, FlagshipGreen.copy(alpha = 0.7f)),
            ) {
                Text(
                    text = "TRIPOD · 32F",
                    color = FlagshipGreen,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    style = TabularNumStyle,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                )
            }
        }
    }
}

/**
 * Crisp 1s / 2s / 4s / 8s Duration Selector for Computational Long Exposure Mode.
 */
@Composable
internal fun LongExposureDurationBar(
    selected: LongExposureDuration,
    onSelect: (LongExposureDuration) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = GlassSurfaceBg,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.6.dp, GlassBorderBright),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "تعريض",
                color = FlagshipMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            LongExposureDuration.entries.forEach { d ->
                val isSel = d == selected
                Surface(
                    color = if (isSel) FlagshipYellow else Color.Transparent,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.clickable { onSelect(d) }
                ) {
                    Text(
                        text = "${d.label} (${d.targetFrames}F)",
                        color = if (isSel) Color.Black else FlagshipText,
                        fontSize = 10.5.sp,
                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                        style = TabularNumStyle,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

/**
 * Authentic iOS 18 Pro Next-Gen Photographic Styles 2D Control Pad (Tone x Color + Undertone Warmth)
 * driving real Vulkan 1.3 + GLSL skin-tone-protected shader math!
 */
@Composable
internal fun PhotographicStylePad2D(
    selectedPalette: PhotographicStylePalette,
    styleTone: Float,
    styleColor: Float,
    warmth: Float,
    onSelectPalette: (PhotographicStylePalette) -> Unit,
    onDragToneColor: (tone: Float, color: Float) -> Unit,
    onWarmthChange: (Float) -> Unit,
    onReset: () -> Unit,
    onDetentTick: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 9 Quick iOS Photographic Style Palette Pills
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            PhotographicStylePalette.entries.forEach { pal ->
                val isSel = pal == selectedPalette &&
                    abs(styleTone - pal.tone) < 0.08f &&
                    abs(styleColor - pal.color) < 0.08f
                Surface(
                    color = if (isSel) FlagshipYellow else Color(0xFF1F1F24),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.6.dp, if (isSel) FlagshipYellow else GlassBorderBright),
                    modifier = Modifier.clickable { onSelectPalette(pal) }
                ) {
                    Text(
                        text = pal.shortName,
                        color = if (isSel) Color.Black else FlagshipText,
                        fontSize = 10.5.sp,
                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }

        // Interactive 2D Tone (Y) x Color (X) Grid Pad wrapped in LTR so left/right drag never mirrors in Arabic!
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                var padW by remember { mutableFloatStateOf(160f) }
                var padH by remember { mutableFloatStateOf(128f) }
                var lastTickStepX by remember { mutableIntStateOf(0) }
                var lastTickStepY by remember { mutableIntStateOf(0) }

                Box(
                    modifier = Modifier
                        .size(width = 166.dp, height = 128.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            Brush.linearGradient(
                                colors = listOf(Color(0xFF151821), Color(0xFF1E1A18), Color(0xFF1A2226))
                            )
                        )
                        .border(1.dp, GlassBorderBright, RoundedCornerShape(14.dp))
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                padW = size.width.toFloat().coerceAtLeast(1f)
                                padH = size.height.toFloat().coerceAtLeast(1f)
                                val nextColor = ((offset.x / padW) * 2f - 1f).coerceIn(-1f, 1f)
                                val nextTone = (1f - (offset.y / padH) * 2f).coerceIn(-1f, 1f)
                                onDetentTick()
                                onDragToneColor(nextTone, nextColor)
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, _ ->
                                change.consume()
                                padW = size.width.toFloat().coerceAtLeast(1f)
                                padH = size.height.toFloat().coerceAtLeast(1f)
                                val nextColor = ((change.position.x / padW) * 2f - 1f).coerceIn(-1f, 1f)
                                val nextTone = (1f - (change.position.y / padH) * 2f).coerceIn(-1f, 1f)
                                val sx = (nextColor * 10f).roundToInt()
                                val sy = (nextTone * 10f).roundToInt()
                                if (sx != lastTickStepX || sy != lastTickStepY) {
                                    lastTickStepX = sx
                                    lastTickStepY = sy
                                    onDetentTick()
                                }
                                onDragToneColor(nextTone, nextColor)
                            }
                        }
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val w = size.width
                        val h = size.height
                        // Subtle 4x4 grid dots & center crosshairs
                        val gridColor = Color.White.copy(alpha = 0.14f)
                        for (i in 1..3) {
                            val gx = w * (i / 4f)
                            val gy = h * (i / 4f)
                            drawLine(gridColor, Offset(gx, 0f), Offset(gx, h), strokeWidth = 0.8f)
                            drawLine(gridColor, Offset(0f, gy), Offset(w, gy), strokeWidth = 0.8f)
                        }
                        // Center origin marker
                        drawCircle(Color.White.copy(alpha = 0.35f), radius = 3.dp.toPx(), center = Offset(w * 0.5f, h * 0.5f))

                        // Active draggable handle
                        val px = ((styleColor.coerceIn(-1f, 1f) + 1f) * 0.5f) * w
                        val py = ((1f - styleTone.coerceIn(-1f, 1f)) * 0.5f) * h
                        drawLine(FlagshipYellow.copy(alpha = 0.45f), Offset(w * 0.5f, h * 0.5f), Offset(px, py), strokeWidth = 1.6.dp.toPx())
                        drawCircle(Color.Black.copy(alpha = 0.65f), radius = 10.dp.toPx(), center = Offset(px, py))
                        drawCircle(FlagshipYellow, radius = 8.dp.toPx(), center = Offset(px, py), style = Stroke(width = 2.dp.toPx()))
                        drawCircle(Color.White, radius = 3.5.dp.toPx(), center = Offset(px, py))
                    }
                    Text("TONE +", color = FlagshipMuted, fontSize = 8.5.sp, modifier = Modifier.align(Alignment.TopCenter).padding(top = 3.dp))
                    Text("TONE -", color = FlagshipMuted, fontSize = 8.5.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 3.dp))
                    Text("BW", color = FlagshipMuted, fontSize = 8.5.sp, modifier = Modifier.align(Alignment.CenterStart).padding(start = 4.dp))
                    Text("CLR+", color = FlagshipMuted, fontSize = 8.5.sp, modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp))
                }

                // Right column: Tabular live Tone / Color readouts + Undertone Warmth slider + Reset
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("النغمة TONE", color = FlagshipMuted, fontSize = 9.5.sp)
                            Text(
                                text = "%+d".format((styleTone * 100f).roundToInt()),
                                color = FlagshipYellow,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                style = TabularNumStyle,
                            )
                        }
                        Column {
                            Text("اللون COLOR", color = FlagshipMuted, fontSize = 9.5.sp)
                            Text(
                                text = if (styleColor <= -0.95f) "B&W" else "%+d".format((styleColor * 100f).roundToInt()),
                                color = FlagshipYellow,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                style = TabularNumStyle,
                            )
                        }
                        Surface(
                            color = Color(0xFF26262C),
                            shape = CircleShape,
                            modifier = Modifier.size(28.dp).clickable(onClick = onReset)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.Refresh, contentDescription = "إعادة", tint = FlagshipText, modifier = Modifier.size(15.dp))
                            }
                        }
                    }

                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("حرارة البشرة / Undertone", color = FlagshipMuted, fontSize = 10.sp)
                            Text(
                                text = "%+d".format((warmth * 100f).roundToInt()),
                                color = FlagshipText,
                                fontSize = 10.sp,
                                style = TabularNumStyle,
                            )
                        }
                        Slider(
                            value = warmth,
                            onValueChange = onWarmthChange,
                            valueRange = -1f..1f,
                            colors = SliderDefaults.colors(
                                thumbColor = FlagshipYellow,
                                activeTrackColor = FlagshipYellow,
                                inactiveTrackColor = Color.White.copy(alpha = 0.2f),
                            ),
                            modifier = Modifier.height(26.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Phase 5C Honest Native Portrait Bar:
 * - On CAMERA2_BOKEH_EXT (id=2, fixed aperture — only 8 requestKeys, no f-stop key):
 *   hides dead aperture & lighting sliders and shows honest fixed-aperture badge + Portrait-only Beauty toggle!
 * - On VSDOF_ID4_STEREO / MI_BOKEH: exposes f/1.0..f/16.0 + bokeh shapes/lighting alongside live HAL status!
 */
@Composable
internal fun PortraitNativeControlBar(
    engine: PortraitEngineMode,
    apertureF: Float,
    bokehShape: PortraitBokehShape,
    lighting: PortraitLightingMode,
    skinSmooth: Int,
    nativeFeatures: List<RodinFeatureStatus>,
    fastUi: Boolean,
    onSelectEngine: (PortraitEngineMode) -> Unit,
    onApertureChange: (Float) -> Unit,
    onSelectShape: (PortraitBokehShape) -> Unit,
    onSelectLighting: (PortraitLightingMode) -> Unit,
    onSkinSmoothChange: (Int) -> Unit,
) {
    val activeFeatureId = when (engine) {
        PortraitEngineMode.CAMERA2_BOKEH_EXT -> com.lumapro.camera.camera.RodinFeatureId.BOKEH_EXT
        PortraitEngineMode.VSDOF_ID4_STEREO -> com.lumapro.camera.camera.RodinFeatureId.VSDOF_ID4
        PortraitEngineMode.XIAOMI_MIBOKEH_TAGS -> com.lumapro.camera.camera.RodinFeatureId.MIBOKEH_RELIGHT
    }
    val liveVerdict = nativeFeatures.firstOrNull { it.id == activeFeatureId }?.verdict
        ?: NativeFeatureVerdict.NOT_TESTED
    val statusCol = when (liveVerdict) {
        NativeFeatureVerdict.WORKING_ACTIVE -> FlagshipGreen
        NativeFeatureVerdict.DORMANT_IGNORED -> FlagshipYellow
        NativeFeatureVerdict.BLOCKED_OR_FAILED -> Color(0xFFFF453A)
        NativeFeatureVerdict.NOT_TESTED -> FlagshipMuted
    }

    Surface(
        color = if (fastUi) Color(0xEC16161C) else Color(0xD414141A),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.6.dp, Color(0x28FFFFFF)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            // Engine selector: BOKEH Ext (id=2) | ID=4 VSDOF | MiBokeh
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PortraitEngineMode.entries.forEach { m ->
                    val sel = engine == m
                    Surface(
                        color = if (sel) FlagshipYellow else Color(0xFF24242A),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.clickable { onSelectEngine(m) }
                    ) {
                        Text(
                            text = "${m.badge} · ${m.labelAr}",
                            color = if (sel) Color.Black else FlagshipText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (engine == PortraitEngineMode.CAMERA2_BOKEH_EXT) {
                // Honest fixed-aperture status row: BOKEH Ext (id=2) does NOT accept f-number or lighting keys!
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(statusCol)
                        )
                        Text(
                            text = "BOKEH Ext (id=2) · فتحة تلقائية ثابتة (${liveVerdict.badge})",
                            color = FlagshipText.copy(alpha = 0.88f),
                            fontSize = 10.sp,
                            style = TabularNumStyle,
                            maxLines = 1
                        )
                    }
                    Surface(
                        color = if (skinSmooth > 0) Color(0x2830D158) else Color(0xFF24242A),
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier.clickable {
                            onSkinSmoothChange(if (skinSmooth == 0) 30 else if (skinSmooth < 60) 60 else 0)
                        }
                    ) {
                        Text(
                            text = if (skinSmooth == 0) "بشرة OFF" else "بشرة ${skinSmooth}%",
                            color = if (skinSmooth > 0) FlagshipGreen else FlagshipMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = TabularNumStyle,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                }
            } else {
                // Honest f/1.0 .. f/16.0 slider + live ROM response badge for ID=4 VSDOF / MiBokeh
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Text(
                        text = "f/${"%.1f".format(apertureF.coerceIn(1.0f, 16.0f))}",
                        color = FlagshipYellow,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        style = TabularNumStyle,
                        modifier = Modifier.width(38.dp)
                    )
                    Slider(
                        value = apertureF.coerceIn(1.0f, 16.0f),
                        onValueChange = onApertureChange,
                        valueRange = 1.0f..16.0f,
                        colors = SliderDefaults.colors(
                            thumbColor = FlagshipYellow,
                            activeTrackColor = FlagshipYellow,
                            inactiveTrackColor = Color.White.copy(alpha = 0.22f),
                        ),
                        modifier = Modifier.weight(1f).height(24.dp)
                    )
                    Text(
                        text = if (skinSmooth == 0) "بشرة OFF" else "بشرة ${skinSmooth}%",
                        color = if (skinSmooth > 0) FlagshipGreen else FlagshipMuted,
                        fontSize = 9.5.sp,
                        style = TabularNumStyle,
                        modifier = Modifier.clickable {
                            onSkinSmoothChange(if (skinSmooth == 0) 30 else if (skinSmooth < 60) 60 else 0)
                        }
                    )
                }

                // Live ROM status note + Bokeh Shape (ID=4 VSDOF) + Portrait Lighting pills
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        color = statusCol.copy(alpha = 0.16f),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            text = if (liveVerdict == NativeFeatureVerdict.WORKING_ACTIVE) "● ACTIVE" else "○ ${liveVerdict.labelAr}",
                            color = statusCol,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            style = TabularNumStyle,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.5.dp)
                        )
                    }
                    if (engine == PortraitEngineMode.VSDOF_ID4_STEREO) {
                        PortraitBokehShape.entries.forEach { sh ->
                            val sel = bokehShape == sh
                            Surface(
                                color = if (sel) Color(0xFF2E5C7A) else Color(0xFF222228),
                                shape = RoundedCornerShape(9.dp),
                                border = BorderStroke(0.5.dp, if (sel) Color(0xFF64D2FF) else GlassBorderBright),
                                modifier = Modifier.clickable { onSelectShape(sh) }
                            ) {
                                Text(
                                    text = sh.badge,
                                    color = if (sel) Color(0xFF64D2FF) else FlagshipMuted,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                    PortraitLightingMode.entries.forEach { lt ->
                        val sel = lighting == lt
                        Surface(
                            color = if (sel) Color(0x2AFFFFFF) else Color(0xFF222228),
                            shape = RoundedCornerShape(9.dp),
                            border = BorderStroke(0.5.dp, if (sel) Color(0x44FFFFFF) else GlassBorderBright),
                            modifier = Modifier.clickable { onSelectLighting(lt) }
                        ) {
                            Text(
                                text = lt.labelAr,
                                color = if (sel) FlagshipYellow else FlagshipText.copy(alpha = 0.85f),
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Phase 5C Live APU Object & Eye Focus Tracking Overlay (rendered in explicit LTR viewfinder coordinates).
 */
@Composable
internal fun ApuTrackingOverlayCanvas(
    overlay: LiveTrackingOverlay,
    modifier: Modifier = Modifier,
) {
    val box = overlay.objectBoxNorm
    val eye = overlay.eyePointNorm
    if (box == null && eye == null) return

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        box?.let { r ->
            val left = r.left * w
            val top = r.top * h
            val right = r.right * w
            val bottom = r.bottom * h
            val bw = (right - left).coerceAtLeast(24f)
            val bh = (bottom - top).coerceAtLeast(24f)
            val corner = (minOf(bw, bh) * 0.24f).coerceIn(10f, 26f)
            val col = Color(0xFF64D2FF)
            val stroke = 2.5.dp.toPx()

            // Four crisp corner brackets
            drawLine(col, Offset(left, top), Offset(left + corner, top), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(col, Offset(left, top), Offset(left, top + corner), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(col, Offset(right, top), Offset(right - corner, top), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(col, Offset(right, top), Offset(right, top + corner), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(col, Offset(left, bottom), Offset(left + corner, bottom), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(col, Offset(left, bottom), Offset(left, bottom - corner), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(col, Offset(right, bottom), Offset(right - corner, bottom), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(col, Offset(right, bottom), Offset(right, bottom - corner), strokeWidth = stroke, cap = StrokeCap.Round)
        }

        eye?.let { (ex, ey) ->
            val cx = ex * w
            val cy = ey * h
            val rad = 11.dp.toPx()
            val eyeCol = FlagshipYellow
            drawCircle(eyeCol, radius = rad, center = Offset(cx, cy), style = Stroke(width = 1.8.dp.toPx()))
            drawCircle(eyeCol, radius = 2.4.dp.toPx(), center = Offset(cx, cy))
        }
    }
}

/**
 * Phase 5C Dismissible Lens Smudge Warning Pill (backed by xiaomi.ai.add.lensDirtyDetected).
 */
@Composable
internal fun LensDirtyWarningPill(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0xDE2C1F08),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(0.9.dp, FlagshipYellow.copy(alpha = 0.78f)),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(start = 11.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "⚠ العدسة متسخة — امسح العدسة · Lens smudge",
                color = FlagshipYellow,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
            )
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "إغلاق",
                tint = FlagshipMuted,
                modifier = Modifier.size(16.dp).clickable(onClick = onDismiss)
            )
        }
    }
}

/**
 * Phase 5C Honest Live Verification Panel for Built-in rodin Native HAL Features (Zero Bundled ML Models).
 * Clearly shows ACTIVE (Green) vs IGNORED by ROM (Amber) vs BLOCKED/FAILED (Red) vs IDLE (Gray).
 */
@Composable
internal fun NativeRodinFeaturesStatusCard(
    features: List<RodinFeatureStatus>,
) {
    Surface(
        color = GlassCardBg,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(0.6.dp, GlassBorderBright),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val activeCount = features.count { it.verdict == NativeFeatureVerdict.WORKING_ACTIVE }
            val ignoredCount = features.count { it.verdict == NativeFeatureVerdict.DORMANT_IGNORED }
            val blockedCount = features.count { it.verdict == NativeFeatureVerdict.BLOCKED_OR_FAILED }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Native rodin Features (حالة فعلية)", color = FlagshipYellow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(
                    text = "✓$activeCount · ○$ignoredCount · ✕$blockedCount",
                    color = FlagshipText,
                    fontSize = 10.sp,
                    style = TabularNumStyle,
                )
            }
            Text(
                text = "بدون أي نماذج ML مدمجة — فحص حي صادق لامتدادات ووسوم POCO X7 Pro",
                color = FlagshipMuted,
                fontSize = 9.5.sp,
            )
            features.forEach { st ->
                val badgeBg = when (st.verdict) {
                    NativeFeatureVerdict.WORKING_ACTIVE -> Color(0x2E30D158)
                    NativeFeatureVerdict.DORMANT_IGNORED -> Color(0x2EFFD60A)
                    NativeFeatureVerdict.BLOCKED_OR_FAILED -> Color(0x2EFF3B30)
                    NativeFeatureVerdict.NOT_TESTED -> Color(0x1EFFFFFF)
                }
                val badgeFg = when (st.verdict) {
                    NativeFeatureVerdict.WORKING_ACTIVE -> FlagshipGreen
                    NativeFeatureVerdict.DORMANT_IGNORED -> FlagshipYellow
                    NativeFeatureVerdict.BLOCKED_OR_FAILED -> Color(0xFFFF453A)
                    NativeFeatureVerdict.NOT_TESTED -> FlagshipMuted
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0x16FFFFFF), RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${st.id.title} · ${st.id.titleAr}",
                            color = FlagshipText,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        Surface(color = badgeBg, shape = RoundedCornerShape(6.dp)) {
                            Text(
                                text = "${st.verdict.badge} · ${st.verdict.labelAr}",
                                color = badgeFg,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                style = TabularNumStyle,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = st.detail,
                        color = FlagshipMuted,
                        fontSize = 9.sp,
                        style = TabularNumStyle,
                    )
                }
            }
        }
    }
}


