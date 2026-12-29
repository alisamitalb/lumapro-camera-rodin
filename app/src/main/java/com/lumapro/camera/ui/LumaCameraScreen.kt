package com.lumapro.camera.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.lumapro.camera.model.AspectRatioMode
import com.lumapro.camera.model.CameraMode
import com.lumapro.camera.model.ColorPreset
import com.lumapro.camera.model.FilterCategory
import com.lumapro.camera.model.FormatUtils
import com.lumapro.camera.model.ManualCameraControls
import com.lumapro.camera.model.PhotoCaptureFormat
import com.lumapro.camera.model.ShutterAngle
import com.lumapro.camera.model.TimerMode
import com.lumapro.camera.model.VideoBitrate
import com.lumapro.camera.model.VideoEncoderType
import com.lumapro.camera.model.VideoFps
import com.lumapro.camera.model.VideoPipelineMode
import com.lumapro.camera.model.VideoQualityPreset
import com.lumapro.camera.model.ZebraLevel
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

// Apple iOS 18 Pro Camera HIG Palette
private val OledBlack = Color(0xFF000000)
private val GlassPill = Color(0xB81C1C1E)
private val GlassDark = Color(0xCC141416)
private val SheetBg = Color(0xF5161618)
private val CardBg = Color(0xFF242426)
private val IosYellow = Color(0xFFFFD60A)
private val IosYellowSoft = Color(0x2EFFD60A)
private val IosRed = Color(0xFFFF3B30)
private val IosGreen = Color(0xFF30D158)
private val TextMain = Color(0xFFFFFFFF)
private val TextMuted = Color(0xFF8E8E93)
private val DividerLine = Color(0x28FFFFFF)

private enum class SheetTab(val labelAr: String, val icon: ImageVector) {
    FILTERS("فلاتر", Icons.Rounded.AutoAwesome),
    COLORS("ألوان", Icons.Rounded.Palette),
    MANUAL("يدوي", Icons.Rounded.Tune),
    PRO_VIDEO("إعداد", Icons.Rounded.Movie),
}

private enum class ManualDial(val label: String) {
    ISO("ISO"),
    SHUTTER("S"),
    FOCUS("F"),
    WB("WB"),
    EV("EV"),
}

