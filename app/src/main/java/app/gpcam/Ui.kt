package app.gpcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.OrientationEventListener
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.compose.CameraXViewfinder
import androidx.camera.core.SurfaceRequest
import androidx.camera.viewfinder.compose.MutableCoordinateTransformer
import androidx.camera.viewfinder.core.ImplementationMode
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The modes, Pixel Camera's order. Video is the engine's video switch, More is not built yet. */
internal val MainModes = listOf("Night", "Portrait", "Photo", "Video", "More")
internal const val M_NIGHT = 0
internal const val M_PORTRAIT = 1
internal const val M_PHOTO = 2
internal const val M_VIDEO = 3
internal const val M_MORE = 4

/** Pixel Camera's video kinds; each one shows only when this camera can record it. */
internal val VideoModes = listOf("Pan", "Portrait", "Video", "Slow motion", "Time lapse")
internal const val VIDEO_PAN = 0
internal const val VIDEO_PORTRAIT = 1
internal const val VIDEO_MODE = 2
internal const val VIDEO_SLOW = 3
internal const val VIDEO_TIMELAPSE = 4

/** Portrait video: the zoom control picks the blur strength instead of a lens. */
internal val BlurLevels = listOf(10f, 25f, 50f, 75f, 100f)

/** One line on what the camera will do with the next shot or recording. */
internal fun statusText(s: CamState, ring: Int, timer: Int): String {
    if (s.video) {
        return when {
            s.timeLapse -> "Time lapse · ${s.tlSpeed}× faster"
            s.pan -> "Pan · ½ speed"
            s.videoBokeh -> "Portrait · blur ${s.zoom.roundToInt()}"
            s.videoPortrait -> "Portrait"
            s.slowMo -> if (s.videoInfo.isNotEmpty()) "Slow motion · ${s.videoInfo}" else "Slow motion"
            else -> s.videoInfo.ifEmpty { "Video" }
        }
    }
    val parts =
        mutableListOf(
            when {
                s.ownRaw && s.night -> "Night · $ring frames"
                s.ownRaw -> "HDR+ · $ring frames"
                s.night -> "Night"
                s.portrait -> "Portrait"
                s.macro -> "Macro"
                s.ultraHdr -> "Ultra HDR"
                else -> "Photo"
            }
        )
    if (s.ultraHdr && !s.ownRaw && parts[0] != "Ultra HDR") parts += "Ultra HDR"
    if (timer > 0) parts += "$timer s"
    if (s.profile != 0) parts += Profiles.getOrNull(s.profile)?.name ?: ""
    return parts.filter { it.isNotEmpty() }.joinToString(" · ")
}

/** Where the viewfinder and the rows around it sit; neonGeo works it out for the screen it gets. */
internal data class Geo(
    val vfLeft: Dp,
    val vfTop: Dp,
    val vfW: Dp,
    val vfH: Dp,
    val shutterTop: Dp,
    val modesTop: Dp,
    val dialTop: Dp,
    val toggleTop: Dp,
) {
    val vfBottom
        get() = vfTop + vfH
}

