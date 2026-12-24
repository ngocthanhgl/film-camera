package com.filmcamera.ui.camera

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import android.view.TextureView
import android.view.Surface
import android.graphics.SurfaceTexture
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import android.net.Uri
import android.provider.Settings
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.PI
import com.filmcamera.R
import com.filmcamera.capture.CameraViewModel
import com.filmcamera.data.Prefs
import com.filmcamera.engine.EngineMode
import com.filmcamera.domain.CameraLens
import com.filmcamera.domain.Film
import com.filmcamera.domain.FlashMode
import com.filmcamera.domain.FrameFit
import com.filmcamera.domain.GridType
import com.filmcamera.ui.AppIcon
import com.filmcamera.ui.AppIcons
import com.filmcamera.ui.Muted55
import com.filmcamera.ui.rememberReduceMotionFromSettings
import com.filmcamera.ui.theme.FilmTokens
import com.filmcamera.ui.roll.loadThumbnail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * S1 Camera — edge-to-edge clean viewfinder, all controls in the bottom dock.
 * The once-blank band above the shutter now holds lens pills, the horizontal EV
 * slider, and the settings/info buttons. Film selector is wide and centred.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraScreen(
    viewModel: CameraViewModel,
    onShutter: () -> Unit,
    onOpenRoll: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    developingCount: Int = 0,
    developProgress: Float? = null,
    thumbUri: Uri? = null,
    shutterPulse: Int = 0,
) {
    var showInfo by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = showInfo) { showInfo = false }
    val state by viewModel.uiState.collectAsState()
    val lenses by viewModel.availableLenses.collectAsState()
    val lensMm by viewModel.lensMm.collectAsState()
    val coachContext = LocalContext.current
    Prefs.init(coachContext)
    // One-time first-run coach marks (after onboarding): an animated swipe demo
    // teaching the film carousel and the EV control. Phase 1 = film, 2 = EV.
    var coachPhase by remember {
        mutableIntStateOf(if (runCatching { Prefs.cameraHintSeen }.getOrDefault(false)) 0 else 1)
    }
    fun dismissCoach() {
        if (coachPhase != 0) {
            coachPhase = 0
            runCatching { Prefs.cameraHintSeen = true }
        }
    }
    LaunchedEffect(coachPhase) {
        when (coachPhase) {
            1 -> {
                delay(3800)
                if (coachPhase == 1) coachPhase = 2
            }
            2 -> {
                delay(3800)
                dismissCoach()
            }
        }
    }
    val blinkAlpha = remember { Animatable(0f) }
    // HDR bracket toggle (post-beta.85 local): viewfinder corner button beside
    // Grid (owner: utility row too tight). Prefs-backed; accent tint when on.
    var hdrOn by remember { mutableStateOf(runCatching { Prefs.hdrBracket }.getOrDefault(false)) }
    // Auto-clear the reticle shortly after focus locks/fails (iOS-like fade-out).
    LaunchedEffect(state.focusState, state.focusPoint) {
        if (state.focusPoint != null && (state.focusState == 1 || state.focusState == 3)) {
            delay(900)
            viewModel.clearFocusIndicator()
        }
    }
    // Pulse comes from MainActivity.shoot(), so every capture path (screen shutter,
    // volume shutter key, hardware camera key) gets the same viewfinder blink.
    LaunchedEffect(shutterPulse) {
        if (shutterPulse > 0) {
            blinkAlpha.snapTo(0f)
            blinkAlpha.animateTo(1f, tween(35))
            delay(45)
            blinkAlpha.animateTo(0f, tween(170))
        }
    }

    // Returning from background/Recents can leave the session bound to a stale
    // surface (frozen viewfinder): rebuild it on resume when needed.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.onResumePreview()
    }
    // Backgrounded: release the camera (and torch) instead of holding the device.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        viewModel.onPausePreview()
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(FilmTokens.Bg)) {
        val density = LocalDensity.current
        val dockWidth = maxWidth
        val screenW = maxWidth
        val bottomPx = with(density) { FrameFit.BOTTOM_AREA_DP.dp.toPx() }
        val availHPx = with(density) { maxHeight.toPx() } - bottomPx
        val frame = FrameFit.frameSizeFullSensor(
            screenW.value * density.density, availHPx, portrait = maxWidth < maxHeight,
            sensorAspect = state.sensorAspect,
        )
        val frameW = with(density) { frame.width.toDp() }
        val frameH = with(density) { frame.height.toDp() }

        Column(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .width(frameW).height(frameH),
            ) {
                // Keyed on the frame size: rotating the phone (or a lens whose
                // sensor aspect differs) changes the viewfinder size. Resizing the
                // existing TextureView/SurfaceTexture in place left the camera
                // session on stale buffer geometry and stretched the preview after a
                // lens switch; a fresh TextureView + SurfaceTexture + session (the
                // same path as leaving to Settings and back) is always correct.
                key(frameW, frameH) {
                    AndroidView(
                        factory = { ctx ->
                            TextureView(ctx).apply {
                                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                        viewModel.setPreviewViewSize(w, h)
                                        viewModel.setPreviewSurface(Surface(st), st)
                                    }
                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                        viewModel.setPreviewViewSize(w, h)
                                    }
                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        // Identity-guarded: a stale destroy from the old
                                        // TextureView must not tear down the new surface.
                                        viewModel.onPreviewSurfaceDestroyed(st)
                                        return true
                                    }
                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                            .pointerInput(Unit) {
                                detectTapGestures { viewOffset ->
                                    val fx = viewOffset.x / size.width.coerceAtLeast(1)
                                    val fy = viewOffset.y / size.height.coerceAtLeast(1)
                                    viewModel.onFocusAt(fx, fy, 0)
                                    viewModel.focusAtDisplay(fx, fy)
                                }
                            }

                    )
                }
                GridOverlay(state.grid)
                if (!state.rawSupported) {
                    Box(
                        modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                            Text(stringResource(R.string.raw_unavailable_title), color = Color.White, style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.raw_unavailable_message),
                                color = Color.White.copy(alpha = 0.75f),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                    }
                }
                if (blinkAlpha.value > 0f) {
                    Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = blinkAlpha.value)))
                }
                // Focus reticle: fillMaxSize + fraction of box = exact tap position.
                state.focusPoint?.let { (fx, fy) ->
                    FocusReticle(xFraction = fx, yFraction = fy,
                        focused = state.focusState == 1, failed = state.focusState == 3)
                }
                // Flashlight toggle (top corner of the viewfinder). Torch stays lit while
                // on — no shutter trigger (RAW stills can't fire flash at the right time).
                GlassIconButton(
                    onClick = {
                        val next = GridType.entries[(state.grid.ordinal + 1) % GridType.entries.size]
                        viewModel.setGrid(next)
                        runCatching { Prefs.grid = next.name }
                    },
                    icon = DockIcon.GRID,
                    description = "Grid: ${state.grid.name.lowercase()}",
                    tint = if (state.grid != GridType.OFF) Color(state.film.accentArgb) else Color.White,
                    modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
                )
                // HDR bracket toggle: glass circle with HDR text (no icon),
                // beside Grid at top-end (owner placement; utility row too tight).
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 12.dp, end = 68.dp)
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1C1C1E).copy(alpha = 0.85f))
                        .border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape)
                        .clickable {
                            hdrOn = !hdrOn
                            Prefs.hdrBracket = hdrOn
                        }
                        .semantics { contentDescription = "HDR bracket merge" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "HDR",
                        color = if (hdrOn) Color(state.film.accentArgb) else Color.White,
                        fontSize = 13.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    )
                }
                GlassIconButton(
                    onClick = { viewModel.setFlashOn(state.flash != FlashMode.On) },
                    icon = DockIcon.FLASH,
                    description = if (state.flash == FlashMode.On) "Flashlight on" else "Flashlight off",
                    tint = when {
                        !state.flashAvailable -> Color.White.copy(alpha = 0.35f)
                        state.flash == FlashMode.On -> Color(state.film.accentArgb)
                        else -> Color.White
                    },
                    modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
                )
                if (coachPhase != 0) {
                    CameraCoachCard(
                        phase = coachPhase,
                        accent = Color(state.film.accentArgb),
                        reduceMotion = rememberReduceMotionFromSettings(),
                        onDismiss = { dismissCoach() },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 14.dp)
                            .padding(bottom = 14.dp),
                    )
                }
            }
            Box(modifier = Modifier.weight(1f)) {
            BottomDock(
                film = state.film,
                onFilmSelected = viewModel::onFilmSelected,
                onShutter = onShutter,
                onOpenRoll = onOpenRoll,
                onOpenSettings = onOpenSettings,
                onShowInfo = { showInfo = true },
                developingCount = developingCount,
                developProgress = developProgress,
                thumbUri = thumbUri,
                ev = state.evComp,
                onEvChanged = viewModel::onEvCompChanged,
                lenses = lenses,
                lens = state.lens,
                switching = state.isSwitching,
                capturing = state.capture == com.filmcamera.domain.CaptureState.Capturing,
                shutterEnabled = state.rawSupported && state.capture != com.filmcamera.domain.CaptureState.Capturing,
                lensMm = lensMm,
                onLensSelected = { lens ->
                    viewModel.switchLens(lens)
                },
            )
            }
        }
        if (showInfo) {
            Box(
                modifier = Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable { showInfo = false },
            ) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                        .background(Color(0xFF1C1C1E))
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() },
                        ) {}
                        .padding(bottom = with(density) { WindowInsets.navigationBars.getBottom(this).toDp() }),
                ) {
                    Box(
                        Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp, bottom = 2.dp)
                            .size(width = 36.dp, height = 4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color.White.copy(alpha = 0.3f)),
                    )
                    // Swipe through stocks here: settling on a page selects that film,
                    // so you can read the info and immediately shoot with it.
                    // beta.73: Digital Sim lists only verified stocks.
                    val infoDigitalSim = remember { Prefs.engineMode } == EngineMode.DIGITAL_SIM
                    val infoFilms = Film.visibleFilms(infoDigitalSim)
                    val infoPager = rememberPagerState(initialPage = infoFilms.indexOf(state.film).coerceAtLeast(0)) { infoFilms.size }
                    val infoHaptic = LocalHapticFeedback.current
                    LaunchedEffect(infoPager.currentPage) {
                        val f = infoFilms[infoPager.currentPage]
                        if (f != state.film) {
                            viewModel.onFilmSelected(f)
                            if (runCatching { Prefs.haptics }.getOrDefault(true)) {
                                infoHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    }
                    HorizontalPager(
                        state = infoPager,
                        modifier = Modifier.fillMaxWidth().height(340.dp),
                        flingBehavior = PagerDefaults.flingBehavior(
                            state = infoPager,
                            snapAnimationSpec = spring(dampingRatio = 1f, stiffness = 400f),
                        ),
                    ) { page ->
                        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            FilmInfoContent(infoFilms[page], infoDigitalSim)
                        }
                    }
                    Row(
                        modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        infoFilms.indices.forEach { i ->
                            Box(
                                Modifier.size(if (i == infoPager.currentPage) 7.dp else 5.dp)
                                    .clip(androidx.compose.foundation.shape.CircleShape)
                                    .background(
                                        if (i == infoPager.currentPage) Color(state.film.accentArgb)
                                        else Color.White.copy(alpha = 0.35f)
                                    ),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * First-run camera coach marks: a compact glass card over the bottom of the
 * viewfinder that demonstrates the horizontal swipe with a sliding finger.
 * Phase 1 teaches the film carousel ("Switch film"); phase 2 teaches EV
 * ("Too dark or too bright?"). Auto-advances, auto-dismisses, tap skips and
 * persists the seen flag.
 */
@Composable
private fun CameraCoachCard(
    phase: Int,
    accent: Color,
    reduceMotion: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isFilmPhase = phase == 1
    val transition = rememberInfiniteTransition(label = "coachSwipe")
    val swipe by transition.animateFloat(
        initialValue = 0.12f,
        targetValue = 0.88f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isFilmPhase) 1100 else 950,
                easing = FastOutSlowInEasing,
            ),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "coachSwipeT",
    )
    val fingerPos = if (reduceMotion) 0.5f else swipe
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xF01C1C1E))
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(24.dp))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
            ) { onDismiss() }
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .semantics {
                contentDescription = if (isFilmPhase) {
                    "Switch film. Swipe the film name left or right to change the stock. Tap to dismiss."
                } else {
                    "Too dark or too bright? Swipe EV right to brighten or left to darken. Double-tap EV to reset. Tap to dismiss."
                }
            },
    ) {
        AnimatedContent(
            targetState = phase,
            transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(150)) },
            label = "coachPhase",
        ) { p ->
            val film = p == 1
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(accent),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (film) {
                            AppIcon(AppIcons.Film, Color.Black, Modifier.size(17.dp))
                        } else {
                            Text(
                                "EV",
                                style = FilmTokens.DataTextStyle,
                                color = Color.Black,
                                fontSize = 11.sp,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = if (film) "Switch film" else "Too dark or too bright?",
                        style = FilmTokens.BodyStyle,
                        color = Color.White,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (film) {
                        "Swipe the film name left or right to change the stock."
                    } else {
                        "Swipe EV right to brighten or left to darken. Double-tap EV to reset."
                    },
                    style = FilmTokens.CaptionStyle,
                    color = Color.White.copy(alpha = 0.72f),
                    maxLines = 2,
                )
                Spacer(Modifier.height(6.dp))
                BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(46.dp)) {
                    val trackW = maxWidth * 0.78f
                    val trackStart = maxWidth * 0.11f
                    AppIcon(AppIcons.Back, Muted55, Modifier.align(Alignment.CenterStart).size(14.dp))
                    AppIcon(AppIcons.ChevronRight, Muted55, Modifier.align(Alignment.CenterEnd).size(14.dp))
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .offset(x = trackStart)
                            .width(trackW)
                            .height(4.dp)
                            .background(Color(0xFF39393D), RoundedCornerShape(50)),
                    )
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .offset(x = trackStart + trackW * fingerPos - 22.dp)
                            .size(44.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .shadow(3.dp, CircleShape)
                                .background(Color.White, CircleShape)
                                .border(0.5.dp, Color.Black.copy(alpha = 0.06f), CircleShape),
                        )
                    }
                }
                Text(
                    text = "Tap to dismiss",
                    style = FilmTokens.CaptionStyle,
                    color = Muted55,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}

