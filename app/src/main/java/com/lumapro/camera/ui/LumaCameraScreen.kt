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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.lumapro.camera.model.AntibandingMode
import com.lumapro.camera.model.AspectRatioMode
import com.lumapro.camera.model.CameraMode
import com.lumapro.camera.model.CaptureStage
import com.lumapro.camera.model.ColorPreset
import com.lumapro.camera.model.FilterCategory
import com.lumapro.camera.model.FormatUtils
import com.lumapro.camera.model.GridStyle
import com.lumapro.camera.model.HdrMode
import com.lumapro.camera.model.LongExposureDuration
import com.lumapro.camera.model.ManualCameraControls
import com.lumapro.camera.model.NightModeSetting
import com.lumapro.camera.model.PhotoCaptureFormat
import com.lumapro.camera.model.PhotographicStylePalette
import com.lumapro.camera.model.ShutterAngle
import com.lumapro.camera.model.TimerMode
import com.lumapro.camera.model.TopBarTool
import com.lumapro.camera.model.VideoBitrate
import com.lumapro.camera.model.VideoEncoderType
import com.lumapro.camera.model.VideoFps
import com.lumapro.camera.model.VideoPipelineMode
import com.lumapro.camera.model.VideoQualityPreset
import com.lumapro.camera.model.VolumeKeyAction
import com.lumapro.camera.model.ZebraLevel
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