/** What the screen shows and what its controls do. Built on every recomposition of the camera screen. */
internal class Cam(
    val engine: CameraEngine,
    val state: CamState,
    val prefs: UiPrefs,
    val rot: Float,
    val request: SurfaceRequest?,
    val trackBox: TrackBox?,
    val transformer: MutableCoordinateTransformer,
    val flash: Animatable<Float, AnimationVector1D>,
    val mainIds: List<Int>,
    val videoIds: List<Int>,
    val photoMode: Int,
    val vmode: Int,
    val countdown: Int,
    val toast: String,
    val focusAt: Offset?,
    val waitFrac: Float,
    val flipTurns: Float,
    val audio: Boolean,
    val haptic: (Int) -> Unit,
    val selectMain: (Int) -> Unit,
    val selectVideo: (Int) -> Unit,
    val shoot: () -> Unit,
    val flip: () -> Unit,
    val openLast: () -> Unit,
    val setFocus: (Offset) -> Unit,
    val onVfRect: (Rect) -> Unit,
    val onThumbRect: (Rect) -> Unit,
    val openSettings: () -> Unit,
) {
    val video
        get() = state.video

    /** CameraX runs everything except our own RAW bursts (front camera, own Night, back Photo at 1x). */
    val camx
        get() = !state.ownRaw

    /** Our RAW burst at 1x on the back hands the camera to CameraX when the zoom leaves 1x (CameraEngine.setZoom). */
    val canZoom
        get() = camx || state.photoIsp

    /** Portrait video: the zoom control sets the blur. */
    val blur
        get() = state.video && state.videoBokeh

    val ring
        get() = engine.front.ringSize

    val zoom
        get() = if (canZoom) state.zoom else 1f

    fun tick() = haptic(HapticFeedbackConstants.CLOCK_TICK)

    /** Lenses (or blur strengths), always at least one: the zoom control never disappears. */
    fun stops(): List<Float> =
        when {
            blur -> BlurLevels
            camx ->
                state.lensStops
                    .filter { it >= state.zoomMin - 0.05f && it <= state.zoomMax + 0.01f }
                    .ifEmpty { listOf(1f) }
            else -> state.lensStops.ifEmpty { listOf(1f) }
        }

    /** How far the zoom control may go; a camera that cannot zoom right now gets 1..1. */
    fun range(stops: List<Float>): ClosedFloatingPointRange<Float> =
        when {
            blur -> BlurLevels.first()..BlurLevels.last()
            camx -> state.zoomMin..state.zoomMax
            canZoom -> stops.first()..stops.last()
            else -> 1f..1f
        }
}

/**
 * The camera screen. [startVideo]: opened for video. [capture]: another app asked for one photo or video; the first one
 * saved goes to [onCaptured].
 */