@Composable
fun LumaCameraScreen(viewModel: LumaViewModel) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { res ->
        hasCameraPerm = res[Manifest.permission.CAMERA] == true
        if (hasCameraPerm) viewModel.onPermissionsGranted()
    }

    val lutPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.importCubeLut(uri)
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPerm) {
            permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    LaunchedEffect(state.toastMessage) {
        if (state.toastMessage != null) {
            delay(2800L)
            viewModel.consumeToast()
        }
    }

    var sheetOpen by remember { mutableStateOf(false) }
    var activeSheetTab by remember { mutableStateOf(SheetTab.FILTERS) }
    var activeFilterCategory by remember { mutableStateOf(FilterCategory.PRO_LOOKS) }
    var activeManualDial by remember { mutableStateOf(ManualDial.ISO) }
    var showSettingsModal by remember { mutableStateOf(false) }
    var zoomWheelOpen by remember { mutableStateOf(false) }
    var videoColorStripOpen by remember { mutableStateOf(false) }
    var flipSpinCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(state.mode.isVideo) {
        if (!state.mode.isVideo) videoColorStripOpen = false
    }

    // iOS Focus Reticle + EV Sun state
    var focusTapPos by remember { mutableStateOf<Offset?>(null) }
    var focusTapId by remember { mutableIntStateOf(0) }
    var evDragging by remember { mutableStateOf(false) }
    LaunchedEffect(focusTapId, evDragging) {
        if (focusTapPos != null && !evDragging) {
            delay(2400L)
            focusTapPos = null
        }
    }

    // Crisp iOS Shutter Blink Animation
    val shutterBlinkAlpha = remember { Animatable(0f) }
    LaunchedEffect(state.shutterFlashTick) {
        if (state.shutterFlashTick > 0L) {
            shutterBlinkAlpha.snapTo(0.82f)
            shutterBlinkAlpha.animateTo(0f, animationSpec = tween(150, easing = FastOutSlowInEasing))
        }
    }

    // Gallery thumbnail spring pop when new media is saved
    val thumbScale = remember { Animatable(1f) }
    LaunchedEffect(state.lastSavedUri) {
        if (state.lastSavedUri != null) {
            thumbScale.snapTo(1.22f)
            thumbScale.animateTo(1f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium))
        }
    }

    if (!hasCameraPerm) {
        CleanPermissionScreen {
            permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OledBlack)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 1. iOS 18 Pro Top Bar (Flash · HDR+/Video Look · AWB · F · Live Pill · Timer · Settings)
        IosTopBar(
            state = state,
            videoColorStripOpen = videoColorStripOpen,
            onToggleFlash = {
                viewModel.playUiTap()
                viewModel.updateControls { it.copy(flashTorch = !it.flashTorch) }
            },
            onToggleHdrPlus = { viewModel.toggleHdrPlus() },
            onToggleVideoColorStrip = {
                viewModel.playUiTap()
                videoColorStripOpen = !videoColorStripOpen
            },
            onToggleAwb = { viewModel.toggleAwb() },
            onToggleFocus = { viewModel.toggleFocusMode() },
            onCycleTimer = { viewModel.cycleTimerMode() },
            onTapFormat = {
                viewModel.playUiTap()
                if (sheetOpen && activeSheetTab == SheetTab.PRO_VIDEO) {
                    sheetOpen = false
                } else {
                    activeSheetTab = SheetTab.PRO_VIDEO
                    sheetOpen = true
                }
            },
            onOpenSettings = {
                viewModel.playUiTap()
                showSettingsModal = true
            }
        )

        // Optional Blackmagic Audio / Timecode Bar (minimal)
        AnimatedVisibility(
            visible = state.controls.showBlackmagicBar || state.isRecording,
            enter = expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            CleanBlackmagicBar(state = state)
        }

        // 2. Clean Framed iOS Viewfinder Stage
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(OledBlack)
                .padding(horizontal = 4.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center
        ) {
            val ratio = state.aspectRatio
            val displayAspect = when (ratio) {
                AspectRatioMode.RATIO_4_3 -> 3f / 4f
                AspectRatioMode.RATIO_16_9 -> 9f / 16f
                AspectRatioMode.RATIO_9_16 -> 9f / 16f
                AspectRatioMode.RATIO_239_1 -> 100f / 165f
                AspectRatioMode.RATIO_1_1 -> 1f
            }

            var vfWidth by remember { mutableFloatStateOf(1f) }
            var vfHeight by remember { mutableFloatStateOf(1f) }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(displayAspect, matchHeightConstraintsFirst = true)
                    .clip(RoundedCornerShape(22.dp))
                    .border(0.6.dp, DividerLine, RoundedCornerShape(22.dp))
                    .onSizeChanged { sz ->
                        vfWidth = sz.width.toFloat().coerceAtLeast(1f)
                        vfHeight = sz.height.toFloat().coerceAtLeast(1f)
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoom, _ ->
                            if (abs(zoom - 1f) > 0.005f) {
                                viewModel.onPinchZoom(zoom)
                            }
                        }
                    }
                    .pointerInput(sheetOpen, zoomWheelOpen) {
                        detectTapGestures { offset ->
                            if (sheetOpen) {
                                sheetOpen = false
                            } else if (zoomWheelOpen) {
                                zoomWheelOpen = false
                            } else {
                                focusTapPos = offset
                                focusTapId++
                                viewModel.tapToFocus(offset.x / vfWidth, offset.y / vfHeight)
                            }
                        }
                    }
                    .pointerInput(focusTapId) {
                        var evAccum = 0f
                        detectDragGestures(
                            onDragStart = { if (focusTapPos != null) evDragging = true },
                            onDragEnd = { evDragging = false; evAccum = 0f },
                            onDragCancel = { evDragging = false; evAccum = 0f },
                            onDrag = { change, dragAmount ->
                                if (focusTapPos != null) {
                                    change.consume()
                                    evAccum -= dragAmount.y
                                    val stepPx = 24f
                                    if (abs(evAccum) >= stepPx) {
                                        val delta = (evAccum / stepPx).toInt()
                                        evAccum -= delta * stepPx
                                        viewModel.updateControls {
                                            it.copy(
                                                autoExposure = true,
                                                evCompensation = (it.evCompensation + delta).coerceIn(-12, 12)
                                            )
                                        }
                                    }
                                }
                            }
                        )
                    }
            ) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                private var windowSurface: Surface? = null
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                    windowSurface = Surface(st)
                                    viewModel.onPreviewSurfaceReady(windowSurface!!, w, h)
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                    viewModel.onPreviewSurfaceSizeChanged(w, h)
                                }

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    viewModel.onPreviewSurfaceDestroyed()
                                    windowSurface?.release()
                                    windowSurface = null
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // Cinema 2.39:1 Letterbox bars
                if (ratio == AspectRatioMode.RATIO_239_1) {
                    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(22.dp).background(Color.Black.copy(alpha = 0.90f)))
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(22.dp).background(Color.Black.copy(alpha = 0.90f)))
                }

                // Subtle iOS Rule-of-Thirds Grid + Gyroscope Level
                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (state.controls.showGrid) {
                        val gridColor = Color.White.copy(alpha = 0.16f)
                        drawLine(gridColor, Offset(size.width / 3f, 0f), Offset(size.width / 3f, size.height), 0.8f)
                        drawLine(gridColor, Offset(size.width * 2f / 3f, 0f), Offset(size.width * 2f / 3f, size.height), 0.8f)
                        drawLine(gridColor, Offset(0f, size.height / 3f), Offset(size.width, size.height / 3f), 0.8f)
                        drawLine(gridColor, Offset(0f, size.height * 2f / 3f), Offset(size.width, size.height * 2f / 3f), 0.8f)
                    }
                    if (state.controls.showLevel) {
                        val roll = state.telemetry.rollDeg
                        if (abs(roll) < 16f) {
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val isFlat = abs(roll) <= 1.2f
                            val lineColor = if (isFlat) IosYellow else Color.White.copy(alpha = 0.60f)
                            drawLine(Color.White.copy(alpha = 0.28f), Offset(center.x - 42f, center.y), Offset(center.x - 24f, center.y), 1.4f)
                            drawLine(Color.White.copy(alpha = 0.28f), Offset(center.x + 24f, center.y), Offset(center.x + 42f, center.y), 1.4f)
                            rotate(degrees = -roll, pivot = center) {
                                drawLine(lineColor, Offset(center.x - 20f, center.y), Offset(center.x + 20f, center.y), if (isFlat) 2.6f else 1.6f)
                            }
                        }
                    }
                }

                // Minimal Live Telemetry Badge (Top-Start — numbers only, zero clutter!)
                if (state.telemetry.iso > 0) {
                    Surface(
                        color = GlassPill,
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(0.5.dp, DividerLine),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(10.dp)
                    ) {
                        Text(
                            text = "ISO ${state.telemetry.iso} · ${FormatUtils.formatShutter(state.telemetry.exposureNs)}",
                            color = TextMain.copy(alpha = 0.92f),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                        )
                    }
                }

                // Optional Histogram (Top-End)
                if (state.controls.showHistogram) {
                    CleanHistogramWidget(
                        bins = state.telemetry.histogramBins,
                        clip = state.telemetry.clippedHighlightsPct,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp)
                    )
                }

                // Floating AWB Manual Kelvin Strip (smoothly slides in when user switches AWB OFF!)
                androidx.compose.animation.AnimatedVisibility(
                    visible = !state.controls.wbAuto,
                    enter = fadeIn(tween(180)) + slideInVertically { -it / 2 },
                    exit = fadeOut(tween(140)) + slideOutVertically { -it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 38.dp, start = 14.dp, end = 14.dp)
                ) {
                    IosQuickAwbBar(
                        kelvin = state.controls.wbKelvin,
                        onKelvinChange = { viewModel.setWbKelvin(it) },
                        onReEnableAwb = { viewModel.toggleAwb() }
                    )
                }

                // Floating Video Color Profile Strip (1-tap Natural / Standard / Leica / ZEL / iPhone / Sony / Log!)
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.mode.isVideo && videoColorStripOpen,
                    enter = fadeIn(tween(180)) + slideInVertically { -it / 2 },
                    exit = fadeOut(tween(140)) + slideOutVertically { -it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = if (!state.controls.wbAuto) 94.dp else 38.dp,
                            start = 10.dp,
                            end = 10.dp
                        )
                ) {
                    IosVideoColorStrip(
                        state = state,
                        onSelectProfile = { preset, naturalNeutral ->
                            viewModel.selectVideoColorProfile(preset, naturalNeutral)
                        },
                        onIntensityChange = { v ->
                            viewModel.updateGrade { it.copy(presetIntensity = v) }
                        },
                        onClose = { videoColorStripOpen = false }
                    )
                }

                // iOS 18 Spring-Animated Focus Reticle + Vertical EV Sun Slider
                focusTapPos?.let { pos ->
                    IosFocusReticle(
                        tapPos = pos,
                        tapId = focusTapId,
                        vfWidth = vfWidth,
                        evComp = state.controls.evCompensation,
                        isManualFocus = !state.controls.autoFocus,
                        isDraggingEv = evDragging
                    )
                }

                // Self-Timer Big Countdown Overlay
                if (state.countdownSec > 0) {
                    Text(
                        text = "${state.countdownSec}",
                        color = IosYellow,
                        fontSize = 84.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }

                // Minimal Frosted Toast Pill
                val toastTopDp = when {
                    !state.controls.wbAuto && state.mode.isVideo && videoColorStripOpen -> 166.dp
                    !state.controls.wbAuto || (state.mode.isVideo && videoColorStripOpen) -> 108.dp
                    else -> 40.dp
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.toastMessage != null,
                    enter = fadeIn(tween(160)) + slideInVertically { -it / 3 },
                    exit = fadeOut(tween(160)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = toastTopDp, start = 18.dp, end = 18.dp)
                ) {
                    state.toastMessage?.let { msg ->
                        Surface(
                            color = GlassDark,
                            shape = RoundedCornerShape(18.dp),
                            border = BorderStroke(0.6.dp, IosYellow.copy(alpha = 0.50f))
                        ) {
                            Text(
                                text = msg,
                                color = TextMain,
                                fontSize = 11.sp,
                                maxLines = 2,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                // Bottom Viewfinder Floating Stack: Manual Focus (F) Depth Ring + iOS Animated Zoom Control
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 12.dp, start = 14.dp, end = 14.dp)
                ) {
                    // Floating Focus Depth Strip (appears ONLY when F manual focus is active!)
                    AnimatedVisibility(
                        visible = !state.controls.autoFocus,
                        enter = fadeIn(tween(180)) + slideInVertically { it / 2 },
                        exit = fadeOut(tween(140)) + slideOutVertically { it / 2 }
                    ) {
                        val maxF = (state.activeLens?.minFocusDistance ?: 10f).coerceAtLeast(1f)
                        IosQuickFocusDepthBar(
                            focusDistance = state.controls.focusDistance,
                            maxFocus = maxF,
                            peakingEnabled = state.grade.focusPeaking,
                            onFocusChange = { viewModel.setManualFocusDistance(it) },
                            onTogglePeaking = {
                                viewModel.playUiTap()
                                viewModel.updateGrade { it.copy(focusPeaking = !it.focusPeaking) }
                            },
                            onBackToAf = { viewModel.toggleFocusMode() }
                        )
                    }

                    // Expandable Precision iOS Zoom Wheel (smooth continuous zoom!)
                    AnimatedVisibility(
                        visible = zoomWheelOpen && state.activeLens?.isFront != true,
                        enter = fadeIn(tween(160)) + expandVertically(spring(stiffness = Spring.StiffnessMedium)),
                        exit = fadeOut(tween(120)) + shrinkVertically()
                    ) {
                        IosZoomWheelSlider(
                            zoom = state.controls.zoomRatio,
                            maxZoom = (state.activeLens?.maxDigitalZoom ?: 8f).coerceAtMost(10f),
                            onZoomChange = { viewModel.setZoomContinuous(it) }
                        )
                    }

                    // iOS 18 Extended Animated Zoom Capsule (0.6 · 1 · 2 · 3 · 5 · 8/10)
                    IosZoomCapsule(
                        activeZoom = if (state.activeLens?.zoomLabel == "0.6x") 0.6f else state.controls.zoomRatio,
                        maxZoom = (state.activeLens?.maxDigitalZoom ?: 8f).coerceAtMost(10f),
                        hasUltrawide = state.lenses.any { !it.isFront && it.zoomLabel == "0.6x" },
                        isFront = state.activeLens?.isFront == true,
                        wheelOpen = zoomWheelOpen,
                        onSelectZoom = { target ->
                            val cur = if (state.activeLens?.zoomLabel == "0.6x") 0.6f else state.controls.zoomRatio
                            if (abs(cur - target) < 0.08f && target >= 1f) {
                                viewModel.playUiTap()
                                zoomWheelOpen = !zoomWheelOpen
                            } else {
                                viewModel.selectZoomPreset(target)
                            }
                        }
                    )
                }

                // Crisp iOS Black Shutter Flash Overlay
                if (shutterBlinkAlpha.value > 0.01f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = shutterBlinkAlpha.value))
                    )
                }
            }
        }

        // 3. Pure Icon-First iOS 18 Pro Dock (zero text clutter!)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(OledBlack)
                .padding(horizontal = 24.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SheetTab.entries.forEach { tab ->
                val selected = sheetOpen && activeSheetTab == tab
                val bg by animateColorAsState(if (selected) IosYellowSoft else CardBg, label = "tabBg")
                val borderCol by animateColorAsState(if (selected) IosYellow else DividerLine, label = "tabBorder")
                val iconScale by animateFloatAsState(
                    targetValue = if (selected) 1.12f else 1.0f,
                    animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                    label = "tabScale"
                )
                Surface(
                    color = bg,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(if (selected) 1.dp else 0.5.dp, borderCol),
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                        .clickable {
                            viewModel.playUiTap()
                            if (selected) {
                                sheetOpen = false
                            } else {
                                activeSheetTab = tab
                                sheetOpen = true
                            }
                        }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            tab.icon,
                            contentDescription = tab.labelAr,
                            tint = if (selected) IosYellow else TextMain.copy(alpha = 0.86f),
                            modifier = Modifier
                                .size(18.dp)
                                .scale(iconScale)
                        )
                    }
                }
            }
            if (sheetOpen) {
                Surface(
                    color = CardBg,
                    shape = CircleShape,
                    border = BorderStroke(0.5.dp, DividerLine),
                    modifier = Modifier
                        .size(34.dp)
                        .clickable {
                            viewModel.playUiTap()
                            sheetOpen = false
                        }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "إغلاق",
                            tint = TextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // 4. Smooth Spring-Animated iOS Pro Control Sheet
        AnimatedVisibility(
            visible = sheetOpen,
            enter = expandVertically(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) + fadeIn(tween(180)),
            exit = shrinkVertically(tween(160)) + fadeOut(tween(120))
        ) {
            Surface(
                color = SheetBg,
                shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
                border = BorderStroke(0.6.dp, DividerLine),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    when (activeSheetTab) {
                        SheetTab.FILTERS -> FiltersTabContent(
                            state = state,
                            selectedCategory = activeFilterCategory,
                            onSelectCategory = { viewModel.playUiTap(); activeFilterCategory = it },
                            onSelectPreset = { p -> viewModel.playUiTap(); viewModel.updateGrade { it.copy(preset = p) } },
                            onIntensityChange = { v -> viewModel.updateGrade { it.copy(presetIntensity = v) } },
                            onImportLut = { lutPickerLauncher.launch(arrayOf("*/*")) },
                            onClearLut = { viewModel.playUiTap(); viewModel.clearCustomLut() },
                            onLutIntensityChange = { v -> viewModel.updateGrade { it.copy(lutIntensity = v) } },
                            onToggleDisplayLutOnly = { v -> viewModel.updateGrade { it.copy(displayLutOnly = v) } },
                        )
                        SheetTab.COLORS -> ColorsAndDenoiseTabContent(state = state, viewModel = viewModel)
                        SheetTab.MANUAL -> ManualTabContent(
                            state = state,
                            activeDial = activeManualDial,
                            onSelectDial = { viewModel.playUiTap(); activeManualDial = it },
                            viewModel = viewModel
                        )
                        SheetTab.PRO_VIDEO -> VideoAndBlackmagicTabContent(state = state, viewModel = viewModel)
                    }
                }
            }
        }

        // 5. Authentic iOS 18 Bottom Capture Deck
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(OledBlack)
                .padding(top = 6.dp, bottom = 14.dp, start = 22.dp, end = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Mode Scroller (clean single-word iOS carousel)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(22.dp, Alignment.CenterHorizontally)
            ) {
                CameraMode.entries.forEach { m ->
                    val selected = state.mode == m
                    val textColor by animateColorAsState(if (selected) IosYellow else TextMuted, label = "modeColor")
                    val textScale by animateFloatAsState(
                        targetValue = if (selected) 1.06f else 1.0f,
                        animationSpec = spring(stiffness = Spring.StiffnessMedium),
                        label = "modeScale"
                    )
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .scale(textScale)
                            .clickable(enabled = !state.isRecording) {
                                viewModel.playUiTap()
                                viewModel.selectMode(m)
                            }
                            .padding(vertical = 2.dp, horizontal = 4.dp)
                    ) {
                        Text(
                            text = m.labelAr,
                            color = textColor,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        )
                        Spacer(Modifier.height(3.dp))
                        Box(
                            modifier = Modifier
                                .size(if (selected) 4.5.dp else 0.dp)
                                .clip(CircleShape)
                                .background(IosYellow)
                        )
                    }
                }
            }

            // Gallery · iOS Morphing Shutter · Animated Flip
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Gallery Thumbnail
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .scale(thumbScale.value)
                        .clip(RoundedCornerShape(12.dp))
                        .background(CardBg)
                        .border(0.8.dp, DividerLine, RoundedCornerShape(12.dp))
                        .clickable {
                            viewModel.playUiTap()
                            val intent = if (state.lastSavedUri != null) {
                                Intent(Intent.ACTION_VIEW, state.lastSavedUri).apply {
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                            } else {
                                Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_APP_GALLERY) }
                            }
                            try { context.startActivity(intent) } catch (_: Throwable) {}
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = state.lastSavedThumb
                    if (bmp != null && !bmp.isRecycled) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "المعرض",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, tint = TextMuted, modifier = Modifier.size(21.dp))
                    }
                }

                // Authentic iOS 18 Spring-Morphing Shutter Button + Animated HDR+ Processing Ring
                IosShutterButton(
                    isVideo = state.mode.isVideo,
                    isRecording = state.isRecording,
                    isProcessing = state.isProcessingPhoto,
                    onClick = { viewModel.onShutterClick() }
                )

                // Animated 180-deg Camera Flip Button
                val flipRot by animateFloatAsState(
                    targetValue = flipSpinCount * 180f,
                    animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMediumLow),
                    label = "flipRot"
                )
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(CardBg)
                        .border(0.6.dp, DividerLine, CircleShape)
                        .clickable {
                            flipSpinCount++
                            viewModel.flipFrontBack()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Rounded.Cameraswitch,
                        contentDescription = "تبديل",
                        tint = TextMain,
                        modifier = Modifier
                            .size(23.dp)
                            .rotate(flipRot)
                    )
                }
            }
        }
    }

    if (showSettingsModal) {
        CleanSettingsDialog(
            state = state,
            viewModel = viewModel,
            onDismiss = { showSettingsModal = false }
        )
    }
}