// Flagship Liquid Glass & iOS 18 Pro Palette
private val OledBlack = Color(0xFF000000)
private val GlassPill = Color(0xB818181C)
private val GlassDark = Color(0xD2141418)
private val SheetBg = Color(0xF2151519)
private val CardBg = Color(0xFF222226)
private val IosYellow = Color(0xFFFFD60A)
private val IosYellowSoft = Color(0x2EFFD60A)
private val IosRed = Color(0xFFFF3B30)
private val IosGreen = Color(0xFF30D158)
private val TextMain = Color(0xFFFFFFFF)
private val TextMuted = Color(0xFF94949B)
private val DividerLine = Color(0x2BFFFFFF)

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

    // Smooth icon counter-rotation when user tilts phone to landscape (zero Activity reload!)
    val iconRotDeg by animateFloatAsState(
        targetValue = when (state.deviceOrientationDeg) {
            90 -> -90f
            270 -> 90f
            180 -> 180f
            else -> 0f
        },
        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow),
        label = "orientationIconRot"
    )

    // Physical LTR Focus Reticle + Decoupled AE Metering Dot + AE/AF Lock state
    var focusTapPos by remember { mutableStateOf<Offset?>(null) }
    var aeMeterPos by remember { mutableStateOf<Offset?>(null) }
    var focusTapId by remember { mutableIntStateOf(0) }
    var evDragging by remember { mutableStateOf(false) }

    LaunchedEffect(focusTapId, evDragging, state.controls.aeAfLocked, aeMeterPos) {
        if (focusTapPos != null && !evDragging && !state.controls.aeAfLocked) {
            delay(if (aeMeterPos != null) 4200L else 2600L)
            focusTapPos = null
            aeMeterPos = null
        }
    }

    // Subtle Liquid-Glass Shutter Rim Pulse (ZERO black screen! Viewfinder stays 100% live!)
    val shutterPulseAlpha = remember { Animatable(0f) }
    LaunchedEffect(state.shutterFlashTick) {
        if (state.shutterFlashTick > 0L) {
            shutterPulseAlpha.snapTo(0.16f)
            shutterPulseAlpha.animateTo(0f, animationSpec = tween(90, easing = FastOutSlowInEasing))
        }
    }

    // Instant Postview & Saved Media Spring Pop Animation on Gallery Thumbnail
    val thumbScale = remember { Animatable(1f) }
    LaunchedEffect(state.postviewPopTick, state.lastSavedUri) {
        if (state.postviewPopTick > 0L || state.lastSavedUri != null) {
            thumbScale.snapTo(1.24f)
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
        // 1. Customizable Flagship Liquid Glass Top Bar
        IosTopBar(
            state = state,
            iconRotationDeg = iconRotDeg,
            videoColorStripOpen = videoColorStripOpen,
            onToggleFlash = {
                viewModel.playUiTap()
                viewModel.updateControls { it.copy(flashTorch = !it.flashTorch) }
            },
            onToggleHdrPlus = { viewModel.toggleHdrPlus() },
            onToggleUltraHdr = { viewModel.toggleUltraHdr() },
            onToggleMotionPhoto = { viewModel.toggleMotionPhoto() },
            onToggleVideoColorStrip = {
                viewModel.playUiTap()
                videoColorStripOpen = !videoColorStripOpen
            },
            onToggleAwb = { viewModel.toggleAwb() },
            onToggleFocus = { viewModel.toggleFocusMode() },
            onToggleZsl = { viewModel.toggleZslPreBuffer() },
            onCycleGrid = { viewModel.cycleGridStyle() },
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

        // Optional Blackmagic Audio / Timecode Bar
        AnimatedVisibility(
            visible = state.controls.showBlackmagicBar || state.isRecording,
            enter = expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            CleanBlackmagicBar(
                state = state,
                onToggleRec709 = { viewModel.toggleLogRec709Preview() }
            )
        }

        // 2. Clean Framed Viewfinder Stage — EXPLICIT LayoutDirection.Ltr fixes Arabic RTL mirrored touch/reticle!
        // Floating translucent drawers live INSIDE this same weight(1f) Box so opening ANY drawer NEVER shrinks the viewfinder!
        val parentLayoutDir = LocalLayoutDirection.current
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(OledBlack)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center
            ) {
                val ratio = state.aspectRatio
                val targetDisplayAspect = when (ratio) {
                    AspectRatioMode.RATIO_4_3 -> 3f / 4f
                    AspectRatioMode.RATIO_16_9 -> 16f / 9f
                    AspectRatioMode.RATIO_9_16 -> 9f / 16f
                    AspectRatioMode.RATIO_239_1 -> 2.39f
                    AspectRatioMode.RATIO_1_1 -> 1f
                }
                val displayAspect by animateFloatAsState(
                    targetValue = targetDisplayAspect,
                    animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow),
                    label = "vfDisplayAspect"
                )

                var vfWidth by remember { mutableFloatStateOf(1f) }
                var vfHeight by remember { mutableFloatStateOf(1f) }

                // Tap outside the viewfinder frame (e.g. black bars in 16:9 / 2.39:1) dismisses open sheets cleanly
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(sheetOpen, zoomWheelOpen) {
                            detectTapGestures(
                                onTap = {
                                    if (sheetOpen) sheetOpen = false
                                    else if (zoomWheelOpen) zoomWheelOpen = false
                                }
                            )
                        }
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(displayAspect, matchHeightConstraintsFirst = displayAspect < 1f)
                        .clip(RoundedCornerShape(22.dp))
                        .border(
                            width = if (shutterPulseAlpha.value > 0.02f) 1.8.dp else 0.7.dp,
                            color = if (shutterPulseAlpha.value > 0.02f) Color.White.copy(alpha = 0.85f) else DividerLine,
                            shape = RoundedCornerShape(22.dp)
                        )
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
                            detectTapGestures(
                                onTap = { offset ->
                                    if (sheetOpen) {
                                        sheetOpen = false
                                    } else if (zoomWheelOpen) {
                                        zoomWheelOpen = false
                                    } else {
                                        focusTapPos = offset
                                        aeMeterPos = null
                                        focusTapId++
                                        viewModel.tapToFocus(offset.x / vfWidth, offset.y / vfHeight)
                                    }
                                },
                                onLongPress = { offset ->
                                    if (!sheetOpen && !zoomWheelOpen) {
                                        focusTapPos = offset
                                        aeMeterPos = null
                                        focusTapId++
                                        viewModel.setAeAfLock(true, offset.x / vfWidth, offset.y / vfHeight)
                                    }
                                }
                            )
                        }
                        .pointerInput(focusTapId, state.isRecording) {
                            var evAccum = 0f
                            var swipeXAccum = 0f
                            var swipeYAccum = 0f
                            var modeSwiped = false
                            detectDragGestures(
                                onDragStart = {
                                    evAccum = 0f
                                    swipeXAccum = 0f
                                    swipeYAccum = 0f
                                    modeSwiped = false
                                    if (focusTapPos != null) evDragging = true
                                },
                                onDragEnd = { evDragging = false; evAccum = 0f },
                                onDragCancel = { evDragging = false; evAccum = 0f },
                                onDrag = { change, dragAmount ->
                                    swipeXAccum += dragAmount.x
                                    swipeYAccum += dragAmount.y
                                    if (focusTapPos != null && abs(swipeYAccum) >= abs(swipeXAccum) * 0.8f) {
                                        change.consume()
                                        evAccum -= dragAmount.y
                                        val stepPx = 22f
                                        if (abs(evAccum) >= stepPx) {
                                            val delta = (evAccum / stepPx).toInt()
                                            evAccum -= delta * stepPx
                                            viewModel.playDialDetent()
                                            viewModel.updateControls {
                                                it.copy(
                                                    autoExposure = true,
                                                    evCompensation = (it.evCompensation + delta).coerceIn(-12, 12)
                                                )
                                            }
                                        }
                                    } else if (!modeSwiped && !state.isRecording &&
                                        abs(swipeXAccum) > 78f && abs(swipeXAccum) > abs(swipeYAccum) * 1.4f
                                    ) {
                                        change.consume()
                                        modeSwiped = true
                                        viewModel.stepModeBySwipe(if (swipeXAccum < 0f) 1 else -1)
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

                    // Thicker Dual-Tone High-Visibility Grid + Dual-Axis Pro Horizon Leveler (aligned to live frame!)
                    FlagshipCompositionOverlay(
                        gridStyle = if (state.controls.showGrid) state.controls.gridStyle else GridStyle.OFF,
                        showLevel = state.controls.showLevel,
                        rollDeg = state.telemetry.rollDeg,
                        pitchDeg = state.telemetry.pitchDeg,
                    )

                    // Phase 5C Live APU Object & Eye Focus Tracking Overlay (LTR frame coordinates!)
                    ApuTrackingOverlayCanvas(overlay = state.trackingOverlay)

                    // 100% Exact LTR Focus Reticle + Vertical EV Sun Rail + Independent Draggable AE Metering Dot
                    focusTapPos?.let { pos ->
                        FlagshipFocusAndAeOverlay(
                            focusPos = pos,
                            aePos = aeMeterPos,
                            tapId = focusTapId,
                            vfWidth = vfWidth,
                            vfHeight = vfHeight,
                            evComp = state.controls.evCompensation,
                            aeAfLocked = state.controls.aeAfLocked,
                            isManualFocus = !state.controls.autoFocus,
                            isDraggingEv = evDragging,
                            onDragAeMeter = { nextPos ->
                                aeMeterPos = nextPos
                                viewModel.setIndependentMeteringPoint(nextPos.x / vfWidth, nextPos.y / vfHeight)
                            }
                        )
                    }

                    // Subtle Translucent Glass Shutter Pulse (NO hard black curtain!)
                    if (shutterPulseAlpha.value > 0.005f) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.White.copy(alpha = shutterPulseAlpha.value))
                        )
                    }
                }

                // --- OUTER STAGE HUD OVERLAYS (never squished in 16:9 / 2.39:1 and never shrink the viewfinder!) ---

                // Top-Left Stack: Live Telemetry Pill + Smart Night / Tripod Stability Pill
                Column(
                    horizontalAlignment = Alignment.Start,
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                ) {
                    if (state.telemetry.iso > 0) {
                        Surface(
                            color = GlassPill,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(0.6.dp, DividerLine),
                        ) {
                            val tripodBadge = if (state.telemetry.isTripodStable) " · ⏣" else ""
                            Text(
                                text = "ISO ${state.telemetry.iso} · ${FormatUtils.formatShutter(state.telemetry.exposureNs)}$tripodBadge",
                                color = TextMain.copy(alpha = 0.94f),
                                fontSize = 10.sp,
                                style = TabularNumStyle,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                            )
                        }
                    }
                    if (!state.mode.isVideo &&
                        state.telemetry.captureStage == CaptureStage.IDLE &&
                        (state.mode == CameraMode.NIGHT_MFNR ||
                            state.controls.nightModeSetting == NightModeSetting.MAX ||
                            state.telemetry.autoNightRecommended ||
                            state.telemetry.isTripodStable)
                    ) {
                        SmartNightAndTripodPill(
                            setting = state.controls.nightModeSetting,
                            autoNightRecommended = state.telemetry.autoNightRecommended,
                            isTripodStable = state.telemetry.isTripodStable,
                            fastUi = state.controls.lightFastUiEnabled,
                            onCycleNight = { viewModel.cycleNightModeSetting() },
                        )
                    }
                }

                // Top-Right Stack: Optional Histogram + Minimal Queue / AE-AF Lock / Corner Status Pills
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                ) {
                    if (state.controls.showHistogram) {
                        CleanHistogramWidget(
                            bins = state.telemetry.histogramBins,
                            clip = state.telemetry.clippedHighlightsPct,
                            sourceLabel = state.telemetry.histogramSource,
                        )
                    }
                    FlagshipCornerStatusPills(
                        queue = state.shotQueue,
                        aeAfLocked = state.controls.aeAfLocked,
                        cornerStatus = state.cornerStatusText,
                        onUnlockAeAf = {
                            viewModel.clearFocusMetering()
                            focusTapPos = null
                            aeMeterPos = null
                        }
                    )
                }

                // Floating Manual AWB Kelvin + Tint Strip
                androidx.compose.animation.AnimatedVisibility(
                    visible = !state.controls.wbAuto,
                    enter = fadeIn(tween(180)) + slideInVertically { -it / 2 },
                    exit = fadeOut(tween(140)) + slideOutVertically { -it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 42.dp, start = 12.dp, end = 12.dp)
                ) {
                    IosQuickAwbBar(
                        kelvin = state.controls.wbKelvin,
                        tint = state.controls.wbTint,
                        onKelvinChange = { viewModel.setWbKelvin(it) },
                        onTintChange = { viewModel.setWbTint(it) },
                        onReEnableAwb = { viewModel.toggleAwb() }
                    )
                }

                // Floating Video Color Profile Strip
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.mode.isVideo && videoColorStripOpen,
                    enter = fadeIn(tween(180)) + slideInVertically { -it / 2 },
                    exit = fadeOut(tween(140)) + slideOutVertically { -it / 2 },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = if (!state.controls.wbAuto) 118.dp else 42.dp,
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

                // Phase 5C Dismissible Lens Smudge Warning Pill
                val showLensDirty = state.telemetry.lensDirtyDetected &&
                    System.currentTimeMillis() >= state.lensDirtyDismissedUntilMs
                androidx.compose.animation.AnimatedVisibility(
                    visible = showLensDirty,
                    enter = fadeIn(tween(180)) + slideInVertically { -it / 2 },
                    exit = fadeOut(tween(140)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 42.dp)
                ) {
                    LensDirtyWarningPill(onDismiss = { viewModel.dismissLensDirtyWarning() })
                }

                // Self-Timer Big Countdown Overlay
                if (state.countdownSec > 0) {
                    Text(
                        text = "${state.countdownSec}",
                        color = IosYellow,
                        fontSize = 84.sp,
                        fontWeight = FontWeight.Bold,
                        style = TabularNumStyle,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }

                // Phase 5B Two-Stage Capture Status Banner
                val stageTopDp = when {
                    !state.controls.wbAuto && state.mode.isVideo && videoColorStripOpen -> 192.dp
                    !state.controls.wbAuto -> 122.dp
                    state.mode.isVideo && videoColorStripOpen -> 114.dp
                    else -> 12.dp
                }
                CaptureStageBanner(
                    stage = state.telemetry.captureStage,
                    collected = state.telemetry.captureFramesCollected,
                    target = state.telemetry.captureFramesTarget,
                    fastUi = state.controls.lightFastUiEnabled,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = stageTopDp)
                )

                // Error / Warning / Optional Debug Toast Pill
                val toastTopDp = when {
                    state.telemetry.captureStage != CaptureStage.IDLE -> stageTopDp + 48.dp
                    !state.controls.wbAuto && state.mode.isVideo && videoColorStripOpen -> 192.dp
                    !state.controls.wbAuto -> 122.dp
                    state.mode.isVideo && videoColorStripOpen -> 114.dp
                    else -> 44.dp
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
                            color = if (state.controls.lightFastUiEnabled) Color(0xEE141418) else GlassDark,
                            shape = RoundedCornerShape(18.dp),
                            border = BorderStroke(0.7.dp, IosYellow.copy(alpha = 0.55f))
                        ) {
                            Text(
                                text = msg,
                                color = TextMain,
                                fontSize = 11.sp,
                                maxLines = 2,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                // Bottom Viewfinder Floating Stack (hidden smoothly while a floating drawer is open!)
                androidx.compose.animation.AnimatedVisibility(
                    visible = !sheetOpen,
                    enter = fadeIn(tween(150)),
                    exit = fadeOut(tween(100)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 10.dp, start = 12.dp, end = 12.dp)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        AnimatedVisibility(
                            visible = state.activeSceneSuggestion != null &&
                                !state.isRecording &&
                                state.controls.autoFocus &&
                                state.telemetry.captureStage == CaptureStage.IDLE,
                            enter = fadeIn(tween(180)) + slideInVertically { it / 2 },
                            exit = fadeOut(tween(120))
                        ) {
                            state.activeSceneSuggestion?.let { sug ->
                                AiSceneAdvisorPill(
                                    suggestion = sug,
                                    fastUi = state.controls.lightFastUiEnabled,
                                    onApply = { viewModel.applySceneSuggestion() },
                                    onDismiss = { viewModel.dismissSceneSuggestion() },
                                )
                            }
                        }

                        AnimatedVisibility(
                            visible = state.mode == CameraMode.PORTRAIT && !state.isRecording && state.controls.autoFocus,
                            enter = fadeIn(tween(160)),
                            exit = fadeOut(tween(120))
                        ) {
                            PortraitNativeControlBar(
                                engine = state.controls.portraitEngine,
                                apertureF = state.controls.portraitApertureF,
                                bokehShape = state.controls.portraitBokehShape,
                                lighting = state.controls.portraitLighting,
                                skinSmooth = state.controls.skinSmoothLevel,
                                nativeFeatures = state.nativeFeatures,
                                fastUi = state.controls.lightFastUiEnabled,
                                onSelectEngine = { viewModel.setPortraitEngine(it) },
                                onApertureChange = { viewModel.setPortraitAperture(it) },
                                onSelectShape = { viewModel.setPortraitBokehShape(it) },
                                onSelectLighting = { viewModel.setPortraitLighting(it) },
                                onSkinSmoothChange = { viewModel.setSkinSmoothLevel(it) },
                            )
                        }

                        AnimatedVisibility(
                            visible = state.mode == CameraMode.LONG_EXPOSURE && !state.isRecording,
                            enter = fadeIn(tween(160)),
                            exit = fadeOut(tween(120))
                        ) {
                            LongExposureDurationBar(
                                selected = state.controls.longExposureDuration,
                                onSelect = { viewModel.setLongExposureDuration(it) },
                            )
                        }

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
                                loupeZoom = state.mfLoupePreferredZoom,
                                loupeActive = state.mfLoupeActive,
                                onFocusChange = { viewModel.setManualFocusDistance(it) },
                                onDragStateChanged = { dragging -> viewModel.setManualFocusLoupeActive(dragging) },
                                onHapticTick = { viewModel.playDialDetent() },
                                onToggleLoupeZoom = { viewModel.toggleMfLoupePreferredZoom() },
                                onTogglePeaking = {
                                    viewModel.playUiTap()
                                    viewModel.updateGrade { it.copy(focusPeaking = !it.focusPeaking) }
                                },
                                onBackToAf = { viewModel.toggleFocusMode() }
                            )
                        }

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

                        AnimatedVisibility(
                            visible = !state.isRecording && state.controls.autoFocus && !zoomWheelOpen,
                            enter = fadeIn(tween(160)),
                            exit = fadeOut(tween(120))
                        ) {
                            FlagshipCustomPresetsStrip(
                                presets = state.customPresets,
                                activeSlot = state.activeCustomSlot,
                                enabled = !state.isRecording,
                                onRecall = { slot -> viewModel.applyCustomPreset(slot) },
                                onSaveLongPress = { slot -> viewModel.saveCurrentToCustomPreset(slot) }
                            )
                        }

                        FlagshipFocalLengthBar(
                            activeZoom = state.controls.zoomRatio,
                            isUltrawide = state.activeLens?.zoomLabel == "0.6x",
                            hasUltrawide = state.lenses.any { !it.isFront && it.zoomLabel == "0.6x" },
                            isFront = state.activeLens?.isFront == true,
                            wheelOpen = zoomWheelOpen,
                            iconRotationDeg = iconRotDeg,
                            onSelectFocalMm = { mm -> viewModel.selectFocalLength(mm) },
                            onToggleWheel = {
                                viewModel.playUiTap()
                                zoomWheelOpen = !zoomWheelOpen
                            }
                        )
                    }
                }

                // 4. Floating Translucent Liquid Glass Control Sheet (overlays bottom of stage — ZERO viewfinder shrink!)
                androidx.compose.animation.AnimatedVisibility(
                    visible = sheetOpen,
                    enter = if (state.controls.lightFastUiEnabled) fadeIn(tween(80))
                    else slideInVertically(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) { it / 2 } + fadeIn(tween(160)),
                    exit = if (state.controls.lightFastUiEnabled) fadeOut(tween(60))
                    else slideOutVertically(tween(140)) { it / 2 } + fadeOut(tween(110)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides parentLayoutDir) {
                        Surface(
                            color = if (state.controls.lightFastUiEnabled) Color(0xF0121216) else Color(0xE0141418),
                            shape = RoundedCornerShape(22.dp),
                            border = BorderStroke(0.6.dp, Color(0x2AFFFFFF)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 288.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                when (activeSheetTab) {
                                    SheetTab.FILTERS -> FiltersTabContent(
                                        state = state,
                                        selectedCategory = activeFilterCategory,
                                        onSelectCategory = { viewModel.playUiTap(); activeFilterCategory = it },
                                        onSelectPreset = { p -> viewModel.selectColorPreset(p) },
                                        onIntensityChange = { v -> viewModel.updateGrade { it.copy(presetIntensity = v) } },
                                        onVignetteChange = { v -> viewModel.updateGrade { it.copy(vignette = v) } },
                                        onGrainChange = { v -> viewModel.updateGrade { it.copy(grain = v) } },
                                        onHalationChange = { v -> viewModel.updateGrade { it.copy(halation = v) } },
                                        onSelectStylePalette = { pal -> viewModel.selectPhotographicStylePalette(pal) },
                                        onDragStyleToneColor = { t, c -> viewModel.setStyleToneColor(t, c) },
                                        onStyleWarmthChange = { w -> viewModel.updateGrade { it.copy(warmth = w) } },
                                        onResetStyle = { viewModel.resetPhotographicStyle() },
                                        onDetentTick = { viewModel.playDialDetent() },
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
                }
            }
        }

        // 3. Pure Icon-First Liquid Glass Dock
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
                val bg by animateColorAsState(if (selected) Color(0x28FFFFFF) else CardBg, label = "tabBg")
                val borderCol by animateColorAsState(if (selected) Color(0x44FFFFFF) else DividerLine, label = "tabBorder")
                val iconScale by animateFloatAsState(
                    targetValue = if (selected && !state.controls.lightFastUiEnabled) 1.12f else 1.0f,
                    animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                    label = "tabScale"
                )
                Surface(
                    color = bg,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(0.6.dp, borderCol),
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
                            tint = if (selected) IosYellow else TextMain.copy(alpha = 0.88f),
                            modifier = Modifier
                                .size(18.dp)
                                .scale(iconScale)
                                .graphicsLayer { rotationZ = iconRotDeg }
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

        // 5. Flagship Bottom Capture Deck (Fluid Swipe Mode Scroller + Gallery + Morphing Shutter + Flip)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(OledBlack)
                .padding(top = 6.dp, bottom = 14.dp, start = 22.dp, end = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Mode Scroller (explicit LTR LazyRow carousel with auto-scroll so no mode label ever clips!)
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                val modes = CameraMode.entries
                val modeListState = rememberLazyListState(
                    initialFirstVisibleItemIndex = modes.indexOf(state.mode).coerceAtLeast(0)
                )
                LaunchedEffect(state.mode) {
                    val idx = modes.indexOf(state.mode)
                    if (idx >= 0) {
                        modeListState.animateScrollToItem((idx - 1).coerceAtLeast(0))
                    }
                }
                LazyRow(
                    state = modeListState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(state.isRecording) {
                            var accum = 0f
                            var swiped = false
                            detectHorizontalDragGestures(
                                onDragStart = { accum = 0f; swiped = false },
                                onHorizontalDrag = { change, drag ->
                                    if (!state.isRecording && !swiped) {
                                        accum += drag
                                        if (abs(accum) > 48f) {
                                            change.consume()
                                            swiped = true
                                            viewModel.stepModeBySwipe(if (accum < 0f) 1 else -1)
                                        }
                                    }
                                }
                            )
                        },
                    contentPadding = PaddingValues(horizontal = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally)
                ) {
                    items(modes, key = { it.name }) { m ->
                        val selected = state.mode == m
                        val textColor by animateColorAsState(if (selected) IosYellow else TextMuted, label = "modeColor")
                        val textScale by animateFloatAsState(
                            targetValue = if (selected && !state.controls.lightFastUiEnabled) 1.07f else 0.98f,
                            animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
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
                                fontSize = 12.5.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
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
            }

            // Gallery (instant postview!) · Spring-Morphing Shutter + Hardware Queue Ring · Animated Flip
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .scale(thumbScale.value)
                        .graphicsLayer { rotationZ = iconRotDeg }
                        .clip(RoundedCornerShape(13.dp))
                        .background(CardBg)
                        .border(0.9.dp, DividerLine, RoundedCornerShape(13.dp))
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

                IosShutterButton(
                    isVideo = state.mode.isVideo,
                    isRecording = state.isRecording,
                    isProcessing = state.isProcessingPhoto,
                    queueCount = state.shotQueue.totalInFlight,
                    onClick = { viewModel.onShutterClick() },
                    onQuickBurstStart = { viewModel.startQuickBurst() },
                    onQuickBurstStop = { viewModel.stopQuickBurst() },
                )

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
                        .border(0.7.dp, DividerLine, CircleShape)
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
                            .graphicsLayer { rotationZ = iconRotDeg }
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
            VideoColorOption("Leica Auth", ColorPreset.LEICA_LOOK, false, 0xFFC49E72),
            VideoColorOption("Leica Vib", ColorPreset.LEICA_VIBRANT, false, 0xFFE63946),
            VideoColorOption("Leica BW", ColorPreset.LEICA_BW_NATURAL, false, 0xFFD8D8DC),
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
                        valueRange = 0.0f..1.0f,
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
    iconRotationDeg: Float,
    videoColorStripOpen: Boolean,
    onToggleFlash: () -> Unit,
    onToggleHdrPlus: () -> Unit,
    onToggleUltraHdr: () -> Unit,
    onToggleMotionPhoto: () -> Unit,
    onToggleVideoColorStrip: () -> Unit,
    onToggleAwb: () -> Unit,
    onToggleFocus: () -> Unit,
    onToggleZsl: () -> Unit,
    onCycleGrid: () -> Unit,
    onCycleTimer: () -> Unit,
    onTapFormat: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val rotMod = Modifier.graphicsLayer { rotationZ = iconRotationDeg }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(OledBlack)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // User-customizable scrollable quick tools strip (compact 26.dp liquid-glass pills — zero harsh borders or clipping!)
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            state.topBarTools.forEach { tool ->
                when (tool) {
                    TopBarTool.FLASH -> {
                        IosCircleIconButton(active = state.controls.flashTorch, onClick = onToggleFlash) {
                            Icon(
                                imageVector = if (state.controls.flashTorch) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                                contentDescription = "فلاش",
                                tint = if (state.controls.flashTorch) IosYellow else TextMain,
                                modifier = Modifier.size(14.dp).then(rotMod)
                            )
                        }
                    }
                    TopBarTool.HDR_OR_LOOK -> {
                        if (!state.mode.isVideo) {
                            val hdrMode = state.controls.hdrMode
                            IosTopPillButton(
                                text = hdrMode.badge,
                                active = hdrMode != HdrMode.OFF,
                                iconRotationDeg = iconRotationDeg,
                                onClick = onToggleHdrPlus
                            )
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
                            IosTopPillButton(
                                text = vcLabel,
                                active = vcHighlight,
                                iconRotationDeg = iconRotationDeg,
                                onClick = onToggleVideoColorStrip
                            )
                        }
                    }
                    TopBarTool.ULTRA_HDR -> {
                        if (!state.mode.isVideo) {
                            IosTopPillButton(
                                text = "UHDR",
                                active = state.controls.ultraHdrEnabled,
                                iconRotationDeg = iconRotationDeg,
                                onClick = onToggleUltraHdr
                            )
                        }
                    }
                    TopBarTool.MOTION_PHOTO -> {
                        if (!state.mode.isVideo) {
                            IosTopPillButton(
                                text = "LIVE",
                                active = state.controls.motionPhotoEnabled,
                                iconRotationDeg = iconRotationDeg,
                                onClick = onToggleMotionPhoto
                            )
                        }
                    }
                    TopBarTool.AWB -> {
                        val awbAuto = state.controls.wbAuto
                        IosTopPillButton(
                            text = if (awbAuto) "AWB" else "${state.controls.wbKelvin / 100 * 100}K",
                            active = awbAuto,
                            iconRotationDeg = iconRotationDeg,
                            onClick = onToggleAwb
                        )
                    }
                    TopBarTool.FOCUS -> {
                        val mf = !state.controls.autoFocus
                        IosTopPillButton(
                            text = if (mf) "MF" else "F",
                            active = mf,
                            iconRotationDeg = iconRotationDeg,
                            onClick = onToggleFocus
                        )
                    }
                    TopBarTool.ZSL -> {
                        if (!state.mode.isVideo) {
                            IosTopPillButton(
                                text = "ZSL",
                                active = state.controls.zslPreBufferEnabled,
                                iconRotationDeg = iconRotationDeg,
                                onClick = onToggleZsl
                            )
                        }
                    }
                    TopBarTool.GRID -> {
                        val gridOn = state.controls.showGrid && state.controls.gridStyle != GridStyle.OFF
                        IosCircleIconButton(active = gridOn, onClick = onCycleGrid) {
                            Icon(
                                imageVector = Icons.Rounded.GridOn,
                                contentDescription = "الشبكة",
                                tint = if (gridOn) IosYellow else TextMuted,
                                modifier = Modifier.size(13.5.dp).then(rotMod)
                            )
                        }
                    }
                    TopBarTool.TIMER -> {
                        val timerActive = state.timerMode != TimerMode.OFF
                        Surface(
                            color = if (timerActive) Color(0x2AFFFFFF) else Color(0x14FFFFFF),
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(0.5.dp, if (timerActive) Color(0x28FFFFFF) else Color(0x16FFFFFF)),
                            modifier = Modifier
                                .height(26.dp)
                                .clickable(enabled = !state.isRecording, onClick = onCycleTimer)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Timer,
                                    contentDescription = "مؤقت",
                                    tint = if (timerActive) IosYellow else TextMuted,
                                    modifier = Modifier.size(13.dp).then(rotMod)
                                )
                                if (timerActive) {
                                    Text(
                                        text = state.timerMode.label,
                                        color = IosYellow,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        style = TabularNumStyle,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Live Format / REC Pill (compact 26.dp tabular digits — zero jitter!)
        val pillBg by animateColorAsState(if (state.isRecording) IosRed else Color(0x18FFFFFF), label = "pillBg")
        Surface(
            color = pillBg,
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(0.5.dp, if (state.isRecording) IosRed else Color(0x20FFFFFF)),
            modifier = Modifier
                .height(26.dp)
                .clickable(enabled = !state.isRecording, onClick = onTapFormat)
        ) {
            val isMultiFrameRaw = state.mode == CameraMode.NIGHT_MFNR ||
                state.photoFormat == PhotoCaptureFormat.XYDRI_SUPER_RES ||
                state.photoFormat == PhotoCaptureFormat.XYDRI_RAW_HDR ||
                state.photoFormat == PhotoCaptureFormat.RAW_PLUS_JPEG
            val text = when {
                state.isRecording -> "● ${FormatUtils.formatTimecode(state.recordingSec)}"
                state.mode.isVideo -> "${state.videoQuality.badge}·${state.videoFps.fps}"
                state.mode == CameraMode.LONG_EXPOSURE -> "LE·${state.controls.longExposureDuration.label}"
                state.photoFormat == PhotoCaptureFormat.PURE_ZERO -> "ZERO"
                isMultiFrameRaw -> "${state.photoFormat.badge}·${state.controls.rawBurstFrames}F"
                else -> state.photoFormat.badge
            }
            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 7.5.dp)) {
                Text(
                    text = text,
                    color = TextMain,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    style = TabularNumStyle,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        // Settings button (always pinned!)
        IosCircleIconButton(active = false, onClick = onOpenSettings) {
            Icon(
                Icons.Rounded.Settings,
                contentDescription = "إعدادات",
                tint = TextMain,
                modifier = Modifier.size(14.dp).then(rotMod)
            )
        }
    }
}

@Composable
private fun IosTopPillButton(
    text: String,
    active: Boolean,
    iconRotationDeg: Float,
    onClick: () -> Unit,
) {
    val bg by animateColorAsState(if (active) Color(0x2AFFFFFF) else Color(0x14FFFFFF), label = "tpBg")
    val border by animateColorAsState(if (active) Color(0x28FFFFFF) else Color(0x16FFFFFF), label = "tpBrd")
    Surface(
        color = bg,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(0.5.dp, border),
        modifier = Modifier
            .height(26.dp)
            .clickable(onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 7.dp)
        ) {
            Text(
                text = text,
                color = if (active) IosYellow else TextMuted,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                style = TabularNumStyle,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.graphicsLayer { rotationZ = iconRotationDeg }
            )
        }
    }
}

@Composable
private fun IosCircleIconButton(
    active: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val bg by animateColorAsState(if (active) Color(0x2AFFFFFF) else Color(0x14FFFFFF), label = "icoBg")
    val border by animateColorAsState(if (active) Color(0x28FFFFFF) else Color(0x16FFFFFF), label = "icoBorder")
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(bg)
            .border(0.5.dp, border, CircleShape)
            .clickable(onClick = onClick)
    ) {
        content()
    }
}

@Composable
private fun IosQuickAwbBar(
    kelvin: Int,
    tint: Float,
    onKelvinChange: (Int) -> Unit,
    onTintChange: (Float) -> Unit,
    onReEnableAwb: () -> Unit,
) {
    Surface(
        color = GlassDark,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(0.7.dp, DividerLine),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "${kelvin}K",
                    color = IosYellow,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    style = TabularNumStyle,
                    modifier = Modifier.width(46.dp)
                )
                Box(
                    modifier = Modifier.weight(1f).height(26.dp),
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
            // Green <-> Magenta Tint fine balance bar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val tintPct = (tint * 100f).roundToInt()
                Text(
                    text = "T ${if (tintPct > 0) "+" else ""}$tintPct",
                    color = if (abs(tintPct) > 2) IosYellow else TextMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    style = TabularNumStyle,
                    modifier = Modifier.width(46.dp)
                )
                Box(
                    modifier = Modifier.weight(1f).height(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.5.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(
                                Brush.horizontalGradient(
                                    listOf(Color(0xFF34C759), Color(0xFFFFFFFF), Color(0xFFFF2D8B))
                                )
                            )
                    )
                    Slider(
                        value = tint.coerceIn(-1f, 1f),
                        onValueChange = onTintChange,
                        valueRange = -1f..1f,
                        colors = SliderDefaults.colors(
                            thumbColor = IosYellow,
                            activeTrackColor = Color.Transparent,
                            inactiveTrackColor = Color.Transparent
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                CleanChip("0", abs(tint) < 0.03f) { onTintChange(0f) }
            }
        }
    }
}

@Composable
private fun IosQuickFocusDepthBar(
    focusDistance: Float,
    maxFocus: Float,
    peakingEnabled: Boolean,
    loupeZoom: Float,
    loupeActive: Boolean,
    onFocusChange: (Float) -> Unit,
    onDragStateChanged: (Boolean) -> Unit,
    onHapticTick: () -> Unit,
    onToggleLoupeZoom: () -> Unit,
    onTogglePeaking: () -> Unit,
    onBackToAf: () -> Unit,
) {
    Surface(
        color = GlassDark,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.7.dp, IosYellow.copy(alpha = if (loupeActive) 0.85f else 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (focusDistance < 0.08f) "MF · ∞" else "MF · ${"%.2f".format(focusDistance)}D",
                    color = IosYellow,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    style = TabularNumStyle
                )
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    CleanChip("${loupeZoom.roundToInt()}x Loupe", loupeActive, onClick = onToggleLoupeZoom)
                    CleanChip("Peak", peakingEnabled, onClick = onTogglePeaking)
                    CleanChip("AF", false, onClick = onBackToAf)
                }
            }
            HapticRotaryDial(
                label = "∞  ←  التركيز اليدوي  →  Macro",
                valueText = if (focusDistance < 0.08f) "∞" else "${"%.1f".format(focusDistance)}",
                normalizedValue = (focusDistance / maxFocus.coerceAtLeast(0.1f)).coerceIn(0f, 1f),
                tickCount = 45,
                onValueChange = { norm -> onFocusChange(norm * maxFocus) },
                onHapticTick = onHapticTick,
                onDragStateChanged = onDragStateChanged,
            )
        }
    }
}

@Composable
private fun IosZoomWheelSlider(
    zoom: Float,
    maxZoom: Float,
    onZoomChange: (Float) -> Unit,
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Surface(
            color = GlassDark,
            shape = RoundedCornerShape(999.dp),
            border = BorderStroke(0.7.dp, DividerLine),
            modifier = Modifier.fillMaxWidth(0.90f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("1x", color = TextMuted, fontSize = 10.sp, style = TabularNumStyle)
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
                    style = TabularNumStyle,
                    modifier = Modifier.width(38.dp)
                )
            }
        }
    }
}

@Composable
private fun IosShutterButton(
    isVideo: Boolean,
    isRecording: Boolean,
    isProcessing: Boolean = false,
    queueCount: Int = 0,
    onClick: () -> Unit,
    onQuickBurstStart: () -> Unit = {},
    onQuickBurstStop: () -> Unit = {},
) {
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnBurstStart by rememberUpdatedState(onQuickBurstStart)
    val currentOnBurstStop by rememberUpdatedState(onQuickBurstStop)
    var pressed by remember { mutableStateOf(false) }
    var quickBursting by remember { mutableStateOf(false) }

    val pressScale by animateFloatAsState(
        targetValue = if (quickBursting) 0.84f else if (pressed) 0.89f else 1.0f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMedium),
        label = "shutterScale"
    )
    val innerSize by animateDpAsState(
        targetValue = if (isRecording) 28.dp else if (isProcessing || quickBursting) 55.dp else 60.dp,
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
            quickBursting -> IosYellow
            isProcessing -> IosYellow.copy(alpha = 0.94f)
            else -> Color.White
        },
        animationSpec = tween(160),
        label = "shutterColor"
    )
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(76.dp)
            .clip(CircleShape)
            .border(
                3.5.dp,
                when {
                    quickBursting -> IosYellow
                    isProcessing -> Color.White.copy(alpha = 0.28f)
                    else -> Color.White
                },
                CircleShape
            )
            .pointerInput(isVideo, isRecording) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    if (isVideo || isRecording) {
                        val up = waitForUpOrCancellation()
                        pressed = false
                        if (up != null) currentOnClick()
                    } else {
                        try {
                            withTimeout(360L) {
                                val up = waitForUpOrCancellation()
                                pressed = false
                                if (up != null) currentOnClick()
                            }
                        } catch (_: PointerEventTimeoutCancellationException) {
                            quickBursting = true
                            currentOnBurstStart()
                            try {
                                waitForUpOrCancellation()
                            } finally {
                                quickBursting = false
                                pressed = false
                                currentOnBurstStop()
                            }
                        }
                    }
                }
            }
    ) {
        if (isProcessing) {
            ShutterLoadingArc()
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(innerSize)
                .scale(pressScale)
                .clip(RoundedCornerShape(innerCorner))
                .background(innerColor)
        ) {
            if (!isVideo && queueCount >= 2) {
                Text(
                    text = "$queueCount",
                    color = Color.Black,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                    style = TabularNumStyle
                )
            }
        }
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
private fun CleanBlackmagicBar(
    state: LumaUiState,
    onToggleRec709: () -> Unit,
) {
    val t = state.telemetry
    val remMin = FormatUtils.estimateRemainingMinutes(t.freeStorageGb, state.videoBitrate.mbps)
    val isLog = state.grade.preset.category == FilterCategory.LOG
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0A0A0C))
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = t.actualStreamSizeLabel,
                color = IosYellow,
                fontSize = 9.5.sp,
                style = TabularNumStyle,
            )
            if (isLog) {
                val recOn = state.grade.logRec709Preview
                Surface(
                    color = if (recOn) Color(0x2A30D158) else Color(0x18FFFFFF),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.clickable(onClick = onToggleRec709)
                ) {
                    Text(
                        text = if (recOn) "709" else "LOG",
                        color = if (recOn) IosGreen else TextMuted,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold,
                        style = TabularNumStyle,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
            }
            if (state.controls.audioWindFilterEnabled) {
                Surface(color = Color(0x2864D2FF), shape = RoundedCornerShape(6.dp)) {
                    Text(
                        text = "HPF",
                        color = Color(0xFF64D2FF),
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold,
                        style = TabularNumStyle,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
        }
        StereoAudioVuBar(dbLeft = t.audioDbLeft, dbRight = t.audioDbRight)
        Text(
            text = "${"%.1f".format(t.freeStorageGb)}GB · ${remMin}m",
            color = TextMuted,
            fontSize = 9.5.sp,
            style = TabularNumStyle,
        )
    }
}

@Composable
private fun StereoAudioVuBar(dbLeft: Float, dbRight: Float) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        AudioVuChannelRow(label = "L", db = dbLeft)
        AudioVuChannelRow(label = "R", db = dbRight)
    }
}