@Composable
internal fun CameraScreen(
    engine: CameraEngine = viewModel(),
    startVideo: Boolean = false,
    capture: CaptureRequest? = null,
    onCaptured: (android.net.Uri) -> Unit = {},
) {
    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val state by engine.state.collectAsStateWithLifecycle()
    val request by engine.surfaceRequest.collectAsStateWithLifecycle()
    val trackBox by engine.track.collectAsStateWithLifecycle()
    val prefs = remember(context) { UiPrefs(context.applicationContext) }
    val rot = rememberIconRotation()

    var photoMode by rememberSaveable { mutableIntStateOf(M_PHOTO) }
    var vmode by rememberSaveable { mutableIntStateOf(VIDEO_MODE) }
    var showSettings by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf("") }
    var countdown by remember { mutableIntStateOf(0) }
    var timerJob by remember { mutableStateOf<Job?>(null) }
    var focusAt by remember { mutableStateOf<Offset?>(null) }
    var vfRect by remember { mutableStateOf(Rect.Zero) }
    var thumbRect by remember { mutableStateOf(Rect.Zero) }
    var flipTurns by remember { mutableFloatStateOf(0f) }
    val flash = remember { Animatable(0f) }
    val fly = remember { Animatable(1f) }
    val transformer = remember { MutableCoordinateTransformer() }

    fun haptic(kind: Int) {
        if (prefs.haptics) view.performHapticFeedback(kind)
    }

    fun tick() = haptic(HapticFeedbackConstants.CLOCK_TICK)

    val camx = !state.ownRaw
    // Modes this camera really has (Night needs the phone's own Night or a RAW camera).
    val mainIds =
        remember(state.canNight, state.canPortrait) {
            MainModes.indices.filter { (it != M_NIGHT || state.canNight) && (it != M_PORTRAIT || state.canPortrait) }
        }
    LaunchedEffect(mainIds) { if (photoMode !in mainIds) photoMode = M_PHOTO }
    val videoIds =
        remember(state.canVideoPortrait, state.canSlowMo, state.canPan) {
            VideoModes.indices.filter {
                when (it) {
                    VIDEO_PORTRAIT -> state.canVideoPortrait
                    VIDEO_SLOW -> state.canSlowMo
                    VIDEO_PAN -> state.canPan
                    else -> true
                }
            }
        }
    LaunchedEffect(videoIds) { if (vmode !in videoIds && !state.recording) vmode = VIDEO_MODE }

    var audioGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val audioLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { audioGranted = it }
    LaunchedEffect(
        state.back,
        state.portrait,
        state.night,
        state.video,
        state.videoPortrait,
        state.slowMo,
        state.timeLapse,
        state.pan,
        state.videoRev,
    ) {
        engine.bind(owner)
    }
    DisposableEffect(owner, state.ownRaw) {
        val obs = LifecycleEventObserver { _, e ->
            if (!camx)
                when (e) {
                    Lifecycle.Event.ON_PAUSE -> engine.front.pause()
                    Lifecycle.Event.ON_RESUME -> engine.front.resume()
                    else -> {}
                }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    LaunchedEffect(state.message) {
        if (state.message.isNotEmpty()) {
            toast = state.message
            delay(2500)
            if (toast == state.message) toast = ""
        }
    }
    LaunchedEffect(toast) {
        if (toast.isNotEmpty() && toast != state.message) {
            delay(2000)
            toast = ""
        }
    }
    // One flight per shot: the postview and the finished photo replace the thumbnail later without a
    // second and third image flying over the viewfinder while the next shot is framed (2026-12-15).
    var flown by remember { mutableIntStateOf(state.shots) }
    LaunchedEffect(state.thumb) {
        if (state.thumb != null && state.shots != flown) {
            flown = state.shots
            fly.snapTo(0f)
            fly.animateTo(1f, tween(420))
        }
    }
    LaunchedEffect(focusAt) {
        if (focusAt != null) {
            delay(1200)
            focusAt = null
        }
    }
    LaunchedEffect(photoMode) {
        engine.setPortrait(photoMode == M_PORTRAIT)
        engine.setNight(photoMode == M_NIGHT)
    }
    LaunchedEffect(vmode) {
        engine.setVideoPortrait(vmode == VIDEO_PORTRAIT)
        engine.setSlowMo(vmode == VIDEO_SLOW)
        engine.setTimeLapse(vmode == VIDEO_TIMELAPSE)
        engine.setPan(vmode == VIDEO_PAN)
    }
    // Slow captures fill the shutter's ring as they go.
    var now by remember { mutableLongStateOf(0L) }
    LaunchedEffect(state.wait) {
        while (state.wait != 0) {
            now = SystemClock.elapsedRealtime()
            delay(50)
        }
    }
    val waitFrac =
        when {
            state.wait == 0 -> -1f
            state.waitProgress >= 0 -> state.waitProgress / 100f
            state.waitEnd > state.waitStart ->
                ((now - state.waitStart).toFloat() / (state.waitEnd - state.waitStart)).coerceIn(0f, 1f)
            else -> -1f
        }

    fun selectMain(id: Int) {
        if (engine.state.value.recording) return
        // a capture request is for a photo or for a video: the other kind is not offered
        if (capture != null && (id == M_VIDEO) != capture.video) return
        when (id) {
            M_MORE -> {
                toast = "More modes are coming"
                return
            }
            M_VIDEO -> {
                if (!audioGranted) audioLauncher.launch(Manifest.permission.RECORD_AUDIO)
                engine.setVideo(true)
            }
            else -> {
                engine.setVideo(false)
                photoMode = id
            }
        }
        tick()
    }

    LaunchedEffect(Unit) {
        if (startVideo) {
            if (!audioGranted) audioLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            engine.setVideo(true)
        }
    }
    if (capture != null) {
        val captured by rememberUpdatedState(onCaptured)
        LaunchedEffect(engine) { captured(engine.saved.first()) }
    }

    fun selectVideo(id: Int) {
        if (engine.state.value.recording || id == vmode) return
        vmode = id
        tick()
    }

    fun shoot() {
        if (state.video) {
            haptic(HapticFeedbackConstants.CONFIRM)
            engine.toggleRecording(audioGranted)
            return
        }
        // A second press during the self-timer calls it off.
        timerJob?.let {
            if (it.isActive) {
                it.cancel()
                countdown = 0
                timerJob = null
                return
            }
        }
        timerJob = scope.launch {
            for (i in prefs.timer downTo 1) {
                countdown = i
                tick()
                delay(1000)
            }
            countdown = 0
            haptic(HapticFeedbackConstants.CONFIRM)
            engine.takePhoto()
            flash.snapTo(0.85f)
            flash.animateTo(0f, tween(260))
        }
    }

    fun flip() {
        flipTurns += 1f
        tick()
        engine.switchCamera()
    }

    fun openLast() {
        if (state.recording) return
        state.lastUri?.let { uri ->
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, context.contentResolver.getType(uri) ?: "image/jpeg")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                )
            }
        }
    }

    val c =
        Cam(
            engine,
            state,
            prefs,
            rot,
            request,
            trackBox,
            transformer,
            flash,
            mainIds,
            videoIds,
            photoMode,
            vmode,
            countdown,
            toast,
            focusAt,
            waitFrac,
            flipTurns,
            audioGranted,
            haptic = ::haptic,
            selectMain = ::selectMain,
            selectVideo = ::selectVideo,
            shoot = ::shoot,
            flip = ::flip,
            openLast = ::openLast,
            setFocus = { focusAt = it },
            onVfRect = { vfRect = it },
            onThumbRect = { thumbRect = it },
            openSettings = {
                tick()
                showSettings = true
            },
        )

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val screenW = maxWidth
        val screenH = maxHeight
        val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val g = neonGeo(screenW, screenH, statusTop, navBottom, state.video)

        NeonBackground(c, g)
        ViewfinderBox(c, Modifier.offset(g.vfLeft, g.vfTop).size(g.vfW, g.vfH)) { NeonVfOverlay(c) }
        NeonChrome(c, g, screenW, screenH, statusTop)

        // The new photo flies from the viewfinder into the thumbnail.
        val thumb = state.thumb
        if (thumb != null && fly.value < 1f && vfRect != Rect.Zero && thumbRect != Rect.Zero) {
            val p = fly.value
            // The frame itself moves and resizes, the picture is cropped into it: scaling the picture with
            // separate x and y factors (3:4 viewfinder into the thumbnail) squashed it in flight.
            val l = vfRect.left + (thumbRect.left - vfRect.left) * p
            val t = vfRect.top + (thumbRect.top - vfRect.top) * p
            val w = with(density) { (vfRect.width + (thumbRect.width - vfRect.width) * p).toDp() }
            val h = with(density) { (vfRect.height + (thumbRect.height - vfRect.height) * p).toDp() }
            Image(
                thumb.asImageBitmap(),
                null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier.offset { IntOffset(l.toInt(), t.toInt()) }
                        .width(w)
                        .height(h)
                        .graphicsLayer { alpha = 1f - 0.2f * p }
                        .clip(RoundedCornerShape((16f - p).dp)),
            )
        }
    }
    BackHandler(enabled = showSettings) { showSettings = false }
    if (showSettings) NeonSettings(c) { showSettings = false }
}