private data class VideoColorOption(
    val label: String,
    val preset: ColorPreset,
    val naturalNeutral: Boolean,
    val dotHex: Long,
)

@Composable
private fun IosVideoColorStrip(
    state: LumaUiState,
    onSelectProfile: (preset: ColorPreset, naturalNeutral: Boolean) -> Unit,
    onIntensityChange: (Float) -> Unit,
    onClose: () -> Unit,
) {
    val options = remember {
        listOf(
            VideoColorOption("Natural", ColorPreset.NATURAL, true, 0xFF30D158),
            VideoColorOption("Standard", ColorPreset.NATURAL, false, 0xFF8E8E93),
            VideoColorOption("Leica", ColorPreset.LEICA_LOOK, false, 0xFFC49E72),
            VideoColorOption("ZEL", ColorPreset.ZEL_CINEMA, false, 0xFF288FA3),
            VideoColorOption("iPhone", ColorPreset.IPHONE_PRO, false, 0xFF4A90E2),
            VideoColorOption("Sony", ColorPreset.SONY_SCINETONE, false, 0xFFD4A49A),
            VideoColorOption("Log", ColorPreset.APPLE_LOG, false, 0xFF9DA3AE),
        )
    }

    val g = state.grade
    Surface(
        color = GlassDark,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.7.dp, DividerLine),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    options.forEach { opt ->
                        val selected = if (opt.preset == ColorPreset.NATURAL) {
                            g.preset == ColorPreset.NATURAL && g.videoNaturalProfile == opt.naturalNeutral
                        } else {
                            g.preset == opt.preset
                        }
                        val bg by animateColorAsState(if (selected) IosYellowSoft else CardBg, label = "vcBg")
                        val brd by animateColorAsState(if (selected) IosYellow else DividerLine, label = "vcBrd")
                        Surface(
                            color = bg,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(0.8.dp, brd),
                            modifier = Modifier
                                .height(30.dp)
                                .clickable { onSelectProfile(opt.preset, opt.naturalNeutral) }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier.padding(horizontal = 10.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(Color(opt.dotHex))
                                )
                                Text(
                                    text = opt.label,
                                    color = if (selected) IosYellow else TextMain,
                                    fontSize = 10.5.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(CardBg)
                        .clickable(onClick = onClose)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "إغلاق",
                        tint = TextMuted,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }

            if (g.preset != ColorPreset.NATURAL && g.preset.category != FilterCategory.LOG) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = g.preset.shortName,
                        color = IosYellow,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Slider(
                        value = g.presetIntensity,
                        onValueChange = onIntensityChange,
                        valueRange = 0.25f..1.0f,
                        colors = SliderDefaults.colors(
                            thumbColor = IosYellow,
                            activeTrackColor = IosYellow,
                            inactiveTrackColor = DividerLine
                        ),
                        modifier = Modifier.weight(1f).height(24.dp)
                    )
                    Text(
                        text = "${(g.presetIntensity * 100).roundToInt()}%",
                        color = TextMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}

@Composable
private fun IosTopBar(
    state: LumaUiState,
    videoColorStripOpen: Boolean,
    onToggleFlash: () -> Unit,
    onToggleHdrPlus: () -> Unit,
    onToggleVideoColorStrip: () -> Unit,
    onToggleAwb: () -> Unit,
    onToggleFocus: () -> Unit,
    onCycleTimer: () -> Unit,
    onTapFormat: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val awbActive = state.controls.wbAuto
    val manualFocusActive = !state.controls.autoFocus
    val hdrPlusActive = state.controls.hdrPlusEnhanced

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(OledBlack)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        // Start group: Flash · HDR+/VideoColor · AWB · F
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            IosCircleIconButton(
                active = state.controls.flashTorch,
                onClick = onToggleFlash
            ) {
                Icon(
                    imageVector = if (state.controls.flashTorch) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                    contentDescription = "فلاش",
                    tint = if (state.controls.flashTorch) IosYellow else TextMain,
                    modifier = Modifier.size(16.dp)
                )
            }

            if (!state.mode.isVideo) {
                val hdrBg by animateColorAsState(if (hdrPlusActive) IosYellowSoft else CardBg, label = "hdrBg")
                val hdrBorder by animateColorAsState(if (hdrPlusActive) IosYellow else DividerLine, label = "hdrBorder")
                Surface(
                    color = hdrBg,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(0.8.dp, hdrBorder),
                    modifier = Modifier
                        .height(30.dp)
                        .clickable(onClick = onToggleHdrPlus)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(horizontal = 7.dp)
                    ) {
                        Text(
                            text = "HDR+",
                            color = if (hdrPlusActive) IosYellow else TextMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            } else {
                val vcLabel = when {
                    state.grade.preset == ColorPreset.NATURAL && state.grade.videoNaturalProfile -> "NAT"
                    state.grade.preset == ColorPreset.NATURAL -> "STD"
                    state.grade.preset == ColorPreset.APPLE_LOG ||
                        state.grade.preset == ColorPreset.SONY_SLOG3 ||
                        state.grade.preset == ColorPreset.FLAT_LOG -> "LOG"
                    else -> state.grade.preset.shortName
                }
                val vcHighlight = videoColorStripOpen ||
                    state.grade.preset != ColorPreset.NATURAL ||
                    state.grade.videoNaturalProfile
                val vcBg by animateColorAsState(if (vcHighlight) IosYellowSoft else CardBg, label = "vcPillBg")
                val vcBorder by animateColorAsState(if (vcHighlight) IosYellow else DividerLine, label = "vcPillBorder")
                Surface(
                    color = vcBg,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(0.8.dp, vcBorder),
                    modifier = Modifier
                        .height(30.dp)
                        .clickable(onClick = onToggleVideoColorStrip)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(horizontal = 7.dp)
                    ) {
                        Text(
                            text = vcLabel,
                            color = if (vcHighlight) IosYellow else TextMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }

            // Dedicated AWB ON/OFF pill
            val awbBg by animateColorAsState(if (awbActive) IosYellowSoft else CardBg, label = "awbBg")
            val awbBorder by animateColorAsState(if (awbActive) IosYellow else DividerLine, label = "awbBorder")
            Surface(
                color = awbBg,
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(0.8.dp, awbBorder),
                modifier = Modifier
                    .height(30.dp)
                    .clickable(onClick = onToggleAwb)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 7.dp)
                ) {
                    Text(
                        text = if (awbActive) "AWB" else "${state.controls.wbKelvin / 100 * 100}K",
                        color = if (awbActive) IosYellow else TextMuted,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            // Dedicated F (Focus) pill
            val focusBg by animateColorAsState(if (manualFocusActive) IosYellowSoft else CardBg, label = "fBg")
            val focusBorder by animateColorAsState(if (manualFocusActive) IosYellow else DividerLine, label = "fBorder")
            Surface(
                color = focusBg,
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(0.8.dp, focusBorder),
                modifier = Modifier
                    .height(30.dp)
                    .clickable(onClick = onToggleFocus)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 8.dp)
                ) {
                    Text(
                        text = if (manualFocusActive) "MF" else "F",
                        color = if (manualFocusActive) IosYellow else TextMain,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }

        // Center Live Format / REC Pill
        val pillBg by animateColorAsState(if (state.isRecording) IosRed else CardBg, label = "pillBg")
        Surface(
            color = pillBg,
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(0.6.dp, if (state.isRecording) IosRed else DividerLine),
            modifier = Modifier
                .height(30.dp)
                .clickable(enabled = !state.isRecording, onClick = onTapFormat)
        ) {
            val isMultiFrameRaw = state.mode == CameraMode.NIGHT_MFNR ||
                state.photoFormat == PhotoCaptureFormat.XYDRI_SUPER_RES ||
                state.photoFormat == PhotoCaptureFormat.XYDRI_RAW_HDR ||
                state.photoFormat == PhotoCaptureFormat.RAW_PLUS_JPEG
            val text = when {
                state.isRecording -> "● ${FormatUtils.formatTimecode(state.recordingSec)}"
                state.mode.isVideo -> "${state.videoQuality.badge}·${state.videoFps.fps}"
                isMultiFrameRaw -> "${state.photoFormat.badge}·${state.controls.rawBurstFrames}F"
                else -> state.photoFormat.badge
            }
            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(
                    text = text,
                    color = TextMain,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1
                )
            }
        }

        // End group: Timer · Settings
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            val timerActive = state.timerMode != TimerMode.OFF
            Surface(
                color = if (timerActive) IosYellowSoft else CardBg,
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(0.6.dp, if (timerActive) IosYellow else DividerLine),
                modifier = Modifier
                    .height(30.dp)
                    .clickable(enabled = !state.isRecording, onClick = onCycleTimer)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Icon(
                        Icons.Rounded.Timer,
                        contentDescription = "مؤقت",
                        tint = if (timerActive) IosYellow else TextMuted,
                        modifier = Modifier.size(14.dp)
                    )
                    if (timerActive) {
                        Text(state.timerMode.label, color = IosYellow, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    }
                }
            }

            IosCircleIconButton(active = false, onClick = onOpenSettings) {
                Icon(Icons.Rounded.Settings, contentDescription = "إعدادات", tint = TextMain, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun IosCircleIconButton(
    active: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val bg by animateColorAsState(if (active) IosYellowSoft else CardBg, label = "icoBg")
    val border by animateColorAsState(if (active) IosYellow else DividerLine, label = "icoBorder")
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(bg)
            .border(0.6.dp, border, CircleShape)
            .clickable(onClick = onClick)
    ) {
        content()
    }
}

@Composable
private fun IosFocusReticle(
    tapPos: Offset,
    tapId: Int,
    vfWidth: Float,
    evComp: Int,
    isManualFocus: Boolean,
    isDraggingEv: Boolean,
) {
    val scaleAnim = remember(tapId) { Animatable(1.38f) }
    LaunchedEffect(tapId) {
        scaleAnim.animateTo(1.0f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium))
    }
    val pulseTransition = rememberInfiniteTransition(label = "focusPulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.62f,
        animationSpec = infiniteRepeatable(tween(520), RepeatMode.Reverse),
        label = "pulseAlpha"
    )
    val sunOnLeft = tapPos.x > vfWidth * 0.72f

    Box(
        modifier = Modifier
            .offset { IntOffset((tapPos.x - 42.dp.toPx()).roundToInt(), (tapPos.y - 42.dp.toPx()).roundToInt()) }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (sunOnLeft) {
                IosEvSunRail(evComp = evComp, active = isDraggingEv)
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .scale(scaleAnim.value)
                        .alpha(if (isDraggingEv) 1f else pulseAlpha)
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val s = size.width
                        val stroke = 1.6.dp.toPx()
                        val tick = 7.dp.toPx()
                        drawRect(color = IosYellow, style = androidx.compose.ui.graphics.drawscope.Stroke(width = stroke))
                        // Authentic iOS 4 inner crosshair ticks
                        drawLine(IosYellow, Offset(s / 2f, 0f), Offset(s / 2f, tick), stroke)
                        drawLine(IosYellow, Offset(s / 2f, s - tick), Offset(s / 2f, s), stroke)
                        drawLine(IosYellow, Offset(0f, s / 2f), Offset(tick, s / 2f), stroke)
                        drawLine(IosYellow, Offset(s - tick, s / 2f), Offset(s, s / 2f), stroke)
                    }
                }
                Spacer(Modifier.height(4.dp))
                Surface(
                    color = GlassDark,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(0.5.dp, IosYellow.copy(alpha = 0.55f))
                ) {
                    val evStr = if (evComp != 0) " · ${if (evComp > 0) "+" else ""}$evComp" else ""
                    Text(
                        text = (if (isManualFocus) "MF" else "AF") + evStr,
                        color = IosYellow,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            }

            if (!sunOnLeft) {
                IosEvSunRail(evComp = evComp, active = isDraggingEv)
            }
        }
    }
}

@Composable
private fun IosEvSunRail(evComp: Int, active: Boolean) {
    val norm = ((evComp + 12) / 24f).coerceIn(0f, 1f)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .width(20.dp)
            .height(82.dp)
    ) {
        if (active || evComp != 0) {
            Box(
                modifier = Modifier
                    .width(1.2.dp)
                    .height(74.dp)
                    .background(IosYellow.copy(alpha = 0.65f))
            )
        }
        val yOffsetDp = ((0.5f - norm) * 56f).dp
        Icon(
            Icons.Rounded.WbSunny,
            contentDescription = "EV",
            tint = IosYellow,
            modifier = Modifier
                .offset(y = yOffsetDp)
                .size(16.dp)
        )
    }
}

@Composable
private fun IosQuickAwbBar(
    kelvin: Int,
    onKelvinChange: (Int) -> Unit,
    onReEnableAwb: () -> Unit,
) {
    Surface(
        color = GlassDark,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(0.6.dp, DividerLine),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "${kelvin}K",
                color = IosYellow,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.width(44.dp)
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(28.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(
                            Brush.horizontalGradient(
                                listOf(Color(0xFF5EA8FF), Color(0xFFFFFFFF), Color(0xFFFFA94D))
                            )
                        )
                )
                Slider(
                    value = kelvin.toFloat(),
                    onValueChange = { onKelvinChange((it / 50f).roundToInt() * 50) },
                    valueRange = 2500f..8500f,
                    colors = SliderDefaults.colors(
                        thumbColor = IosYellow,
                        activeTrackColor = Color.Transparent,
                        inactiveTrackColor = Color.Transparent
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            CleanChip("AWB", false, onClick = onReEnableAwb)
        }
    }
}

@Composable
private fun IosQuickFocusDepthBar(
    focusDistance: Float,
    maxFocus: Float,
    peakingEnabled: Boolean,
    onFocusChange: (Float) -> Unit,
    onTogglePeaking: () -> Unit,
    onBackToAf: () -> Unit,
) {
    Surface(
        color = GlassDark,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(0.6.dp, IosYellow.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("∞", color = TextMuted, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Slider(
                value = focusDistance.coerceIn(0f, maxFocus),
                onValueChange = onFocusChange,
                valueRange = 0f..maxFocus,
                colors = SliderDefaults.colors(
                    thumbColor = IosYellow,
                    activeTrackColor = IosYellow,
                    inactiveTrackColor = CardBg
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(28.dp)
            )
            Text(
                text = "%.1f".format(focusDistance),
                color = IosYellow,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.width(26.dp)
            )
            CleanChip("Peak", peakingEnabled, onClick = onTogglePeaking)
            CleanChip("AF", false, onClick = onBackToAf)
        }
    }
}

@Composable
private fun IosZoomWheelSlider(
    zoom: Float,
    maxZoom: Float,
    onZoomChange: (Float) -> Unit,
) {
    Surface(
        color = GlassDark,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(0.6.dp, DividerLine),
        modifier = Modifier.fillMaxWidth(0.88f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("1x", color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
            Slider(
                value = zoom.coerceIn(1f, maxZoom),
                onValueChange = onZoomChange,
                valueRange = 1f..maxZoom,
                colors = SliderDefaults.colors(
                    thumbColor = IosYellow,
                    activeTrackColor = IosYellow,
                    inactiveTrackColor = CardBg
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(28.dp)
            )
            Text(
                text = "${"%.1f".format(zoom)}x",
                color = IosYellow,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.width(34.dp)
            )
        }
    }
}

@Composable
private fun IosZoomCapsule(
    activeZoom: Float,
    maxZoom: Float,
    hasUltrawide: Boolean,
    isFront: Boolean,
    wheelOpen: Boolean,
    onSelectZoom: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val items = remember(hasUltrawide, isFront, maxZoom) {
        if (isFront) {
            listOf(1f)
        } else {
            buildList {
                if (hasUltrawide) add(0.6f)
                add(1f)
                if (maxZoom >= 1.95f) add(2f)
                if (maxZoom >= 2.95f) add(3f)
                if (maxZoom >= 4.95f) add(5f)
                if (maxZoom >= 9.95f) {
                    add(10f)
                } else if (maxZoom >= 7.5f) {
                    add(maxZoom.toInt().toFloat())
                }
            }
        }
    }
    val selectedIdx = remember(items, activeZoom) {
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        items.forEachIndexed { idx, z ->
            val d = abs(activeZoom - z)
            if (d < bestDist) {
                bestDist = d
                bestIdx = idx
            }
        }
        bestIdx
    }

    Surface(
        color = GlassPill,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(0.6.dp, if (wheelOpen) IosYellow.copy(alpha = 0.65f) else DividerLine),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.5.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEachIndexed { idx, z ->
                val isSelected = idx == selectedIdx
                val bg by animateColorAsState(if (isSelected) Color(0xFF2C2C2E) else Color.Transparent, label = "zBg")
                val scale by animateFloatAsState(
                    targetValue = if (isSelected) 1.07f else 0.94f,
                    animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                    label = "zScale"
                )
                val label = when {
                    isSelected && activeZoom >= 1f -> {
                        val rounded = (activeZoom * 10f).roundToInt() / 10f
                        if (abs(rounded - rounded.toInt()) < 0.05f) "${rounded.toInt()}x" else "${"%.1f".format(rounded)}x"
                    }
                    z == 0.6f -> if (isSelected) ".6x" else ".6"
                    else -> "${z.toInt()}"
                }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(if (isSelected) 34.dp else 28.dp)
                        .scale(scale)
                        .clip(CircleShape)
                        .background(bg)
                        .border(
                            if (isSelected) 0.8.dp else 0.dp,
                            if (isSelected) IosYellow.copy(alpha = 0.60f) else Color.Transparent,
                            CircleShape
                        )
                        .clickable { onSelectZoom(z) }
                ) {
                    Text(
                        text = label,
                        color = if (isSelected) IosYellow else TextMain.copy(alpha = 0.86f),
                        fontSize = if (isSelected) 10.sp else 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun IosShutterButton(
    isVideo: Boolean,
    isRecording: Boolean,
    isProcessing: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.88f else 1.0f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium),
        label = "shutterScale"
    )
    val innerSize by animateDpAsState(
        targetValue = if (isRecording) 28.dp else if (isProcessing) 54.dp else 60.dp,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "shutterSize"
    )
    val innerCorner by animateDpAsState(
        targetValue = if (isRecording) 8.dp else 30.dp,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "shutterCorner"
    )
    val innerColor by animateColorAsState(
        targetValue = when {
            isVideo -> IosRed
            isProcessing -> IosYellow.copy(alpha = 0.92f)
            else -> Color.White
        },
        animationSpec = tween(180),
        label = "shutterColor"
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(76.dp)
            .clip(CircleShape)
            .border(3.5.dp, if (isProcessing) Color.White.copy(alpha = 0.28f) else Color.White, CircleShape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
    ) {
        if (isProcessing) {
            ShutterLoadingArc()
        }
        Box(
            modifier = Modifier
                .size(innerSize)
                .scale(pressScale)
                .clip(RoundedCornerShape(innerCorner))
                .background(innerColor)
        )
    }
}

@Composable
private fun ShutterLoadingArc() {
    val spinTransition = rememberInfiniteTransition(label = "hdrSpin")
    val spinAngle by spinTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "hdrSpinAngle"
    )
    // Reading spinAngle strictly inside graphicsLayer skips Composition/Layout/Draw and rotates on RenderThread
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .padding(2.dp)
            .graphicsLayer { rotationZ = spinAngle }
    ) {
        drawArc(
            color = IosYellow,
            startAngle = 0f,
            sweepAngle = 115f,
            useCenter = false,
            style = Stroke(width = 3.8.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}

@Composable
private fun CleanBlackmagicBar(state: LumaUiState) {
    val t = state.telemetry
    val remMin = FormatUtils.estimateRemainingMinutes(t.freeStorageGb, state.videoBitrate.mbps)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0A0A0C))
            .padding(horizontal = 16.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = t.actualStreamSizeLabel,
            color = IosYellow,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
        AudioVuBar(db = t.audioDbLevel)
        Text(
            text = "${"%.1f".format(t.freeStorageGb)}GB · ${remMin}m",
            color = TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun AudioVuBar(db: Float) {
    val norm = ((db + 60f) / 60f).coerceIn(0f, 1f)
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until 12) {
            val active = norm >= (i + 1) / 12f
            val col = when {
                !active -> Color(0xFF28282C)
                i >= 10 -> IosRed
                i >= 7 -> IosYellow
                else -> IosGreen
            }
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(8.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(col)
            )
        }
    }
}

@Composable
private fun FiltersTabContent(
    state: LumaUiState,
    selectedCategory: FilterCategory,
    onSelectCategory: (FilterCategory) -> Unit,
    onSelectPreset: (ColorPreset) -> Unit,
    onIntensityChange: (Float) -> Unit,
    onImportLut: () -> Unit,
    onClearLut: () -> Unit,
    onLutIntensityChange: (Float) -> Unit,
    onToggleDisplayLutOnly: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterCategory.entries.forEach { cat ->
                    CleanChip(cat.labelAr, selectedCategory == cat) { onSelectCategory(cat) }
                }
            }
            CleanChip(
                text = if (state.grade.activeLutName != null) "LUT ✓" else "+ .cube",
                selected = state.grade.activeLutName != null,
                onClick = onImportLut
            )
        }

        val presets = ColorPreset.entries.filter { it.category == selectedCategory }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            presets.forEach { p ->
                val sel = state.grade.preset == p
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .width(66.dp)
                        .clickable { onSelectPreset(p) }
                ) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Brush.linearGradient(listOf(Color(p.swatchHex1), Color(p.swatchHex2))))
                            .border(if (sel) 2.dp else 0.6.dp, if (sel) IosYellow else DividerLine, RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(p.shortName, color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = p.nameAr,
                        color = if (sel) IosYellow else TextMuted,
                        fontSize = 10.sp,
                        maxLines = 1
                    )
                }
            }
        }

        if (state.grade.preset != ColorPreset.NATURAL) {
            CleanSlider("قوة الفلتر", "${(state.grade.presetIntensity * 100).roundToInt()}%", state.grade.presetIntensity, 0f..1f, onIntensityChange)
        }

        if (state.grade.activeLutName != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("LUT: ${state.grade.activeLutName}", color = IosYellow, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                CleanChip("إزالة", false, onClick = onClearLut)
            }
            CleanSlider("قوة LUT", "${(state.grade.lutIntensity * 100).roundToInt()}%", state.grade.lutIntensity, 0f..1f, onLutIntensityChange)
            CleanSwitchRow("معاينة LUT فقط", state.grade.displayLutOnly, onChange = onToggleDisplayLutOnly)
        }
    }
}

@Composable
private fun ColorsAndDenoiseTabContent(state: LumaUiState, viewModel: LumaViewModel) {
    val g = state.grade
    var showAdvanced by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            CleanSwitchRow("حماية البشرة", g.skinToneGuard, modifier = Modifier.weight(1f)) { v ->
                viewModel.updateGrade { it.copy(skinToneGuard = v) }
            }
            Spacer(Modifier.width(8.dp))
            CleanChip("إعادة", false) {
                viewModel.playUiTap()
                viewModel.resetGradeAdjustments()
            }
        }

        CleanSlider("النويز", "${(g.denoise * 100).roundToInt()}%", g.denoise, 0f..1f) { v ->
            viewModel.updateGrade { it.copy(denoise = v) }
        }
        CleanSlider("الحدة", "${(g.sharpness * 100).roundToInt()}%", g.sharpness, 0f..1f) { v ->
            viewModel.updateGrade { it.copy(sharpness = v) }
        }
        CleanSlider("الدفء", "%+.0f".format(g.warmth * 100), g.warmth, -1f..1f) { v ->
            viewModel.updateGrade { it.copy(warmth = v) }
        }
        CleanSlider("التباين", "%+.0f".format(g.contrast * 100), g.contrast, -1f..1f) { v ->
            viewModel.updateGrade { it.copy(contrast = v) }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showAdvanced = !showAdvanced }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("إضافي", color = TextMuted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Icon(
                if (showAdvanced) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = TextMuted,
                modifier = Modifier.size(18.dp)
            )
        }

        AnimatedVisibility(visible = showAdvanced) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CleanSlider("التشبع", "%+.0f".format(g.saturation * 100), g.saturation, -1f..1f) { v ->
                    viewModel.updateGrade { it.copy(saturation = v) }
                }
                CleanSlider("الحيوية", "%+.0f".format(g.vibrance * 100), g.vibrance, -1f..1f) { v ->
                    viewModel.updateGrade { it.copy(vibrance = v) }
                }
                CleanSlider("الظلال", "%+.0f".format(g.shadows * 100), g.shadows, -1f..1f) { v ->
                    viewModel.updateGrade { it.copy(shadows = v) }
                }
                CleanSlider("الإضاءة", "%+.0f".format(g.highlights * 100), g.highlights, -1f..1f) { v ->
                    viewModel.updateGrade { it.copy(highlights = v) }
                }
                CleanSlider("تحبب", "${(g.grain * 100).roundToInt()}%", g.grain, 0f..1f) { v ->
                    viewModel.updateGrade { it.copy(grain = v) }
                }
                CleanSlider("تظليل", "${(g.vignette * 100).roundToInt()}%", g.vignette, 0f..1f) { v ->
                    viewModel.updateGrade { it.copy(vignette = v) }
                }
            }
        }
    }
}

@Composable
private fun ManualTabContent(
    state: LumaUiState,
    activeDial: ManualDial,
    onSelectDial: (ManualDial) -> Unit,
    viewModel: LumaViewModel,
) {
    val c = state.controls
    val lens = state.activeLens

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ManualDial.entries.forEach { d ->
                val isAuto = when (d) {
                    ManualDial.ISO, ManualDial.SHUTTER -> c.autoExposure
                    ManualDial.FOCUS -> c.autoFocus
                    ManualDial.WB -> c.wbAuto
                    ManualDial.EV -> c.evCompensation == 0
                }
                val sel = activeDial == d
                Surface(
                    color = if (sel) IosYellowSoft else CardBg,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.8.dp, if (sel) IosYellow else Color.Transparent),
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onSelectDial(d) }
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(vertical = 7.dp)
                    ) {
                        Text(d.label, color = if (sel) IosYellow else TextMain, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                        Text(if (isAuto) "AUTO" else "MAN", color = if (isAuto) TextMuted else IosYellow, fontSize = 8.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }

        when (activeDial) {
            ManualDial.ISO -> {
                val minIso = (lens?.isoRange?.lower ?: 50).toFloat()
                val maxIso = (lens?.isoRange?.upper ?: 6400).coerceAtMost(12800).toFloat()
                CleanSwitchRow("ISO تلقائي", c.autoExposure) { v -> viewModel.updateControls { it.copy(autoExposure = v) } }
                if (!c.autoExposure) {
                    CleanSlider("ISO", "${c.iso}", c.iso.toFloat(), minIso..maxIso) { v ->
                        viewModel.updateControls { it.copy(autoExposure = false, iso = v.roundToInt()) }
                    }
                }
            }
            ManualDial.SHUTTER -> {
                CleanSwitchRow("شتر تلقائي", c.autoExposure) { v -> viewModel.updateControls { it.copy(autoExposure = v) } }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ShutterAngle.entries.forEach { ang ->
                        CleanChip(ang.label, !c.autoExposure && c.useShutterAngle && c.shutterAngle == ang) {
                            viewModel.playUiTap()
                            viewModel.setShutterAngle(ang)
                        }
                    }
                }
                if (!c.autoExposure) {
                    val expLog = ((kotlin.math.ln(c.shutterSpeedNs.coerceAtLeast(100_000L).toDouble()) - kotlin.math.ln(100_000.0)) /
                        (kotlin.math.ln(1_000_000_000.0) - kotlin.math.ln(100_000.0))).toFloat().coerceIn(0f, 1f)
                    CleanSlider("الشتر", FormatUtils.formatShutter(c.shutterSpeedNs), expLog, 0f..1f) { t ->
                        val ns = (100_000.0 * (10000.0).pow(t.toDouble())).toLong()
                        viewModel.updateControls { it.copy(autoExposure = false, useShutterAngle = false, shutterSpeedNs = ns) }
                    }
                }
            }
            ManualDial.FOCUS -> {
                val maxF = (lens?.minFocusDistance ?: 10f).coerceAtLeast(1f)
                CleanSwitchRow("AF تلقائي", c.autoFocus) { v ->
                    viewModel.updateControls { it.copy(autoFocus = v) }
                }
                if (!c.autoFocus) {
                    CleanSlider("F", "%.2f".format(c.focusDistance), c.focusDistance, 0f..maxF) { v ->
                        viewModel.setManualFocusDistance(v)
                    }
                }
            }
            ManualDial.WB -> {
                CleanSwitchRow("AWB تلقائي", c.wbAuto) { v ->
                    viewModel.updateControls { it.copy(wbAuto = v) }
                }
                if (!c.wbAuto) {
                    CleanSlider("Kelvin", "${c.wbKelvin}K", c.wbKelvin.toFloat(), 2500f..8500f) { v ->
                        viewModel.setWbKelvin((v / 50f).roundToInt() * 50)
                    }
                }
            }
            ManualDial.EV -> {
                CleanSlider("EV", "${if (c.evCompensation > 0) "+" else ""}${c.evCompensation}", c.evCompensation.toFloat(), -12f..12f) { v ->
                    viewModel.updateControls { it.copy(autoExposure = true, evCompensation = v.roundToInt()) }
                }
            }
        }
    }
}

@Composable
private fun VideoAndBlackmagicTabContent(state: LumaUiState, viewModel: LumaViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AspectRatioMode.entries.forEach { r ->
                CleanChip(r.badge, state.aspectRatio == r) {
                    viewModel.playUiTap()
                    viewModel.setAspectRatio(r)
                }
            }
        }

        if (state.mode.isVideo) {
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VideoPipelineMode.entries.forEach { p ->
                    CleanChip(p.labelAr, state.videoPipeline == p) {
                        viewModel.playUiTap()
                        viewModel.setVideoPipeline(p)
                    }
                }
            }
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VideoQualityPreset.entries.forEach { q ->
                    CleanChip(q.badge, state.videoQuality == q) {
                        viewModel.playUiTap()
                        viewModel.setVideoQuality(q)
                    }
                }
                VideoFps.entries.forEach { f ->
                    CleanChip("${f.fps}fps", state.videoFps == f) {
                        viewModel.playUiTap()
                        viewModel.setVideoFps(f)
                    }
                }
            }
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                VideoBitrate.entries.forEach { b ->
                    CleanChip("${b.mbps}M", state.videoBitrate == b) {
                        viewModel.playUiTap()
                        viewModel.setVideoBitrate(b)
                    }
                }
                VideoEncoderType.entries.forEach { e ->
                    CleanChip(e.badge, state.videoEncoder == e) {
                        viewModel.playUiTap()
                        viewModel.setVideoEncoder(e)
                    }
                }
            }
            if (state.videoPipeline == VideoPipelineMode.DIRECT_4K_NATIVE) {
                CleanSwitchRow("HDR 10-Bit HLG", state.controls.hdr10BitDirect) { v ->
                    viewModel.updateControls { it.copy(hdr10BitDirect = v) }
                }
            }
        } else {
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PhotoCaptureFormat.entries.forEach { f ->
                    CleanChip(f.labelAr, state.photoFormat == f) {
                        viewModel.playUiTap()
                        viewModel.setPhotoFormat(f)
                    }
                }
            }
            RawBurstFramesControlCard(
                frameCount = state.controls.rawBurstFrames,
                onFrameCountChange = { n -> viewModel.updateControls { it.copy(rawBurstFrames = n) } }
            )
        }

        HorizontalDivider(color = DividerLine)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Zebra", color = TextMain, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                ZebraLevel.entries.forEach { z ->
                    CleanChip(z.label, state.grade.zebraLevel == z) {
                        viewModel.playUiTap()
                        viewModel.updateGrade { it.copy(zebraLevel = z) }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
            CleanChip("Focus Peak", state.grade.focusPeaking) {
                viewModel.playUiTap()
                viewModel.updateGrade { it.copy(focusPeaking = !it.focusPeaking) }
            }
            CleanChip("False Color", state.grade.falseColor) {
                viewModel.playUiTap()
                viewModel.updateGrade { it.copy(falseColor = !it.falseColor) }
            }
            CleanChip("Histogram", state.controls.showHistogram) {
                viewModel.playUiTap()
                viewModel.updateControls { it.copy(showHistogram = !it.showHistogram) }
            }
            CleanChip("Audio Bar", state.controls.showBlackmagicBar) {
                viewModel.playUiTap()
                viewModel.updateControls { it.copy(showBlackmagicBar = !it.showBlackmagicBar) }
            }
        }
    }
}