@Composable
private fun BottomDock(
    film: Film,
    onFilmSelected: (Film) -> Unit,
    onShutter: () -> Unit,
    onOpenRoll: () -> Unit,
    onOpenSettings: () -> Unit,
    onShowInfo: () -> Unit,
    developingCount: Int,
    developProgress: Float?,
    thumbUri: Uri?,
    ev: Float,
    onEvChanged: (Float) -> Unit,
    lenses: Set<CameraLens>,
    lens: CameraLens,
    switching: Boolean,
    capturing: Boolean = false,
    shutterEnabled: Boolean = true,
    lensMm: Map<CameraLens, Int>,
    onLensSelected: (CameraLens) -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    Prefs.init(context)
    val hapticsOn = Prefs.haptics
    val reduceMotion = remember {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
    val accent = Color(film.accentArgb)
    val inactive = Color.White.copy(alpha = 0.55f)
    // Lens segments shrink gracefully on narrow/high-density screens so the
    // capsule + EV chip + settings always fit the row (never clipped).
    val screenWdp = LocalConfiguration.current.screenWidthDp.dp
    val lensCount = lenses.size.coerceAtLeast(1)
    val lensSegW = ((screenWdp - 40.dp - 56.dp - 24.dp - 8.dp - 64.dp) / lensCount)
        .coerceIn(36.dp, 52.dp)
    val evChipW = (screenWdp - 40.dp - (lensSegW * lensCount + 8.dp) - 56.dp - 24.dp)
        .coerceAtLeast(40.dp)

    // Hoisted descriptions — stringResource must not be called inside a semantics lambda.
    val shutterDesc = stringResource(R.string.shutter_take_photo)
    val infoDesc = stringResource(R.string.film_info)
    val settingsDesc = stringResource(R.string.settings_title)
    val rollDesc = stringResource(R.string.roll_title)
    val evDesc = stringResource(R.string.ev_control)
    val lensDesc = stringResource(R.string.lens_control)

    // beta.73: Digital Sim lists only verified real-film stocks (Gold/Portra).
    val digitalSim = remember { Prefs.engineMode } == EngineMode.DIGITAL_SIM
    val films = Film.visibleFilms(digitalSim)
    val pagerState = rememberPagerState(initialPage = films.indexOf(film).coerceAtLeast(0)) { films.size }

    // Sync the pager to the (possibly restored) film BEFORE the selection effect
    // below runs, so startup never clobbers the saved film with the default page.
    LaunchedEffect(film) {
        val idx = films.indexOf(film)
        if (idx >= 0 && pagerState.currentPage != idx) {
            pagerState.scrollToPage(idx)
        }
    }
    LaunchedEffect(pagerState.currentPage) {
        val selected = films[pagerState.currentPage]
        if (selected != film) {
            onFilmSelected(selected)
            if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    val navBottom = with(LocalDensity.current) { WindowInsets.navigationBars.getBottom(this).toDp() }
    val fadeMs = if (reduceMotion) 100 else 220

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .background(FilmTokens.Bg)        // pure black
            .padding(start = 20.dp, end = 20.dp) // 20dp side margins
            .padding(bottom = navBottom + 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically), // rows grouped, centered on tall screens
    ) {
        // ── Row 1: utility — EV chip | lens capsule | settings (12dp gaps, same height) ──
        Row(
            modifier = Modifier.fillMaxWidth().height(56.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            EvChip(
                value = ev,
                onValue = onEvChanged,
                onReset = { onEvChanged(0f) },
                accent = accent,
                inactive = inactive,
                hapticsOn = hapticsOn,
                description = evDesc,
                modifier = Modifier.width(evChipW),
            )
            LensCapsule(
                segWidth = lensSegW,
                lenses = lenses,
                lens = lens,
                enabled = !switching && !capturing,
                reduceMotion = reduceMotion,
                lensMm = lensMm,
                accent = accent,
                inactive = inactive,
                hapticsOn = hapticsOn,
                onLensSelected = onLensSelected,
                description = lensDesc,
            )
            GlassIconButton(
                onClick = onOpenSettings,
                icon = DockIcon.SETTINGS,
                description = settingsDesc,
                buttonSize = 56.dp,
            )
        }

        // ── Row 2: film selector — iOS-style text carousel ───────────────────
        BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(80.dp)) {
            val sidePad = ((maxWidth - 220.dp) / 2).coerceAtLeast(16.dp)
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = sidePad),
                pageSpacing = 8.dp,
                flingBehavior = PagerDefaults.flingBehavior(
                    state = pagerState,
                    snapAnimationSpec = if (reduceMotion) tween(120) else spring(dampingRatio = 1f, stiffness = 400f),
                ),
            ) { page ->
                val f = films[page]
                val offset = pagerState.currentPage - page + pagerState.currentPageOffsetFraction
                val dist = abs(offset)
                val t = (1f - dist).coerceIn(0f, 1f)
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            alpha = 0.25f + 0.75f * t
                            val sc = 0.9f + 0.2f * t
                            scaleX = sc
                            scaleY = sc
                        }
                        .clickable {
                            onFilmSelected(f)
                            scope.launch { pagerState.animateScrollToPage(page) }
                        }
                        .semantics { contentDescription = "Film ${f.displayLabel(digitalSim)}" },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = f.displayLabel(digitalSim),
                        fontFamily = FilmTokens.displayFont(),
                        color = lerp(inactive, Color(f.accentArgb), t),
                        fontSize = (17.0 + 6.0 * t).sp,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        text = "ISO ${f.iso}",
                        style = FilmTokens.DataTextStyle,
                        color = inactive.copy(alpha = t),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            // Edges fade to black.
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(20.dp)
                    .fillMaxHeight()
                    .background(Brush.horizontalGradient(listOf(FilmTokens.Bg, Color.Transparent))),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(20.dp)
                    .fillMaxHeight()
                    .background(Brush.horizontalGradient(listOf(Color.Transparent, FilmTokens.Bg))),
            )
        }

        // ── Row 3: shutter — centred, with thumbnail left and info right ─────
        Box(modifier = Modifier.fillMaxWidth().height(88.dp)) {
            Box(
                modifier = Modifier.align(Alignment.CenterStart).size(56.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                        .clickable { onOpenRoll() }
                        .semantics { contentDescription = rollDesc },
                    contentAlignment = Alignment.Center,
                ) {
                    val thumb = thumbUri?.let { loadThumbnail(it, 160, 107) }
                    if (thumb != null) {
                        androidx.compose.foundation.Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    }
                    if (developingCount > 0) {
                        CircularProgressIndicator(
                            progress = { (developProgress ?: 0f).coerceIn(0f, 1f) },
                            modifier = Modifier.size(34.dp),
                            color = accent,
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }

            var pressed by remember { mutableStateOf(false) }
            val shutterEnabledState by rememberUpdatedState(shutterEnabled)
            val discScale by animateFloatAsState(
                targetValue = if (pressed) 0.9f else 1f,
                animationSpec = if (reduceMotion) tween(100) else spring(dampingRatio = 0.7f, stiffness = 500f),
                label = "shutterPress",
            )
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(84.dp)
                    .border(3.dp, FilmTokens.Shutter, CircleShape)
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onPress = {
                                if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                                pressed = true
                                tryAwaitRelease()
                                pressed = false
                            },
                            onTap = { if (shutterEnabledState) onShutter() },
                        )
                    }
                    .semantics {
                        contentDescription = shutterDesc
                        role = Role.Button
                        if (shutterEnabledState) {
                            onClick { onShutter(); true }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .graphicsLayer { scaleX = discScale; scaleY = discScale }
                        .background(FilmTokens.Shutter, CircleShape),
                )
            }

            Box(
                modifier = Modifier.align(Alignment.CenterEnd).size(56.dp),
                contentAlignment = Alignment.Center,
            ) {
                GlassIconButton(onClick = onShowInfo, icon = DockIcon.INFO, description = infoDesc)
            }
        }
    }
}