/** The live picture: pinch to zoom, tap to focus, swipe to the next or previous tab. */
@Composable
private fun ViewfinderBox(c: Cam, modifier: Modifier, overlay: @Composable BoxScope.() -> Unit) {
    val engine = c.engine
    val transformer = c.transformer
    val cam by rememberUpdatedState(c)
    val border = MaterialTheme.colorScheme.outlineVariant
    Box(
        modifier
            .clip(NeonVfShape)
            .background(Color(0xFF111111))
            .onGloballyPositioned { cam.onVfRect(it.boundsInRoot()) }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var panX = 0f
                    var moved = 0f
                    var multi = false
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.changes.none { it.pressed }) break
                        if (ev.changes.count { it.pressed } >= 2) {
                            multi = true
                            val z = ev.calculateZoom()
                            if (z != 1f) engine.setZoom(engine.state.value.zoom * z)
                        } else {
                            val p = ev.calculatePan()
                            panX += p.x
                            moved += abs(p.x) + abs(p.y)
                        }
                        ev.changes.forEach { it.consume() }
                    }
                    if (!multi) {
                        if (abs(panX) > 140f) {
                            if (!engine.state.value.recording) neonSwipe(cam, if (panX < 0) 1 else -1)
                        } else if (moved < 24f) {
                            cam.setFocus(down.position)
                            engine.tapAt(down.position.x / size.width, down.position.y / size.height)
                            if (!engine.state.value.ownRaw) {
                                val sp = with(transformer) { down.position.transform() }
                                engine.focus(sp.x, sp.y)
                            }
                        }
                    }
                }
            }
    ) {
        if (c.camx) {
            c.request?.let {
                // Embedded (TextureView) so the look can be drawn over the live picture; video keeps the SurfaceView
                // (looks are not applied to recordings, HDR video preview). Picked once per request: a request is
                // fulfilled once, so the mode must not change under it.
                val mode =
                    remember(it) { if (c.state.video) ImplementationMode.EXTERNAL else ImplementationMode.EMBEDDED }
                CameraXViewfinder(
                    surfaceRequest = it,
                    modifier = Modifier.fillMaxSize().look(if (c.state.video) 0 else c.state.profile),
                    implementationMode = mode,
                    coordinateTransformer = transformer,
                )
            }
        } else {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = engine.front.listener
                        engine.front.view = this
                    }
                },
                // our engine's digital zoom: the picture scaled about its centre, clipped by the frame
                modifier =
                    Modifier.fillMaxSize()
                        .graphicsLayer {
                            val k = c.state.ownCrop
                            scaleX = k
                            scaleY = k
                        }
                        .look(if (c.state.video) 0 else c.state.profile),
            )
        }
        if (c.prefs.grid) GridOverlay()
        c.focusAt?.let { AfBrackets(it) }
        if (!c.camx && c.focusAt == null) c.trackBox?.let { TrackFrame(it) }
        overlay()
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = c.flash.value }.background(Color.White))
        Box(Modifier.fillMaxSize().border(1.dp, border, NeonVfShape))
    }
}