@Composable
private fun AudioVuChannelRow(label: String, db: Float) {
    val norm = ((db + 60f) / 60f).coerceIn(0f, 1f)
    Row(horizontalArrangement = Arrangement.spacedBy(1.8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = label,
            color = TextMuted,
            fontSize = 7.5.sp,
            fontWeight = FontWeight.Bold,
            style = TabularNumStyle,
            modifier = Modifier.width(9.dp)
        )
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
                    .height(4.dp)
                    .clip(RoundedCornerShape(1.5.dp))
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
    onVignetteChange: (Float) -> Unit,
    onGrainChange: (Float) -> Unit,
    onHalationChange: (Float) -> Unit,
    onSelectStylePalette: (PhotographicStylePalette) -> Unit,
    onDragStyleToneColor: (Float, Float) -> Unit,
    onStyleWarmthChange: (Float) -> Unit,
    onResetStyle: () -> Unit,
    onDetentTick: () -> Unit,
    onImportLut: () -> Unit,
    onClearLut: () -> Unit,
    onLutIntensityChange: (Float) -> Unit,
    onToggleDisplayLutOnly: (Boolean) -> Unit,
) {
    var showStylePad2D by remember { mutableStateOf(false) }
    val g = state.grade

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Sub-tab switch: Optical 33³ 3D LUT Looks vs iOS 2D Tone × Color Photographic Styles Pad
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            CleanChip(
                text = "لايكا وأفلام 3D LUT",
                selected = !showStylePad2D,
                onClick = { showStylePad2D = false }
            )
            CleanChip(
                text = "ستايل iOS (2D Pad)",
                selected = showStylePad2D,
                onClick = { showStylePad2D = true }
            )
            Spacer(Modifier.weight(1f))
            CleanChip(
                text = if (g.activeLutName != null) "LUT ✓" else "+ .cube",
                selected = g.activeLutName != null,
                onClick = onImportLut
            )
        }

        if (showStylePad2D) {
            PhotographicStylePad2D(
                selectedPalette = g.stylePalette,
                styleTone = g.styleTone,
                styleColor = g.styleColor,
                warmth = g.warmth,
                onSelectPalette = onSelectStylePalette,
                onDragToneColor = onDragStyleToneColor,
                onWarmthChange = onStyleWarmthChange,
                onReset = onResetStyle,
                onDetentTick = onDetentTick,
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterCategory.entries.forEach { cat ->
                    CleanChip(cat.labelAr, selectedCategory == cat) { onSelectCategory(cat) }
                }
            }

            val presets = ColorPreset.entries.filter { it.category == selectedCategory }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                presets.forEach { p ->
                    val sel = g.preset == p
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .width(68.dp)
                            .clickable { onSelectPreset(p) }
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Brush.linearGradient(listOf(Color(p.swatchHex1), Color(p.swatchHex2))))
                                .border(if (sel) 2.dp else 0.6.dp, if (sel) IosYellow else DividerLine, RoundedCornerShape(14.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = p.shortName,
                                color = Color.White,
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center,
                                maxLines = 1
                            )
                            if (p.assetLutPath != null) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(3.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(Color.Black.copy(alpha = 0.65f))
                                        .padding(horizontal = 3.dp, vertical = 0.5.dp)
                                ) {
                                    Text(
                                        text = "33³",
                                        color = IosYellow,
                                        fontSize = 7.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        style = TabularNumStyle
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = p.nameAr,
                            color = if (sel) IosYellow else TextMuted,
                            fontSize = 9.5.sp,
                            maxLines = 1
                        )
                    }
                }
            }

            if (g.preset != ColorPreset.NATURAL) {
                CleanSlider("قوة الفلتر", "${(g.presetIntensity * 100).roundToInt()}%", g.presetIntensity, 0f..1f, onIntensityChange)
            }
            if (g.preset != ColorPreset.NATURAL || g.vignette > 0.005f || g.grain > 0.005f || g.halation > 0.005f) {
                CleanSlider("تظليل الزوايا البصري (Vignette)", "${(g.vignette * 100).roundToInt()}%", g.vignette, 0f..1f, onVignetteChange)
                CleanSlider("تحبيب الفيلم (Grain)", "${(g.grain * 100).roundToInt()}%", g.grain, 0f..1f, onGrainChange)
                CleanSlider("هالة الإضاءة (Halation)", "${(g.halation * 100).roundToInt()}%", g.halation, 0f..1f, onHalationChange)
            }
        }

        if (g.activeLutName != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("LUT: ${g.activeLutName}", color = IosYellow, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                CleanChip("إزالة", false, onClick = onClearLut)
            }
            CleanSlider("قوة LUT", "${(g.lutIntensity * 100).roundToInt()}%", g.lutIntensity, 0f..1f, onLutIntensityChange)
            CleanSwitchRow("معاينة LUT فقط", g.displayLutOnly, onChange = onToggleDisplayLutOnly)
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
                        .clickable {
                            viewModel.playUiTap()
                            onSelectDial(d)
                        }
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(vertical = 7.dp)
                    ) {
                        Text(
                            text = d.label,
                            color = if (sel) IosYellow else TextMain,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            style = TabularNumStyle,
                        )
                        Text(
                            text = if (isAuto) "AUTO" else "MAN",
                            color = if (isAuto) TextMuted else IosYellow,
                            fontSize = 8.sp,
                            style = TabularNumStyle,
                        )
                    }
                }
            }
        }

        when (activeDial) {
            ManualDial.ISO -> {
                val minIso = (lens?.isoRange?.lower ?: 50).coerceAtLeast(25).toDouble()
                val maxIso = (lens?.isoRange?.upper ?: 6400).coerceAtMost(12800).coerceAtLeast(400).toDouble()
                CleanSwitchRow("ISO تلقائي", c.autoExposure) { v -> viewModel.setAutoExposure(v) }
                if (!c.autoExposure) {
                    val isoNorm = ((kotlin.math.ln(c.iso.toDouble().coerceIn(minIso, maxIso)) - kotlin.math.ln(minIso)) /
                        (kotlin.math.ln(maxIso) - kotlin.math.ln(minIso)).coerceAtLeast(0.01)).toFloat().coerceIn(0f, 1f)
                    HapticRotaryDial(
                        label = "ISO",
                        valueText = "ISO ${c.iso}",
                        normalizedValue = isoNorm,
                        tickCount = 40,
                        onValueChange = { norm ->
                            val rawIso = (minIso * (maxIso / minIso).pow(norm.toDouble())).roundToInt()
                            val snapped = when {
                                rawIso < 200 -> ((rawIso + 5) / 10) * 10
                                rawIso < 1000 -> ((rawIso + 25) / 50) * 50
                                else -> ((rawIso + 50) / 100) * 100
                            }.coerceIn(minIso.toInt(), maxIso.toInt())
                            viewModel.updateControls { it.copy(autoExposure = false, iso = snapped) }
                        },
                        onHapticTick = { viewModel.playDialDetent() },
                    )
                }
            }
            ManualDial.SHUTTER -> {
                val minExp = (lens?.exposureRangeNs?.lower ?: 100_000L).coerceAtLeast(50_000L).toDouble()
                val maxExp = (lens?.exposureRangeNs?.upper ?: 1_000_000_000L).coerceAtMost(2_000_000_000L).toDouble().coerceAtLeast(minExp * 2.0)
                CleanSwitchRow("شتر تلقائي", c.autoExposure) { v -> viewModel.setAutoExposure(v) }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ShutterAngle.entries.forEach { ang ->
                        CleanChip(ang.label, !c.autoExposure && c.useShutterAngle && c.shutterAngle == ang) {
                            viewModel.playUiTap()
                            viewModel.setShutterAngle(ang)
                        }
                    }
                }
                if (!c.autoExposure) {
                    val curExp = c.shutterSpeedNs.toDouble().coerceIn(minExp, maxExp)
                    val expLog = ((kotlin.math.ln(curExp) - kotlin.math.ln(minExp)) /
                        (kotlin.math.ln(maxExp) - kotlin.math.ln(minExp)).coerceAtLeast(0.01)).toFloat().coerceIn(0f, 1f)
                    HapticRotaryDial(
                        label = "سرعة الغالق (Shutter)",
                        valueText = FormatUtils.formatShutter(c.shutterSpeedNs),
                        normalizedValue = expLog,
                        tickCount = 48,
                        onValueChange = { t ->
                            val ns = (minExp * (maxExp / minExp).pow(t.toDouble())).toLong()
                                .coerceIn(minExp.toLong(), maxExp.toLong())
                            viewModel.updateControls { it.copy(autoExposure = false, useShutterAngle = false, shutterSpeedNs = ns) }
                        },
                        onHapticTick = { viewModel.playDialDetent() },
                    )
                }
            }
            ManualDial.FOCUS -> {
                val maxF = (lens?.minFocusDistance ?: 10f).coerceAtLeast(1f)
                CleanSwitchRow("AF تلقائي", c.autoFocus) { v ->
                    if (v) viewModel.setManualFocusLoupeActive(false)
                    viewModel.updateControls { it.copy(autoFocus = v) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val loupeLabel = if (state.mfLoupePreferredZoom >= 3.5f) "عدسة 4x" else "عدسة 2x"
                    CleanChip(loupeLabel, state.mfLoupeActive) {
                        viewModel.toggleMfLoupePreferredZoom()
                    }
                    CleanChip("Focus Peak", state.grade.focusPeaking) {
                        viewModel.playUiTap()
                        viewModel.updateGrade { it.copy(focusPeaking = !it.focusPeaking) }
                    }
                }
                if (!c.autoFocus) {
                    val focusNorm = (c.focusDistance / maxF).coerceIn(0f, 1f)
                    val labelDist = if (c.focusDistance < 0.08f) "∞" else "${"%.2f".format(c.focusDistance)} D"
                    HapticRotaryDial(
                        label = "التركيز اليدوي (MF · اسحب للمكبر)",
                        valueText = labelDist,
                        normalizedValue = focusNorm,
                        tickCount = 45,
                        onValueChange = { norm -> viewModel.setManualFocusDistance(norm * maxF) },
                        onHapticTick = { viewModel.playDialDetent() },
                        onDragStateChanged = { dragging -> viewModel.setManualFocusLoupeActive(dragging) },
                    )
                }
            }
            ManualDial.WB -> {
                CleanSwitchRow("AWB تلقائي", c.wbAuto) { v ->
                    if (v != c.wbAuto) viewModel.toggleAwb()
                }
                if (!c.wbAuto) {
                    val kNorm = ((c.wbKelvin - 2500f) / 6000f).coerceIn(0f, 1f)
                    HapticRotaryDial(
                        label = "حرارة اللون (Kelvin)",
                        valueText = "${c.wbKelvin}K",
                        normalizedValue = kNorm,
                        tickCount = 40,
                        accentBrush = Brush.horizontalGradient(
                            listOf(Color(0xFF4BA3FF), Color(0xFFFFFFFF), Color(0xFFFFA844))
                        ),
                        onValueChange = { norm ->
                            val k = (2500f + norm * 6000f)
                            viewModel.setWbKelvin((k / 50f).roundToInt() * 50)
                        },
                        onHapticTick = { viewModel.playDialDetent() },
                    )
                    val tintNorm = ((c.wbTint + 1f) * 0.5f).coerceIn(0f, 1f)
                    val tintTxt = when {
                        abs(c.wbTint) < 0.03f -> "0"
                        c.wbTint > 0f -> "+${(c.wbTint * 100f).roundToInt()}M"
                        else -> "${(c.wbTint * 100f).roundToInt()}G"
                    }
                    HapticRotaryDial(
                        label = "صبغة اللون (Green ↔ Magenta)",
                        valueText = tintTxt,
                        normalizedValue = tintNorm,
                        tickCount = 30,
                        accentBrush = Brush.horizontalGradient(
                            listOf(Color(0xFF34C759), Color(0xFFFFFFFF), Color(0xFFFF375F))
                        ),
                        onValueChange = { norm -> viewModel.setWbTint(norm * 2f - 1f) },
                        onHapticTick = { viewModel.playDialDetent() },
                    )
                }
            }
            ManualDial.EV -> {
                val evNorm = ((c.evCompensation + 12f) / 24f).coerceIn(0f, 1f)
                val evTxt = "${if (c.evCompensation > 0) "+" else ""}${c.evCompensation}"
                HapticRotaryDial(
                    label = "تعويض التعريض (EV)",
                    valueText = "$evTxt EV",
                    normalizedValue = evNorm,
                    tickCount = 24,
                    onValueChange = { norm ->
                        val ev = (norm * 24f - 12f).roundToInt().coerceIn(-12, 12)
                        viewModel.updateControls { it.copy(autoExposure = true, evCompensation = ev) }
                    },
                    onHapticTick = { viewModel.playDialDetent() },
                )
                if (c.evCompensation != 0) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        CleanChip("تصفير EV", false) {
                            viewModel.playUiTap()
                            viewModel.updateControls { it.copy(autoExposure = true, evCompensation = 0) }
                        }
                    }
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
            CleanSwitchRow("تثبيت إلكتروني EIS (قص ~1.2x)", state.controls.videoEisEnabled) { _ ->
                viewModel.toggleVideoEis()
            }
            CleanSwitchRow("فلتر الرياح HPF 120Hz (ستيريو VU)", state.controls.audioWindFilterEnabled) { _ ->
                viewModel.toggleAudioWindFilter()
            }
            if (state.grade.preset.category == FilterCategory.LOG) {
                CleanSwitchRow("معاينة Rec.709 (تسجيل Log خام)", state.grade.logRec709Preview) { _ ->
                    viewModel.toggleLogRec709Preview()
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
                listOf(2, 6, 12, 15, 20, 25, 32).forEach { preset ->
                    CleanChip(
                        text = if (preset == 32) "32 Max" else "$preset",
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
                .fillMaxWidth(0.93f)
                .heightIn(max = 660.dp)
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
                                text = "v15.0.0-beta1.3",
                                color = IosYellow,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                style = TabularNumStyle,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "إغلاق", tint = TextMuted)
                    }
                }

                // Phase 5C: 100% Built-in rodin Native Features Controls (Zero Bundled ML Models!)
                Surface(
                    color = CardBg,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("ميزات POCO X7 Pro الأصلية (Phase 5C Native HAL)", color = IosYellow, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        CleanSlider(
                            label = "تنعيم البشرة (وضع البورتريه فقط · Portrait Only)",
                            valueText = if (state.controls.skinSmoothLevel == 0) "OFF" else "${state.controls.skinSmoothLevel}%",
                            value = state.controls.skinSmoothLevel.toFloat(),
                            range = 0f..100f,
                            onChange = { v -> viewModel.setSkinSmoothLevel(v.roundToInt()) }
                        )
                        CleanSwitchRow("تتبع الأجسام APU (TrackingAF .dla)", state.controls.objectTrackingEnabled) { _ ->
                            viewModel.toggleObjectTracking()
                        }
                        CleanSwitchRow("تتبع العين APU (Eye Tracking)", state.controls.eyeTrackingEnabled) { _ ->
                            viewModel.toggleEyeTracking()
                        }
                        CleanSwitchRow("عزل الفيديو الأصلي (ID=4 VSDOF 4K)", state.controls.videoBokehEnabled) { _ ->
                            viewModel.toggleVideoBokeh()
                        }
                        CleanSwitchRow("تقليل ضوضاء الفيديو (MTK Video AINR)", state.controls.videoAinrEnabled) { _ ->
                            viewModel.toggleVideoAinr()
                        }
                        CleanSwitchRow("تصحيح تشوه الواسعة 0.6x (Native LDC)", state.controls.ultraWideLdcEnabled) { _ ->
                            viewModel.toggleUltraWideLdc()
                        }
                        CleanSwitchRow("أعلام Xiaomi SDK / MIVI2 (اختبار فك التجميد)", state.controls.nativeSdkUnlockFlags) { _ ->
                            viewModel.toggleNativeSdkUnlockFlags()
                        }
                    }
                }

                // Phase 5C Honest Live Verification Panel (Working vs Ignored/Blocked by ROM)
                NativeRodinFeaturesStatusCard(features = state.nativeFeatures)

                RawBurstFramesControlCard(
                    frameCount = state.controls.rawBurstFrames,
                    onFrameCountChange = { n -> viewModel.updateControls { it.copy(rawBurstFrames = n) } }
                )

                // Phase 5B Computational HDR Tiers & Smart Night Mode Selectors
                Surface(
                    color = CardBg,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("مستوى HDR (3-Tier Computational HDR)", color = IosYellow, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            HdrMode.entries.forEach { hm ->
                                CleanChip("${hm.badge} · ${hm.labelAr}", state.controls.hdrMode == hm) {
                                    viewModel.setHdrMode(hm)
                                }
                            }
                        }

                        HorizontalDivider(color = DividerLine)
                        Text("الوضع الليلي الذكي (Smart Night + Tripod 32F)", color = IosYellow, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            NightModeSetting.entries.forEach { nm ->
                                CleanChip("${nm.badge} · ${nm.labelAr}", state.controls.nightModeSetting == nm) {
                                    viewModel.setNightModeSetting(nm)
                                }
                            }
                        }
                    }
                }

                // Grid Style, Anti-banding, and Hardware Volume Key Mapping
                Surface(
                    color = CardBg,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("شبكة التكوين (Grid)", color = IosYellow, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            GridStyle.entries.forEach { g ->
                                CleanChip("${g.badge} ${g.labelAr}", state.controls.gridStyle == g) {
                                    viewModel.setGridStyle(g)
                                }
                            }
                        }

                        HorizontalDivider(color = DividerLine)
                        Text("مقاومة الوميض (Anti-banding)", color = IosYellow, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            AntibandingMode.entries.forEach { ab ->
                                CleanChip(ab.labelAr, state.controls.antibanding == ab) {
                                    viewModel.setAntibanding(ab)
                                }
                            }
                        }

                        HorizontalDivider(color = DividerLine)
                        Text("وظيفة أزرار الصوت (Volume Keys)", color = IosYellow, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            VolumeKeyAction.entries.forEach { act ->
                                CleanChip(act.labelAr, state.controls.volumeKeyAction == act) {
                                    viewModel.setVolumeKeyAction(act)
                                }
                            }
                        }
                    }
                }

                // Core Camera & Phase 5B Computational Switches
                Surface(
                    color = CardBg,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        CleanSwitchRow("Ultra HDR (ISO 21496-1 / JPEG_R Gainmap)", state.controls.ultraHdrEnabled) { _ ->
                            viewModel.toggleUltraHdr()
                        }
                        CleanSwitchRow("دمج DNG متعدد الإطارات (16-bit Merged DNG)", state.controls.mergedMultiFrameDng) { _ ->
                            viewModel.toggleMergedMultiFrameDng()
                        }
                        CleanSwitchRow("قياس إضاءة الوجه وحماية البشرة (Face AE)", state.controls.faceAwareMetering) { _ ->
                            viewModel.toggleFaceAwareMetering()
                        }
                        CleanSwitchRow("صورة متحركة (Motion Photo V2)", state.controls.motionPhotoEnabled) { _ ->
                            viewModel.toggleMotionPhoto()
                        }
                        CleanSwitchRow("مستشار المشهد الذكي (اقتراح بضغطة واحدة)", state.controls.aiSceneAdvisorEnabled) { _ ->
                            viewModel.toggleAiSceneAdvisor()
                        }
                        CleanSwitchRow("ألوان فيديو طبيعية افتراضياً (Natural)", state.grade.videoNaturalProfile) { v ->
                            viewModel.updateGrade { it.copy(videoNaturalProfile = v) }
                        }
                        CleanSwitchRow("واجهة Pro السريعة (أداء وبطارية)", state.controls.lightFastUiEnabled) { _ ->
                            viewModel.toggleLightFastUi()
                        }
                        CleanSwitchRow("عرض خارج الإطار (View Outside Frame)", state.controls.viewOutsideFrame) { v ->
                            viewModel.updateControls { it.copy(viewOutsideFrame = v) }
                        }
                        CleanSwitchRow("ZSL استباقي 20fps (التقاط فوري)", state.controls.zslPreBufferEnabled) { _ ->
                            viewModel.toggleZslPreBuffer()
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
                        CleanSwitchRow("ميزان الأفق (Dual-Axis Leveler)", state.controls.showLevel) { v ->
                            viewModel.updateControls { it.copy(showLevel = v) }
                        }
                        CleanSwitchRow("إطار الكاميرا المائي (Leica/Hasselblad Frame)", state.controls.cameraFrameEnabled) { _ ->
                            viewModel.toggleCameraFrame()
                        }
                        if (state.controls.cameraFrameEnabled) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(bottom = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf(
                                    "POCO X7 Pro · LumaPro",
                                    "LEICA OPTICS · RODIN",
                                    "Shot on LumaPro",
                                ).forEach { sig ->
                                    CleanChip(sig, state.controls.cameraFrameSignature == sig) {
                                        viewModel.setCameraFrameSignature(sig)
                                    }
                                }
                            }
                        }
                        CleanSwitchRow("إشعارات تشخيصية تفصيلية (Debug Toasts)", state.controls.showDebugTelemetry) { v ->
                            viewModel.updateControls { it.copy(showDebugTelemetry = v) }
                        }
                        CleanSwitchRow("أولوية الروت للفيديو", state.autoRootBoostOnRec) { v ->
                            viewModel.setAutoRootBoostOnRec(v)
                        }
                    }
                }

                // Customizable Top Toolbar
                CustomizeTopBarSettingsCard(
                    activeTools = state.topBarTools,
                    onToggleTool = { viewModel.toggleTopBarTool(it) },
                    onMoveTool = { tool, delta -> viewModel.moveTopBarTool(tool, delta) },
                    onReset = { viewModel.resetTopBarTools() },
                )

                // iPhone-style Preserve Settings
                PreserveSettingsCard(
                    config = state.preserveConfig,
                    onUpdate = { transform -> viewModel.updatePreserveConfig(transform) },
                )

                // Phase 5B Live HAL & Vulkan 1.3 Q1/2 Diagnostics
                Surface(
                    color = CardBg,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (state.rootStatus.rootGranted) {
                                "Phase 5C · Vulkan 1.3 Q1/2 + Native rodin Probe · Root: ${state.rootStatus.suManager} ✓"
                            } else {
                                "Phase 5C · Vulkan 1.3 Q1/2 + Native rodin Probe"
                            },
                            color = if (state.rootStatus.rootGranted) IosGreen else IosYellow,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = state.halSummary,
                            color = TextMain,
                            fontSize = 10.sp,
                            style = TabularNumStyle,
                        )
                        Text(
                            text = state.nativeVulkanSummary,
                            color = IosGreen,
                            fontSize = 10.sp,
                            style = TabularNumStyle,
                        )
                        Text(
                            text = state.vulkanEngineSummary,
                            color = if (state.vulkanEngineSummary.contains("READY")) IosGreen else IosYellow,
                            fontSize = 10.sp,
                            style = TabularNumStyle,
                        )
                        Text(
                            text = "Hist=${state.telemetry.histogramSource} · Thermal=${state.telemetry.thermalStatus} · Faces=${state.telemetry.detectedFaceCount} · Tripod=${if (state.telemetry.isTripodStable) "YES" else "NO"}",
                            color = Color(0xFF9AC8FF),
                            fontSize = 10.sp,
                            style = TabularNumStyle,
                        )
                        Text(
                            text = "ZSL=${state.telemetry.zslBufferedFrames}F · Night=${state.controls.nightModeSetting.badge} · HDR=${state.controls.hdrMode.badge} · UHDR=${if (state.controls.ultraHdrEnabled) "ON" else "OFF"}",
                            color = Color(0xFFB5E3B8),
                            fontSize = 10.sp,
                            style = TabularNumStyle,
                        )
                        if (state.telemetry.vendorProbeLiveSummary.isNotBlank()) {
                            Text(
                                text = "Live Vendor Keys: ${state.telemetry.vendorProbeLiveSummary}",
                                color = IosYellow.copy(alpha = 0.92f),
                                fontSize = 9.5.sp,
                                style = TabularNumStyle,
                            )
                        }
                        Text(
                            text = "Pipeline: 34-Slot AHB Ring + Big-Core NEON IC-LK -> Eff-Core IO & Vulkan 1.3 Q1/2 (v14.0.1 Still Baseline)",
                            color = TextMuted,
                            fontSize = 9.5.sp,
                            style = TabularNumStyle,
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
                                style = TabularNumStyle,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CleanHistogramWidget(
    bins: FloatArray,
    clip: Float,
    sourceLabel: String = "PBO",
    modifier: Modifier = Modifier,
) {
    Surface(
        color = GlassPill,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(0.6.dp, if (clip > 6f) IosRed else DividerLine),
        modifier = modifier.width(102.dp)
    ) {
        Box(modifier = Modifier.fillMaxWidth().padding(5.dp).height(28.dp)) {
            Canvas(modifier = Modifier.fillMaxSize()) {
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
            Text(
                text = sourceLabel,
                color = if (sourceLabel == "ISP-HW") IosGreen else TextMuted.copy(alpha = 0.85f),
                fontSize = 7.5.sp,
                fontWeight = FontWeight.Bold,
                style = TabularNumStyle,
                modifier = Modifier.align(Alignment.TopEnd)
            )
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