/** Glass circular button — #1C1C1E @85%, 1dp white @12% border, thin rounded outline icon. */
enum class DockIcon { INFO, SETTINGS, FLASH, GRID, HDR_BRACKET }

/** Glass circular button — Lucide pack icon (see AppIcons in IosChrome). */
@Composable
private fun GlassIconButton(
    onClick: () -> Unit,
    icon: DockIcon,
    description: String,
    tint: Color = Color.White,
    modifier: Modifier = Modifier,
    buttonSize: androidx.compose.ui.unit.Dp = 48.dp,
) {
    Box(
        modifier = modifier
            .size(buttonSize)
            .clip(CircleShape)
            .background(Color(0xFF1C1C1E).copy(alpha = 0.85f))
            .border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        com.filmcamera.ui.AppIcon(
            resId = when (icon) {
                DockIcon.INFO -> com.filmcamera.ui.AppIcons.Info
                DockIcon.SETTINGS -> com.filmcamera.ui.AppIcons.Settings
                DockIcon.FLASH -> com.filmcamera.ui.AppIcons.Zap
                DockIcon.GRID -> com.filmcamera.ui.AppIcons.Grid
                DockIcon.HDR_BRACKET -> com.filmcamera.ui.AppIcons.Layers
            },
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}

/** One glass capsule; single outer border, sliding selected pill inset 3dp (concentric), sorted ascending.
 *  Fixed geometry: every segment is segW wide and every label is always "<mm>mm" at one
 *  size, so selecting a lens never resizes the capsule (or the flex-weighted EV chip beside it).
 *  The pill only slides between fixed segment slots — no layout chasing mid-animation. */
@Composable
private fun LensCapsule(
    segWidth: Dp = 52.dp,
    lenses: Set<CameraLens>,
    lens: CameraLens,
    enabled: Boolean = true,
    reduceMotion: Boolean = false,
    lensMm: Map<CameraLens, Int>,
    accent: Color,
    inactive: Color,
    hapticsOn: Boolean,
    onLensSelected: (CameraLens) -> Unit,
    description: String,
) {
    val haptic = LocalHapticFeedback.current
    val ordered = lenses.sortedBy { l -> lensMm[l] ?: when (l) { CameraLens.MAIN -> 23; CameraLens.ULTRA_WIDE -> 15; CameraLens.TELE -> 85 } }
    val selectedIdx = ordered.indexOf(lens).coerceAtLeast(0)
    fun mmOf(l: CameraLens): Int = lensMm[l] ?: when (l) {
        CameraLens.MAIN -> 23; CameraLens.ULTRA_WIDE -> 15; CameraLens.TELE -> 85
    }
    val segW = segWidth
    // Critically damped spring (1f) so the pill settles without overshoot oscillation.
    val pillX by animateDpAsState(
        targetValue = 4.dp + segW * selectedIdx,
        animationSpec = if (reduceMotion) tween(100) else spring(dampingRatio = 1f, stiffness = 650f),
        label = "lensPillX",
    )
    Box(
        modifier = Modifier
            .width(segW * ordered.size.coerceAtLeast(1) + 8.dp)
            .height(56.dp)
            .clip(RoundedCornerShape(50))
            .background(Color(0xFF1C1C1E).copy(alpha = 0.85f))
            .semantics { contentDescription = description },
    ) {
        // Sliding selected pill — fills its segment slot exactly; the only inset is the
        // uniform 4dp from the capsule border on every side (concentric).
        Box(
            modifier = Modifier
                .offset(x = pillX, y = 4.dp)
                .width(segW)
                .height(48.dp)
                .clip(RoundedCornerShape(50))
                .background(Color.White.copy(alpha = 0.14f)),
        )
        Row(
            modifier = Modifier.padding(horizontal = 4.dp).height(56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (ordered.isEmpty()) {
                Box(
                    modifier = Modifier.width(segW).height(56.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("—", color = inactive, fontSize = 13.sp, style = FilmTokens.DataTextStyle)
                }
            }
            ordered.forEach { l ->
                val mm = mmOf(l)
                val selected = l == lens
                Box(
                    modifier = Modifier
                        .width(segW)
                        .height(56.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable(enabled = enabled) {
                            if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onLensSelected(l)
                        }
                        .semantics {
                            contentDescription = "$mm millimeter"
                            this.selected = selected
                            role = Role.Tab
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "${mm}mm",
                        color = if (selected) accent else inactive.copy(alpha = if (enabled) 1f else 0.55f),
                        fontSize = 13.sp,
                        style = FilmTokens.DataTextStyle,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
        // Single outer border, drawn last (outermost layer) — pill is clipped inside and can never cross it.
        Box(
            modifier = Modifier
                .matchParentSize()
                .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(50)),
        )
    }
}

/**
 * EV chip — fixed size, horizontal swipe only: drag right = brighter, 24dp per 1/3 stop,
 * tick marks scroll with the finger while dragging; double-tap resets to 0.0.
 */
@Composable
private fun EvChip(
    value: Float,
    onValue: (Float) -> Unit,
    onReset: () -> Unit,
    accent: Color,
    inactive: Color,
    hapticsOn: Boolean,
    description: String,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    val density = LocalDensity.current
    var chipWidthPx by remember { mutableStateOf(1f) }
    var startX by remember { mutableStateOf(0f) }
    var startSteps by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    var dragPx by remember { mutableStateOf(0f) }

    fun announced(v: Float): String = when {
        v > 0.01f -> "Exposure compensation, plus ${"%.1f".format(v)}"
        v < -0.01f -> "Exposure compensation, minus ${"%.1f".format(-v)}"
        else -> "Exposure compensation, zero"
    }
    val chipDesc = announced(value)

    // pointerInput(Unit) below never relaunches: read the CURRENT value/onValue
    // through updated state, or the second drag of a visit uses a stale baseline
    // and EV jumps against the finger.
    val currentValue by rememberUpdatedState(value)
    val currentOnValue by rememberUpdatedState(onValue)

    fun applySteps(steps: Int) {
        val clamped = steps.coerceIn(-6, 6)
        val newValue = clamped / 3f
        val cur = currentValue
        if (newValue != cur) {
            currentOnValue(newValue)
            if (hapticsOn) {
                val crossedZero = (cur > 0f && newValue <= 0f) || (cur < 0f && newValue >= 0f)
                haptic.performHapticFeedback(
                    if (crossedZero) HapticFeedbackType.Confirm else HapticFeedbackType.TextHandleMove
                )
            }
        }
    }

    Box(
        modifier = modifier
            .height(56.dp)
            .clip(RoundedCornerShape(50))
            .background(Color(0xFF1C1C1E).copy(alpha = 0.85f))
            .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(50))
            .onSizeChanged { chipWidthPx = it.width.toFloat().coerceAtLeast(1f) }
            .onGloballyPositioned { coords ->
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    val b = coords.boundsInWindow()
                    view.systemGestureExclusionRects = listOf(
                        android.graphics.Rect(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt())
                    )
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        dragging = true
                        startX = it.x
                        dragPx = 0f
                        startSteps = kotlin.math.round(currentValue * 3).toInt()
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        dragPx = change.position.x - startX
                        val stepPx = with(density) { 10.dp.toPx() }.coerceAtLeast(1f)  // 10dp per 1/3 stop: full ±2 range in 120dp travel
                        val steps = startSteps + kotlin.math.round(dragPx / stepPx).toInt()
                        applySteps(steps)
                    },
                    onDragEnd = { dragging = false; dragPx = 0f },
                    onDragCancel = { dragging = false; dragPx = 0f },
                )
            }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { onReset() }) }
            .semantics {
                contentDescription = chipDesc
                customActions = listOf(
                    CustomAccessibilityAction("Increase exposure") {
                        applySteps(kotlin.math.round(value * 3).toInt() + 1); true
                    },
                    CustomAccessibilityAction("Decrease exposure") {
                        applySteps(kotlin.math.round(value * 3).toInt() - 1); true
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = when {
                value > 0.01f -> "EV +${"%.1f".format(value)}"
                value < -0.01f -> "EV ${"%.1f".format(value)}"
                else -> "EV 0.0"
            },
            style = FilmTokens.DataTextStyle,
            color = if (abs(value) > 0.01f) accent else inactive,
            maxLines = 1,
            softWrap = false,
        )
    }
    DisposableEffect(view) {
        onDispose {
            if (android.os.Build.VERSION.SDK_INT >= 29) view.systemGestureExclusionRects = emptyList()
        }
    }
}

/** Focus reticle — rounded corner brackets centred exactly on the tap point (iOS-style yellow when focused). */
@Composable
private fun FocusReticle(xFraction: Float, yFraction: Float, focused: Boolean, failed: Boolean) {
    val color = when {
        failed -> Color(0xFFFF453A)
        focused -> Color(0xFFFFCC00) // iOS focus yellow
        else -> Color.White
    }
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val cx = with(density) { (xFraction * maxWidth.toPx()) }
        val cy = with(density) { (yFraction * maxHeight.toPx()) }
        val boxPx = with(density) { 72.dp.toPx() }
        Canvas(
            modifier = Modifier
                .absoluteOffset(
                    x = with(density) { (cx - boxPx / 2).toDp() },
                    y = with(density) { (cy - boxPx / 2).toDp() },
                )
                .size(72.dp),
        ) {
            val sw = 2.5.dp.toPx()
            val arm = 19.dp.toPx() // corner arm length along each edge
            val r = 11.dp.toPx() // corner radius (beta.83: rounded brackets, owner pick A)
            val w = size.width; val h = size.height
            val stroke = androidx.compose.ui.graphics.drawscope.Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            // One continuous path per corner (arm -> arc -> arm): no joins to mismatch.
            val paths = listOf(
                androidx.compose.ui.graphics.Path().apply {
                    moveTo(arm, 0f); lineTo(r, 0f)
                    arcTo(androidx.compose.ui.geometry.Rect(0f, 0f, 2 * r, 2 * r), -90f, -90f, false)
                    lineTo(0f, arm)
                },
                androidx.compose.ui.graphics.Path().apply {
                    moveTo(w - arm, 0f); lineTo(w - r, 0f)
                    arcTo(androidx.compose.ui.geometry.Rect(w - 2 * r, 0f, 2 * r, 2 * r), -90f, 90f, false)
                    lineTo(w, arm)
                },
                androidx.compose.ui.graphics.Path().apply {
                    moveTo(w, h - arm); lineTo(w, h - r)
                    arcTo(androidx.compose.ui.geometry.Rect(w - 2 * r, h - 2 * r, 2 * r, 2 * r), 0f, 90f, false)
                    lineTo(w - arm, h)
                },
                androidx.compose.ui.graphics.Path().apply {
                    moveTo(0f, h - arm); lineTo(0f, h - r)
                    arcTo(androidx.compose.ui.geometry.Rect(0f, h - 2 * r, 2 * r, 2 * r), 90f, 90f, false)
                    lineTo(arm, h)
                },
            )
            paths.forEach { drawPath(it, color, style = stroke) }
            drawCircle(color, radius = 2.dp.toPx(), center = Offset(w / 2, h / 2))
        }
    }
}

/** Grid overlay — selectable rule-of-thirds, golden ratio, 4x4, crosshair. */
@Composable
private fun GridOverlay(type: GridType) {
    if (type == GridType.OFF) return
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width; val h = size.height
        val c = FilmTokens.OnSurface.copy(alpha = 0.35f)
        fun v(f: Float) = drawLine(c, Offset(w * f, 0f), Offset(w * f, h), 1.dp.toPx())
        fun hz(f: Float) = drawLine(c, Offset(0f, h * f), Offset(w, h * f), 1.dp.toPx())
        when (type) {
            GridType.THIRDS -> { v(1f/3); v(2f/3); hz(1f/3); hz(2f/3) }
            GridType.GOLDEN -> { v(0.382f); v(0.618f); hz(0.382f); hz(0.618f) }
            GridType.GRID_4X4 -> { for (i in 1..3) { v(i/4f); hz(i/4f) } }
            GridType.CROSSHAIR -> { v(0.5f); hz(0.5f) }
            GridType.OFF -> Unit
        }
    }
}

/** S2 film info sheet. */
@Composable
private fun FilmInfoContent(film: Film, digitalSim: Boolean = false) {
    val context = LocalContext.current
    val (descRes, bestRes) = when (film) {
        Film.PORTRA_400 -> R.string.film_portra_desc to R.string.film_portra_best
        Film.GOLD_200 -> R.string.film_gold_desc to R.string.film_gold_best
        Film.FUJI_C200 -> R.string.film_c200_desc to R.string.film_c200_best
        Film.CLASSIC_CHROME -> R.string.film_chrome_desc to R.string.film_chrome_best
        Film.EKTAR_100 -> R.string.film_ektar_desc to R.string.film_ektar_best
        Film.PORTRA_800 -> R.string.film_portra800_desc to R.string.film_portra800_best
        Film.PRO_400H -> R.string.film_pro400h_desc to R.string.film_pro400h_best
        Film.VELVIA_100 -> R.string.film_velvia_desc to R.string.film_velvia_best
        Film.KODACHROME_64 -> R.string.film_kodachrome_desc to R.string.film_kodachrome_best
        Film.PORTRA_160 -> R.string.film_portra160_desc to R.string.film_portra160_best
        Film.XTRA_400 -> R.string.film_xtra400_desc to R.string.film_xtra400_best
        Film.ULTRAMAX_400 -> R.string.film_ultramax400_desc to R.string.film_ultramax400_best
        Film.EKTACHROME_100 -> R.string.film_ektachrome_desc to R.string.film_ektachrome_best
        Film.VISION3_50D -> R.string.film_vision50d_desc to R.string.film_vision50d_best
        Film.VISION3_250D -> R.string.film_vision250d_desc to R.string.film_vision250d_best
        Film.VISION3_200T -> R.string.film_vision200t_desc to R.string.film_vision200t_best
        Film.VISION3_500T -> R.string.film_vision500t_desc to R.string.film_vision500t_best
        Film.VERITA_200D -> R.string.film_verita200d_desc to R.string.film_verita200d_best
        Film.BASTIBE_PROVIA -> R.string.film_chrome_desc to R.string.film_chrome_best
        Film.BASTIBE_ASTIA -> R.string.film_ektachrome_desc to R.string.film_ektachrome_best
        Film.BASTIBE_PRONEGHI -> R.string.film_portra_desc to R.string.film_portra_best
        Film.BASTIBE_PRONEGSTD -> R.string.film_portra160_desc to R.string.film_portra160_best
    }
    val glowLevel by produceState(initialValue = -1, film) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val text = context.assets.open("packs/${film.profileId}/scalars.json").bufferedReader().use { it.readText() }
                val arr = org.json.JSONObject(text).getJSONObject("halation").getJSONArray("halation_strength")
                val s0 = arr.optDouble(0, 0.05)
                when { s0 < 0.03 -> 1; s0 < 0.065 -> 2; else -> 3 }
            }
        }.getOrDefault(when (film) {
            Film.PORTRA_400, Film.EKTAR_100, Film.PORTRA_800, Film.PRO_400H,
            Film.PORTRA_160, Film.VISION3_50D, Film.VISION3_250D, Film.VISION3_200T -> 1
            Film.GOLD_200, Film.FUJI_C200, Film.XTRA_400, Film.ULTRAMAX_400 -> 3
            Film.CLASSIC_CHROME, Film.VELVIA_100, Film.KODACHROME_64,
            Film.EKTACHROME_100, Film.VISION3_500T, Film.VERITA_200D,
            Film.BASTIBE_PROVIA, Film.BASTIBE_ASTIA, Film.BASTIBE_PRONEGHI, Film.BASTIBE_PRONEGSTD -> 2
        })
    }
    val grainLevel = when (film) {
        Film.PORTRA_400, Film.EKTAR_100, Film.VELVIA_100, Film.KODACHROME_64,
        Film.PORTRA_160, Film.EKTACHROME_100, Film.VISION3_50D, Film.VISION3_250D,
        Film.VISION3_200T, Film.VERITA_200D -> 1
        else -> 2
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp)) {
        Text(film.displayLabel(digitalSim), style = MaterialTheme.typography.titleLarge.copy(fontFamily = FilmTokens.displayFont()),
            color = FilmTokens.OnSurface)
        Box(modifier = Modifier.padding(top = 4.dp).width(48.dp).height(3.dp)
            .background(Color(film.accentArgb), RoundedCornerShape(2.dp)))
        Text("ISO ${film.iso} · " + if (film.path == com.filmcamera.domain.FilmPath.POSITIVE_SCAN) "colour positive" else "colour negative",
            style = MaterialTheme.typography.bodyMedium, color = FilmTokens.OnSurfaceMuted, modifier = Modifier.padding(top = 6.dp))
        Text(stringResource(descRes), style = MaterialTheme.typography.bodyMedium, color = FilmTokens.OnSurface,
            modifier = Modifier.padding(top = 12.dp))
        Text(stringResource(bestRes), style = MaterialTheme.typography.bodyMedium, color = FilmTokens.OnSurfaceMuted,
            modifier = Modifier.padding(top = 4.dp))
        Row(modifier = Modifier.padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.glow_label), style = FilmTokens.BodyStyle, color = FilmTokens.OnSurface,
                modifier = Modifier.width(64.dp))
            // -1 = still loading: reserve the row height but draw nothing yet
            // (drawing level 1 briefly then jumping was a visible wrong-data flash).
            if (glowLevel >= 0) {
                LevelBars(glowLevel.coerceIn(1, 3), Color(film.accentArgb))
            } else {
                Box(modifier = Modifier.size(width = 36.dp, height = 14.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.grain_label), style = FilmTokens.BodyStyle, color = FilmTokens.OnSurface,
                modifier = Modifier.width(64.dp))
            LevelBars(grainLevel.coerceIn(1, 3), Color(film.accentArgb))
        }
        Text(stringResource(R.string.simulated_from_data), style = FilmTokens.CaptionStyle,
            color = FilmTokens.OnSurfaceMuted, modifier = Modifier.padding(top = 16.dp, bottom = 32.dp))
    }
}

/** Apple-style level indicator: 3 rounded segments, accent-filled (drawn, font-independent). */
@Composable
private fun LevelBars(level: Int, color: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(3) { i ->
            Box(
                modifier = Modifier
                    .width(5.dp).height(14.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (i < level) color else Color.White.copy(alpha = 0.15f)),
            )
        }
    }
}