@Composable
private fun GridOverlay() {
    Canvas(Modifier.fillMaxSize()) {
        val c = Color(0x55FFFFFF)
        for (i in 1..2) {
            drawLine(c, Offset(size.width * i / 3, 0f), Offset(size.width * i / 3, size.height), 1.2.dp.toPx())
            drawLine(c, Offset(0f, size.height * i / 3), Offset(size.width, size.height * i / 3), 1.2.dp.toPx())
        }
    }
}

/** Corner brackets on the tracked subject: white while following, theme colour once in focus. */
@Composable
private fun TrackFrame(t: TrackBox) {
    val accent = MaterialTheme.colorScheme.primary
    val spec = tween<Float>(120)
    val l by animateFloatAsState(t.box.left, spec, label = "l")
    val tp by animateFloatAsState(t.box.top, spec, label = "t")
    val r by animateFloatAsState(t.box.right, spec, label = "r")
    val b by animateFloatAsState(t.box.bottom, spec, label = "b")
    val color = if (t.focused) accent else Color.White.copy(alpha = 0.9f)
    Canvas(Modifier.fillMaxSize()) {
        val x1 = l * size.width
        val y1 = tp * size.height
        val x2 = r * size.width
        val y2 = b * size.height
        val arm = minOf(18.dp.toPx(), (x2 - x1) / 3, (y2 - y1) / 3)
        val sw = 2.2.dp.toPx()
        listOf(
                Triple(Offset(x1, y1), 1f, 1f),
                Triple(Offset(x2, y1), -1f, 1f),
                Triple(Offset(x1, y2), 1f, -1f),
                Triple(Offset(x2, y2), -1f, -1f),
            )
            .forEach { (p, dx, dy) ->
                drawLine(color, p, Offset(p.x + dx * arm, p.y), sw, cap = StrokeCap.Round)
                drawLine(color, p, Offset(p.x, p.y + dy * arm), sw, cap = StrokeCap.Round)
            }
    }
}

/** Icons stay upright when the phone is turned; the screen itself stays portrait. */
@Composable
private fun rememberIconRotation(): Float {
    val context = LocalContext.current
    var target by remember { mutableFloatStateOf(0f) }
    DisposableEffect(context) {
        val listener =
            object : OrientationEventListener(context) {
                override fun onOrientationChanged(o: Int) {
                    if (o == OrientationEventListener.ORIENTATION_UNKNOWN) return
                    val q = ((o + 45) / 90 % 4) * 90
                    // Only near the middle of a quarter, so the icons do not flap at 45 degrees.
                    if (abs(((o - q + 540) % 360) - 180) > 30) return
                    var delta = (-q.toFloat() - target) % 360f
                    if (delta > 180f) delta -= 360f
                    if (delta < -180f) delta += 360f
                    if (abs(delta) > 1f) target += delta
                }
            }
        if (listener.canDetectOrientation()) listener.enable()
        onDispose { listener.disable() }
    }
    val r by animateFloatAsState(target, tween(320), label = "iconRotation")
    return r
}