@Composable
private fun RawBurstFramesControlCard(
    frameCount: Int,
    onFrameCountChange: (Int) -> Unit,
) {
    val clamped = frameCount.coerceIn(
        ManualCameraControls.MIN_RAW_BURST_FRAMES,
        ManualCameraControls.MAX_RAW_BURST_FRAMES
    )
    Surface(
        color = CardBg,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(0.6.dp, DividerLine),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CleanSlider(
                label = "إطارات RAW",
                valueText = "${clamped}F",
                value = clamped.toFloat(),
                range = ManualCameraControls.MIN_RAW_BURST_FRAMES.toFloat()..ManualCameraControls.MAX_RAW_BURST_FRAMES.toFloat(),
                onChange = { v -> onFrameCountChange(v.roundToInt()) }
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(2, 6, 12, 15, 20, 25, 30).forEach { preset ->
                    CleanChip(
                        text = if (preset == 30) "30 Max" else "$preset",
                        selected = clamped == preset
                    ) {
                        onFrameCountChange(preset)
                    }
                }
            }
        }
    }
}

@Composable
private fun CleanSettingsDialog(
    state: LumaUiState,
    viewModel: LumaViewModel,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            color = SheetBg,
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(0.6.dp, DividerLine),
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 580.dp)
        ) {
            Column(
                modifier = Modifier
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("الإعدادات", color = TextMain, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Surface(
                            color = IosYellowSoft,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(0.6.dp, IosYellow.copy(alpha = 0.6f))
                        ) {
                            Text(
                                "v14.0.1",
                                color = IosYellow,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "إغلاق", tint = TextMuted)
                    }
                }

                RawBurstFramesControlCard(
                    frameCount = state.controls.rawBurstFrames,
                    onFrameCountChange = { n -> viewModel.updateControls { it.copy(rawBurstFrames = n) } }
                )

                Surface(
                    color = CardBg,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        CleanSwitchRow("ألوان فيديو طبيعية افتراضياً (Natural)", state.grade.videoNaturalProfile) { v ->
                            viewModel.updateGrade { it.copy(videoNaturalProfile = v) }
                        }
                        CleanSwitchRow("HDR+ المحسن (LTM + تعدد التعريض)", state.controls.hdrPlusEnhanced) { v ->
                            viewModel.updateControls { it.copy(hdrPlusEnhanced = v) }
                        }
                        CleanSwitchRow("أصوات الكاميرا والاهتزاز", state.controls.cameraSoundsEnabled) { v ->
                            viewModel.updateControls { it.copy(cameraSoundsEnabled = v) }
                        }
                        CleanSwitchRow("التثبيت البصري OIS", state.controls.oisEnabled) { v ->
                            viewModel.updateControls { it.copy(oisEnabled = v) }
                        }
                        CleanSwitchRow("مايكروفون خام Pro Audio", state.controls.proUnprocessedMic) { v ->
                            viewModel.updateControls { it.copy(proUnprocessedMic = v) }
                        }
                        CleanSwitchRow("الشبكة (Grid)", state.controls.showGrid) { v ->
                            viewModel.updateControls { it.copy(showGrid = v) }
                        }
                        CleanSwitchRow("ميزان الأفق", state.controls.showLevel) { v ->
                            viewModel.updateControls { it.copy(showLevel = v) }
                        }
                        CleanSwitchRow("أولوية الروت للفيديو", state.autoRootBoostOnRec) { v ->
                            viewModel.setAutoRootBoostOnRec(v)
                        }
                    }
                }

                Surface(
                    color = CardBg,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (state.rootStatus.rootGranted) "Phase 4 Vulkan 1.3 Compute · Root: ${state.rootStatus.suManager} ✓" else "Phase 4 Vulkan 1.3 Compute (Zero-Copy AHB)",
                            color = if (state.rootStatus.rootGranted) IosGreen else IosYellow,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = state.halSummary,
                            color = TextMain,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            text = state.nativeVulkanSummary,
                            color = IosGreen,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            text = state.vulkanEngineSummary,
                            color = if (state.vulkanEngineSummary.contains("READY")) IosGreen else IosYellow,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            text = "Pipeline: NDK AHB RAW16 + NEON IC-LK -> Vulkan 1.3 (50MP · Night · DNG · 3DLUT)",
                            color = TextMuted,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        if (state.rootStatus.lastActionLog.isNotBlank()) {
                            Text(state.rootStatus.lastActionLog, color = TextMuted, fontSize = 10.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CleanChip("فحص الروت", state.rootStatus.rootGranted) { viewModel.inspectRootHal() }
                            CleanChip("تقرير HAL", false) { viewModel.exportHalDiagnostics() }
                            CleanChip("نسخ HAL", false) { viewModel.copyHalDiagnosticsToClipboard() }
                        }
                    }
                }

                state.lenses.forEach { lens ->
                    Surface(
                        color = CardBg,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("${lens.labelAr} · f/${"%.1f".format(lens.aperture)}", color = TextMain, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                            Text(
                                lens.maxRawSize?.let { "RAW ${it.width}×${it.height}" } ?: "${lens.maxJpegSize.width}×${lens.maxJpegSize.height}",
                                color = TextMuted,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CleanHistogramWidget(bins: FloatArray, clip: Float, modifier: Modifier = Modifier) {
    Surface(
        color = GlassPill,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.6.dp, if (clip > 6f) IosRed else DividerLine),
        modifier = modifier.width(96.dp)
    ) {
        Canvas(modifier = Modifier.padding(5.dp).fillMaxWidth().height(26.dp)) {
            val count = bins.size.coerceAtLeast(1)
            val bw = size.width / count
            for (i in 0 until count) {
                val h = bins[i].coerceIn(0f, 1f) * size.height
                drawRect(
                    color = if (i >= count - 2 && clip > 4f) IosRed else IosYellow.copy(alpha = 0.85f),
                    topLeft = Offset(i * bw, size.height - h),
                    size = Size((bw - 1f).coerceAtLeast(1f), h)
                )
            }
        }
    }
}

@Composable
private fun CleanChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (selected) IosYellowSoft else CardBg, label = "chipBg")
    val border by animateColorAsState(if (selected) IosYellow else Color.Transparent, label = "chipBorder")
    Surface(
        color = bg,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(0.8.dp, border),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text = text,
            color = if (selected) IosYellow else TextMain,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun CleanSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = TextMain, fontSize = 12.sp)
            Text(valueText, color = IosYellow, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            colors = SliderDefaults.colors(thumbColor = IosYellow, activeTrackColor = IosYellow, inactiveTrackColor = Color(0xFF3A3A3C)),
            modifier = Modifier.height(28.dp)
        )
    }
}

@Composable
private fun CleanSwitchRow(
    title: String,
    checked: Boolean,
    modifier: Modifier = Modifier,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(title, color = TextMain, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedTrackColor = IosGreen,
                checkedThumbColor = Color.White,
                uncheckedTrackColor = Color(0xFF3A3A3C),
                uncheckedThumbColor = Color.White
            )
        )
    }
}

@Composable
private fun CleanPermissionScreen(onGrant: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OledBlack)
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("LumaPro", color = TextMain, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("اسمح بالوصول للكاميرا والمايكروفون", color = TextMuted, fontSize = 13.sp)
        Spacer(Modifier.height(22.dp))
        Button(
            onClick = onGrant,
            colors = ButtonDefaults.buttonColors(containerColor = IosYellow, contentColor = Color.Black),
            shape = RoundedCornerShape(999.dp),
            contentPadding = PaddingValues(horizontal = 28.dp, vertical = 12.dp)
        ) {
            Text("السماح", fontWeight = FontWeight.Bold, fontSize = 14.sp)
        }
    }
}
