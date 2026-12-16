package app.gpcam

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.CenterFocusStrong
import androidx.compose.material.icons.outlined.FlashAuto
import androidx.compose.material.icons.outlined.FlashOff
import androidx.compose.material.icons.outlined.FlashOn
import androidx.compose.material.icons.outlined.FlashlightOff
import androidx.compose.material.icons.outlined.FlashlightOn
import androidx.compose.material.icons.outlined.GridOff
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.TimerOff
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow as TextGlow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal val NeonVfShape = RoundedCornerShape(16.dp)
private val Pill = RoundedCornerShape(50)
private val Mono = FontFamily.Monospace
private val Red = Color(0xFFFF5D5D)
private val Dark = Color(0x99080B0D)

/** LOSP site colours (black, thin lines, glow), taken from the theme so they follow the phone's theme colour. */
@Immutable
internal class NeonColors(
    val p: Color,
    val onP: Color,
    val glow: Color,
    val glow2: Color,
    val tint: Color,
    val tintB: Color,
    val bg: Color,
    val card: Color,
    val line: Color,
    val line2: Color,
    val ink: Color,
    val mut: Color,
)

@Composable
internal fun neonColors(): NeonColors {
    val cs = MaterialTheme.colorScheme
    return remember(cs) {
        NeonColors(
            p = cs.primary,
            onP = cs.onPrimary,
            glow = cs.primary.copy(alpha = 0.42f),
            glow2 = cs.primary.copy(alpha = 0.15f),
            tint = cs.primary.copy(alpha = 0.10f),
            tintB = cs.primary.copy(alpha = 0.32f),
            bg = cs.surfaceContainerLowest,
            card = cs.surfaceContainerLow,
            line = cs.outlineVariant.copy(alpha = 0.55f),
            line2 = cs.outlineVariant,
            ink = cs.onSurface,
            mut = cs.onSurfaceVariant,
        )
    }
}

/**
 * Neon layout, from the bottom up: Photo/Video switch, shutter row, mode tabs, the zoom ruler, then a 3:4 frame filling
 * what is left under the top bar. Video: a 9:16 frame from the top with the ruler and the kinds of video floating on
 * its lower part.
 */
internal fun neonGeo(w: Dp, h: Dp, statusTop: Dp, navBottom: Dp, video: Boolean): Geo {
    val toggleTop = h - navBottom - 10.dp - 36.dp
    val shutterTop = toggleTop - 18.dp - 92.dp
    val tabsTop = shutterTop - 43.dp
    val dialTop = tabsTop - 84.dp
    if (!video) {
        val top = statusTop + 54.dp
        var vw = w - 20.dp
        var vh = vw * (4f / 3f)
        val room = dialTop - 6.dp - top
        if (vh > room) {
            vh = room
            vw = vh * 0.75f
        }
        return Geo((w - vw) / 2, top, vw, vh, shutterTop, modesTop = tabsTop, dialTop = dialTop, toggleTop = toggleTop)
    }
    val top = statusTop + 4.dp
    var vw = w - 20.dp
    var vh = vw * (16f / 9f)
    val room = shutterTop - 13.dp - top
    if (vh > room) {
        vh = room
        vw = vh * (9f / 16f)
    }
    val bottom = top + vh
    return Geo(
        (w - vw) / 2,
        top,
        vw,
        vh,
        shutterTop,
        modesTop = bottom - 145.dp,
        dialTop = bottom - 103.dp,
        toggleTop = toggleTop,
    )
}

/** Swipe on the picture, Neon: along the tabs on screen (photo modes, or the kinds of video). */
internal fun neonSwipe(c: Cam, step: Int) {
    if (c.video) {
        val ids = c.videoIds
        val pos = ids.indexOf(c.vmode).coerceAtLeast(0)
        val np = (pos + step).coerceIn(0, ids.lastIndex)
        if (np != pos) c.selectVideo(ids[np])
    } else {
        val ids = c.mainIds.filter { it != M_VIDEO && it != M_MORE }
        val pos = ids.indexOf(c.photoMode).coerceAtLeast(0)
        val np = (pos + step).coerceIn(0, ids.lastIndex)
        if (np != pos) c.selectMain(ids[np])
    }
}

/** Near-black in the theme's hue, with LOSP's diagonal light streaks behind the controls. */
@Composable
internal fun NeonBackground(c: Cam, g: Geo) {
    val n = neonColors()
    val top = if (c.video) g.shutterTop - 130.dp else g.modesTop - 170.dp
    Canvas(Modifier.fillMaxSize().background(n.bg)) {
        val y0 = top.toPx()
        val r = Rect(-size.width * 0.2f, y0, size.width * 1.2f, size.height + 60.dp.toPx())
        clipRect(top = y0) {
            streakBand(
                r,
                115f,
                arrayOf(0.42f to Color.Transparent, 0.47f to n.tint, 0.49f to n.glow2, 0.52f to Color.Transparent),
            )
            streakBand(
                r,
                120f,
                arrayOf(0.58f to Color.Transparent, 0.62f to n.tint, 0.635f to n.glow2, 0.66f to Color.Transparent),
            )
            val cx = r.left + r.width * 0.8f
            val cy = r.top + r.height * 0.4f
            val far = hypot(maxOf(cx - r.left, r.right - cx), maxOf(cy - r.top, r.bottom - cy))
            drawRect(
                Brush.radialGradient(listOf(n.glow2, Color.Transparent), center = Offset(cx, cy), radius = far * 0.6f),
                topLeft = r.topLeft,
                size = r.size,
            )
        }
    }
}

/** A CSS-style linear gradient band across [r] at [deg] (0 = upwards, clockwise). */
private fun DrawScope.streakBand(r: Rect, deg: Float, stops: Array<Pair<Float, Color>>) {
    val rad = Math.toRadians(deg.toDouble())
    val dx = sin(rad).toFloat()
    val dy = -cos(rad).toFloat()
    val len = abs(r.width * dx) + abs(r.height * dy)
    val c = r.center
    drawRect(
        Brush.linearGradient(*stops, start = c - Offset(dx, dy) * (len / 2f), end = c + Offset(dx, dy) * (len / 2f)),
        topLeft = r.topLeft,
        size = r.size,
    )
}

/** Inside the picture: dark fades for legibility and the live readout (exposure, or mic and storage in video). */
@Composable
internal fun BoxScope.NeonVfOverlay(c: Cam) {
    val n = neonColors()
    val video = c.video
    Box(
        Modifier.align(Alignment.BottomCenter)
            .fillMaxWidth()
            .height(if (video) 170.dp else 110.dp)
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x8C000000))))
    )
    if (video && !c.state.recording) {
        Box(
            Modifier.align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(110.dp)
                .background(Brush.verticalGradient(listOf(Color(0x80000000), Color.Transparent)))
        )
    }
    if (video) {
        if (c.state.recording && c.audio)
            MicMeter(c, n, Modifier.align(Alignment.BottomStart).padding(start = 14.dp, bottom = 8.dp))
        VideoReadout(c, n, Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 8.dp))
    } else {
        ExposureReadout(c, n, Modifier.align(Alignment.BottomStart).padding(start = 14.dp, bottom = 12.dp))
    }
}

private fun hudStyle(n: NeonColors) =
    TextStyle(fontFamily = Mono, fontSize = 11.sp, letterSpacing = 0.02.em, color = n.ink.copy(alpha = 0.92f))

private fun shutterText(ns: Long): String =
    if (ns >= 500_000_000L) String.format(Locale.ROOT, "%.1fs", ns / 1e9).replace(".0s", "s")
    else "1/${(1e9 / ns).roundToInt()}"

/** ISO, shutter time, aperture and 35 mm focal length of the live picture. */
@Composable
private fun ExposureReadout(c: Cam, n: NeonColors, modifier: Modifier) {
    val e by c.engine.exposure.collectAsStateWithLifecycle()
    val style = hudStyle(n)
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (e.iso > 0) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = n.p)) { append("ISO") }
                    append(" ${e.iso}")
                },
                style = style,
            )
        }
        if (e.expNs > 0) Text(shutterText(e.expNs), style = style)
        if (e.aperture > 0f)
            Text("ƒ" + String.format(Locale.ROOT, "%.2f", e.aperture).trimEnd('0').trimEnd('.'), style = style)
        if (e.focal35 > 0) Text("${e.focal35}mm", style = style)
    }
}

/** Video: stabilization, and how many minutes the free storage still holds while recording. */
@Composable
private fun VideoReadout(c: Cam, n: NeonColors, modifier: Modifier) {
    val m by c.engine.recMeter.collectAsStateWithLifecycle()
    val parts =
        listOfNotNull(
            "STAB".takeIf { c.state.videoInfo.contains("Stab") },
            "${m.minutesLeft} min left".takeIf { c.state.recording && m.minutesLeft >= 0 },
        )
    if (parts.isNotEmpty()) Text(parts.joinToString(" · "), style = hudStyle(n), modifier = modifier)
}

/** Microphone level as a small running bar graph. */
@Composable
private fun MicMeter(c: Cam, n: NeonColors, modifier: Modifier) {
    val m by c.engine.recMeter.collectAsStateWithLifecycle()
    val history = remember { mutableStateListOf(0f, 0f, 0f, 0f, 0f, 0f, 0f) }
    LaunchedEffect(m) {
        history.removeAt(0)
        history.add(m.level)
    }
    Row(modifier, verticalAlignment = Alignment.Bottom) {
        Text("MIC", style = hudStyle(n).copy(color = n.p))
        Spacer(Modifier.width(7.dp))
        Row(
            Modifier.height(12.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            history.forEach { l ->
                Box(
                    Modifier.width(3.dp)
                        .height((sqrt(l.coerceIn(0f, 1f)) * 12f).coerceIn(2f, 12f).dp)
                        .background(n.p.copy(alpha = if (l < 0.05f) 0.4f else 1f), RoundedCornerShape(1.dp))
                )
            }
        }
    }
}

/** Everything around the picture. */
@Composable
internal fun BoxScope.NeonChrome(c: Cam, g: Geo, screenW: Dp, screenH: Dp, statusTop: Dp) {
    val n = neonColors()
    val state = c.state
    val engine = c.engine
    val video = state.video
    val rec = state.recording
    val rot = c.rot

    // Top bar: flash (torch in video), self-timer, grid · look, settings. Hidden while recording.
    if (!rec) {
        Row(Modifier.offset(14.dp, statusTop + 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            if (state.hasFlash) {
                if (video) {
                    NeonIconButton(
                        if (state.torch) Icons.Outlined.FlashlightOn else Icons.Outlined.FlashlightOff,
                        state.torch,
                        n,
                        rot,
                        "Torch",
                    ) {
                        engine.cycleFlash()
                        c.tick()
                    }
                } else {
                    NeonIconButton(
                        when (state.flash) {
                            1 -> Icons.Outlined.FlashAuto
                            2 -> Icons.Outlined.FlashOn
                            else -> Icons.Outlined.FlashOff
                        },
                        state.flash != 0,
                        n,
                        rot,
                        "Flash",
                    ) {
                        engine.cycleFlash()
                        c.tick()
                    }
                }
            }
            if (!video) {
                NeonIconButton(
                    if (c.prefs.timer > 0) Icons.Outlined.Timer else Icons.Outlined.TimerOff,
                    c.prefs.timer > 0,
                    n,
                    rot,
                    "Timer",
                    sub = if (c.prefs.timer > 0) "${c.prefs.timer}" else null,
                ) {
                    c.prefs.nextTimer()
                    c.tick()
                }
            }
            NeonIconButton(
                if (c.prefs.grid) Icons.Outlined.GridOn else Icons.Outlined.GridOff,
                c.prefs.grid,
                n,
                rot,
                "Grid",
            ) {
                c.prefs.grid = !c.prefs.grid
                c.tick()
            }
        }
        Row(
            Modifier.align(Alignment.TopEnd).offset(x = (-12).dp, y = statusTop + 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!video) {
                GhostPill(
                    Icons.Outlined.WaterDrop,
                    (Profiles.getOrNull(state.profile)?.name ?: "Natural").uppercase(),
                    n,
                ) {
                    engine.setProfile((state.profile + 1) % Profiles.size)
                    c.tick()
                }
            }
            NeonIconButton(Icons.Outlined.Settings, false, n, rot, "Settings", onClick = c.openSettings)
        }
    }

    // On the picture: what the camera does (REC while recording) and, right, the settings of the mode.
    val eyeTop = if (video && !rec) g.vfTop + 52.dp else g.vfTop + 12.dp
    Box(Modifier.offset(g.vfLeft + 12.dp, eyeTop).widthIn(max = g.vfW * 0.55f)) {
        if (rec) {
            NeonRec(state.recSeconds, state.paused)
        } else {
            Eyebrow(statusText(state, c.ring, c.prefs.timer).uppercase(), n, accent = true, dot = true)
        }
    }
    Column(
        Modifier.align(Alignment.TopEnd)
            .offset(x = -(g.vfLeft + 12.dp), y = eyeTop + if (rec) 3.dp else 0.dp)
            .widthIn(max = g.vfW * 0.45f),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (video) {
            val info = state.videoInfo.replace(" · Stab", "").replace(" fps", "")
            if (info.isNotEmpty())
                Eyebrow(info.uppercase(), n, accent = true, onClick = if (rec) null else c.openSettings)
            if (state.videoBokeh && state.track != 0) {
                Eyebrow(
                    when (state.track) {
                        1 -> "LOCKING"
                        2 -> "TRACKING"
                        else -> "LOST · TAP AGAIN"
                    },
                    n,
                    accent = state.track == 2,
                    dot = state.track == 2,
                )
            }
            if (rec && state.hasFlash) {
                NeonIconButton(
                    if (state.torch) Icons.Outlined.FlashlightOn else Icons.Outlined.FlashlightOff,
                    state.torch,
                    n,
                    rot,
                    "Torch",
                ) {
                    engine.cycleFlash()
                    c.tick()
                }
            }
        } else {
            if (state.night && state.nightOpts.size > 1) {
                Eyebrow(
                    (state.nightOpts.firstOrNull { it.first == state.nightOpt }?.second ?: "Night").uppercase(),
                    n,
                    accent = true,
                    onClick = {
                        engine.cycleNight()
                        c.tick()
                    },
                )
            }
            if (state.ownRaw && state.night && (state.longAvail || state.longExposure)) {
                Eyebrow(
                    "LONG · 1 MIN",
                    n,
                    accent = state.longExposure,
                    dot = state.longExposure,
                    onClick = {
                        engine.toggleLong()
                        c.tick()
                    },
                )
            }
            if (state.hasMacro && state.back && c.photoMode == M_PHOTO) {
                Eyebrow(
                    "MACRO",
                    n,
                    accent = state.macro,
                    dot = state.macro,
                    onClick = {
                        engine.toggleMacro()
                        c.tick()
                    },
                )
            }
        }
    }

    // Messages and the first-time colour calibration, above the readout (photo) or the tabs (video).
    val msgBottom =
        when {
            !video -> g.vfBottom - 40.dp
            rec -> g.dialTop - 10.dp
            else -> g.modesTop - 10.dp
        }
    Column(
        Modifier.align(Alignment.BottomCenter).padding(bottom = screenH - msgBottom).width(g.vfW - 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AnimatedVisibility(
            visible =
                c.toast.isEmpty() && state.tooClose && state.back && (if (video) state.videoBokeh else state.portrait),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            NeonHint("Move farther away", n)
        }
        AnimatedVisibility(visible = c.toast.isNotEmpty(), enter = fadeIn(), exit = fadeOut()) {
            NeonHint(c.toast, n)
        }
        if (!c.camx && (state.calAsk || state.calProgress != null)) {
            NeonCalibration(state, n, onStart = { engine.startColourCal() }, onLater = { engine.laterColourCal() })
        }
    }

    // Self-timer and slow captures, centred on the picture.
    Box(Modifier.offset(g.vfLeft, g.vfTop).size(g.vfW, g.vfH), contentAlignment = Alignment.Center) {
        if (state.wait != 0) NeonWait(state, c.waitFrac, n) else if (c.countdown > 0) NeonCountdown(c.countdown, n)
    }

    // The zoom ruler, always there (blur strength in Portrait video).
    val stops = c.stops()
    val range = c.range(stops)
    NeonDial(
        stops = stops,
        zoom = c.zoom,
        min = range.start,
        max = range.endInclusive,
        blur = c.blur,
        n = n,
        onZoom = { engine.setZoom(it) },
        onDetent = { c.tick() },
        modifier = Modifier.align(Alignment.TopCenter).offset(y = g.dialTop).width(if (video) g.vfW else screenW),
    )

    // Lens selection on the picture's lower edge: AUTO, or one lens locked.
    if (!video && !rec && state.back && !state.portrait && !state.night && !state.macro && state.lensChoices.size > 1) {
        Row(
            Modifier.align(Alignment.TopCenter).offset(y = g.vfTop + g.vfH - 46.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LensChip("AUTO", state.lensLock == null, n) {
                c.tick()
                engine.lockLens(null)
            }
            state.lensChoices.forEach { l ->
                val label =
                    if (l.ratio >= 0.95f && l.ratio % 1f < 0.05f) "${l.ratio.toInt()}×"
                    else String.format(Locale.ROOT, "%.1f×", l.ratio)
                LensChip(label, state.lensLock == l.id, n) {
                    c.tick()
                    engine.lockLens(l.id)
                }
            }
        }
    }

    // Tabs: photo modes, or the kinds of video.
    if (!rec) {
        if (video) {
            if (c.videoIds.size > 1) {
                NeonTabs(
                    c.videoIds.map { VideoModes[it].uppercase() },
                    c.videoIds.indexOf(c.vmode),
                    n,
                    gap = 20.dp,
                    onSelect = { c.selectVideo(c.videoIds[it]) },
                    modifier = Modifier.align(Alignment.TopCenter).offset(y = g.modesTop).widthIn(max = g.vfW - 16.dp),
                )
            }
        } else {
            val ids = c.mainIds.filter { it != M_VIDEO }
            NeonTabs(
                ids.map { MainModes[it].uppercase() },
                ids.indexOf(c.photoMode),
                n,
                gap = 26.dp,
                onSelect = { c.selectMain(ids[it]) },
                modifier = Modifier.align(Alignment.TopCenter).offset(y = g.modesTop).widthIn(max = screenW - 24.dp),
            )
        }
    }

    // Shutter row: last photo (pause while recording), the iris, switch camera.
    val canPause = rec && !state.timeLapse && !state.pan && !state.slowMo
    if (canPause) {
        NeonIco(
            if (state.paused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
            n,
            rot,
            if (state.paused) "Resume" else "Pause",
            Modifier.offset(34.dp, g.shutterTop + 18.dp),
        ) {
            c.tick()
            engine.togglePause()
        }
    } else {
        NeonThumb(
            state.thumb,
            state.processing > 0,
            rot,
            n,
            c.onThumbRect,
            c.openLast,
            Modifier.offset(34.dp, g.shutterTop + 18.dp),
        )
    }
    IrisShutter(
        video,
        rec,
        state.busy,
        c.waitFrac,
        n,
        c.shoot,
        Modifier.align(Alignment.TopCenter).offset(y = g.shutterTop),
    )
    if (!rec) {
        val flipRot by animateFloatAsState(c.flipTurns * 180f, tween(350), label = "flip")
        NeonIco(
            Icons.Outlined.Cameraswitch,
            n,
            flipRot + rot,
            "Switch camera",
            Modifier.offset(screenW - 34.dp - 56.dp, g.shutterTop + 18.dp),
            enabled = !state.busy,
            onClick = c.flip,
        )
    }

    // Photo / Video.
    Row(
        Modifier.align(Alignment.TopCenter).offset(y = g.toggleTop).graphicsLayer { alpha = if (rec) 0.35f else 1f },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        NeonPill(Icons.Outlined.PhotoCamera, "PHOTO", filled = !video, n = n, enabled = !rec) {
            if (video) c.selectMain(c.photoMode)
        }
        NeonPill(Icons.Outlined.Videocam, "VIDEO", filled = video, n = n, enabled = !rec) {
            if (!video) c.selectMain(M_VIDEO)
        }
    }
}

@Composable
private fun NeonIconButton(
    icon: ImageVector,
    on: Boolean,
    n: NeonColors,
    rotation: Float,
    description: String?,
    modifier: Modifier = Modifier,
    sub: String? = null,
    onClick: () -> Unit,
) {
    Box(modifier.size(40.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        if (on)
            Box(Modifier.size(30.dp).background(Brush.radialGradient(listOf(n.glow, Color.Transparent)), CircleShape))
        Icon(icon, description, tint = if (on) n.p else n.mut, modifier = Modifier.size(22.dp).rotate(rotation))
        if (sub != null) {
            Text(
                sub,
                color = if (on) n.p else n.mut,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Black,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 3.dp, bottom = 2.dp),
            )
        }
    }
}

@Composable
private fun GhostPill(icon: ImageVector, text: String, n: NeonColors, onClick: () -> Unit) {
    Row(
        Modifier.height(34.dp)
            .clip(Pill)
            .background(n.bg.copy(alpha = 0.5f))
            .border(1.dp, n.line2, Pill)
            .clickable(onClick = onClick)
            .padding(start = 11.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = n.p, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(7.dp))
        Text(text, color = n.ink, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.16.em, maxLines = 1)
    }
}

@Composable
private fun GlowDot(color: Color, size: Dp) {
    Box(
        Modifier.size(size)
            .dropShadow(CircleShape, Shadow(radius = size, color = color, alpha = 0.9f))
            .background(color, CircleShape)
    )
}

/** Small capsule on the picture: uppercase, letter-spaced, theme-coloured when it is on. */
@Composable
private fun Eyebrow(
    text: String,
    n: NeonColors,
    accent: Boolean,
    modifier: Modifier = Modifier,
    dot: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier
            .height(24.dp)
            .clip(Pill)
            .background(Dark)
            .border(1.dp, if (accent) n.tintB else n.line2, Pill)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dot) {
            GlowDot(n.p, 6.dp)
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text,
            color = if (accent) n.p else n.ink,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.17.em,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun NeonRec(seconds: Int, paused: Boolean) {
    val blink = rememberInfiniteTransition(label = "rec")
    val a by blink.animateFloat(1f, 0.25f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "dot")
    Row(
        Modifier.height(30.dp)
            .dropShadow(Pill, Shadow(radius = 10.dp, color = Color(0xFFFF5050), alpha = 0.3f))
            .clip(Pill)
            .background(Color(0x9E080B0D))
            .border(1.dp, Color(0x8CFF5D5D), Pill)
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).graphicsLayer { alpha = if (paused) 1f else a }.background(Red, CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(
            "REC %02d:%02d".format(seconds / 60, seconds % 60) + if (paused) " · PAUSED" else "",
            color = Color(0xFFFF6B6B),
            fontFamily = Mono,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.08.em,
        )
    }
}

/** Mode names in a row, the chosen one glowing with a dot under it. */
@Composable
private fun NeonTabs(
    names: List<String>,
    selected: Int,
    n: NeonColors,
    gap: Dp,
    onSelect: (Int) -> Unit,
    modifier: Modifier,
) {
    val scroll = rememberScrollState()
    val spots =
        remember(names) { mutableStateListOf<Pair<Float, Float>>().apply { repeat(names.size) { add(0f to 0f) } } }
    val spot = spots.getOrNull(selected) ?: (0f to 0f)
    LaunchedEffect(selected, spot) {
        if (scroll.maxValue > 0)
            scroll.animateScrollTo(
                (spot.first + spot.second / 2f - scroll.viewportSize / 2f).roundToInt().coerceIn(0, scroll.maxValue)
            )
    }
    Row(modifier.horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(gap)) {
        names.forEachIndexed { i, name ->
            val on = i == selected
            Column(
                Modifier.onGloballyPositioned { spots[i] = it.positionInParent().x to it.size.width.toFloat() }
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onSelect(i) }
                    .padding(horizontal = 3.dp, vertical = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    name,
                    color = if (on) n.p else n.mut,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.17.em,
                    maxLines = 1,
                    style = if (on) TextStyle(shadow = TextGlow(n.glow, blurRadius = 14f)) else TextStyle.Default,
                )
                Spacer(Modifier.height(7.dp))
                if (on) GlowDot(n.p, 5.dp) else Spacer(Modifier.size(5.dp))
            }
        }
    }
}

private fun stopText(s: Float): String =
    when {
        s < 1f -> "." + (s * 10f).roundToInt()
        abs(s - s.roundToInt()) < 0.05f -> "${s.roundToInt()}"
        else -> String.format(Locale.ROOT, "%.1f", s)
    }

/**
 * The zoom ruler: a log scale (a minor tick every sixth of a stop, the lenses long and labelled) that slides under a
 * fixed glowing index. Drag to zoom, tap a label to jump to that lens. Portrait video uses a straight 10-100 blur
 * scale. A camera that cannot zoom shows its lens and does not move.
 */
@Composable
private fun NeonDial(
    stops: List<Float>,
    zoom: Float,
    min: Float,
    max: Float,
    blur: Boolean,
    n: NeonColors,
    onZoom: (Float) -> Unit,
    onDetent: () -> Unit,
    modifier: Modifier,
) {
    val fixed = max - min < 0.01f
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(zoom)
    val zoomNow by rememberUpdatedState(onZoom)
    var anim by remember { mutableStateOf<Job?>(null) }
    val density = LocalDensity.current
    val perStop = with(density) { 66.dp.toPx() }
    val perUnit = with(density) { 4.4.dp.toPx() }
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(color = n.mut, fontSize = 11.sp, fontFamily = Mono)
    fun dx(v: Float, at: Float) = if (blur) (v - at) * perUnit else (log2(v) - log2(at)) * perStop
    fun jump(to: Float, from: Float = current) {
        if (fixed || abs(to - from) < 0.001f) return
        anim?.cancel()
        anim = scope.launch {
            Animatable(from).animateTo(to, tween(220)) { zoomNow(value) }
            onDetent()
        }
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            if (blur) "BLUR ${zoom.roundToInt()}" else String.format(Locale.ROOT, "%.1f×", zoom),
            color = n.p,
            fontFamily = Mono,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            style = TextStyle(shadow = TextGlow(n.glow, blurRadius = 14f)),
        )
        Spacer(Modifier.height(7.dp))
        Box(
            Modifier.fillMaxWidth()
                .height(46.dp)
                .pointerInput(stops, blur, fixed) {
                    detectTapGestures { pos ->
                        val cx = size.width / 2f
                        val hit = stops.minByOrNull { abs(cx + dx(it, current) - pos.x) }
                        if (hit != null && abs(cx + dx(hit, current) - pos.x) < 26.dp.toPx()) jump(hit)
                    }
                }
                .pointerInput(stops, blur, min, max) {
                    if (fixed) return@pointerInput
                    var drag = 1f
                    detectHorizontalDragGestures(
                        onDragStart = {
                            anim?.cancel()
                            drag = current
                        },
                        onDragEnd = {
                            val near = stops.minBy { if (blur) abs(it - drag) else abs(log2(it) - log2(drag)) }
                            val close = if (blur) abs(near - drag) < 3f else abs(log2(near) - log2(drag)) < 0.12f
                            if (close && near != drag) jump(near, drag)
                        },
                    ) { change, d ->
                        change.consume()
                        val before = drag
                        drag =
                            if (blur) (drag - d / perUnit).coerceIn(min, max)
                            else (drag * 2f.pow(-d / perStop)).coerceIn(min, max)
                        if (stops.any { (before - it) * (drag - it) < 0f }) onDetent()
                        zoomNow(drag)
                    }
                }
        ) {
            Canvas(Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) {
                val cx = size.width / 2f
                val minorColor = n.mut.copy(alpha = if (fixed) 0.3f else 0.55f)
                fun minor(x: Float) {
                    if (x < -2f || x > size.width + 2f) return
                    drawRect(minorColor, topLeft = Offset(x - 0.5.dp.toPx(), 0f), size = Size(1.dp.toPx(), 8.dp.toPx()))
                }
                if (blur) {
                    var v = 0f
                    while (v <= 100f) {
                        if (stops.none { abs(it - v) < 1f }) minor(cx + (v - zoom) * perUnit)
                        v += 2.5f
                    }
                } else {
                    val lz = log2(zoom.coerceAtLeast(0.01f))
                    val lo = if (fixed) lz - 3f else log2(min.coerceAtLeast(0.01f))
                    val hi = if (fixed) lz + 3f else log2(max.coerceAtLeast(0.01f))
                    var l = floor(lo * 6f) / 6f
                    while (l <= hi + 0.001f) {
                        if (l >= lo - 0.001f && stops.none { abs(log2(it) - l) < 1f / 12f })
                            minor(cx + (l - lz) * perStop)
                        l += 1f / 6f
                    }
                }
                stops.forEach { s ->
                    val x = cx + dx(s, zoom)
                    drawRoundRect(
                        n.ink.copy(alpha = 0.9f),
                        topLeft = Offset(x - 1.dp.toPx(), 0f),
                        size = Size(2.dp.toPx(), 15.dp.toPx()),
                        cornerRadius = CornerRadius(1.dp.toPx()),
                    )
                    val label = measurer.measure(stopText(s), labelStyle)
                    drawText(label, topLeft = Offset(x - label.size.width / 2f, 20.dp.toPx()))
                }
                // fade both ends like the LOSP site's ruler
                drawRect(
                    Brush.horizontalGradient(
                        0f to Color.Transparent,
                        0.17f to Color.Black,
                        0.83f to Color.Black,
                        1f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            }
            Box(
                Modifier.align(Alignment.TopCenter)
                    .offset(y = (-4).dp)
                    .size(2.dp, 22.dp)
                    .dropShadow(RoundedCornerShape(1.dp), Shadow(radius = 6.dp, color = n.p, alpha = 0.9f))
                    .background(n.p, RoundedCornerShape(1.dp))
            )
        }
    }
}

/**
 * The shutter as a lens diaphragm: six blades inside a glowing ring, closing under the finger. Video shows a red dot,
 * and a red stop square in a red ring while recording. A white arc runs round the ring while a photo is taken, or fills
 * it during a slow (Night) capture.
 */
@Composable
private fun IrisShutter(
    video: Boolean,
    recording: Boolean,
    busy: Boolean,
    progress: Float,
    n: NeonColors,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val open = remember { Animatable(0.62f) }
    val scope = rememberCoroutineScope()
    val click by rememberUpdatedState(onClick)
    val ring by animateColorAsState(if (recording) Red else n.p, tween(220), label = "ring")
    Box(
        modifier
            .size(92.dp)
            .dropShadow(CircleShape, Shadow(radius = 16.dp, color = ring, alpha = 0.45f))
            .semantics {
                role = Role.Button
                contentDescription = if (video) (if (recording) "Stop recording" else "Record") else "Take photo"
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    scope.launch { open.animateTo(0.2f, tween(110)) }
                    val up = waitForUpOrCancellation()
                    scope.launch { open.animateTo(0.62f, spring(dampingRatio = 0.55f, stiffness = 500f)) }
                    if (up != null) click()
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val c = center
            val outer = 42.dp.toPx()
            val rr = 37.dp.toPx()
            drawCircle(ring.copy(alpha = 0.3f), outer, c, style = Stroke(6.dp.toPx()))
            drawCircle(ring, outer, c, style = Stroke(2.2.dp.toPx()))
            drawCircle(
                Brush.radialGradient(listOf(n.card, n.bg), center = Offset(c.x, c.y - rr * 0.1f), radius = rr * 1.2f),
                rr,
                c,
            )
            if (video) {
                if (recording) {
                    val h = 15.dp.toPx()
                    drawRoundRect(
                        Red,
                        topLeft = c - Offset(h, h),
                        size = Size(h * 2f, h * 2f),
                        cornerRadius = CornerRadius(7.dp.toPx()),
                    )
                } else {
                    drawCircle(Red, 15.dp.toPx() * (0.7f + 0.3f * (open.value / 0.62f).coerceIn(0f, 1f)), c)
                }
            } else {
                val r = rr * open.value
                val rot0 = (PI / 6 + (0.62 - open.value) * 1.4).toFloat()
                val v =
                    List(6) { i ->
                        Offset(c.x + cos(rot0 + i * PI.toFloat() / 3f) * r, c.y + sin(rot0 + i * PI.toFloat() / 3f) * r)
                    }
                // each blade's edge runs on from its corner of the opening to the rim
                for (i in 0 until 6) {
                    val p = v[i]
                    val q = v[(i + 1) % 6]
                    val len = (q - p).getDistance()
                    if (len < 0.01f) continue
                    val d = (q - p) / len
                    val f = p - c
                    val b = f.x * d.x + f.y * d.y
                    val disc = b * b - (f.x * f.x + f.y * f.y - rr * rr)
                    val t = -b + sqrt(maxOf(0f, disc))
                    drawLine(n.line2, p, p + d * t, 1.4.dp.toPx())
                }
                drawPath(
                    Path().apply {
                        moveTo(v[0].x, v[0].y)
                        for (i in 1 until 6) lineTo(v[i].x, v[i].y)
                        close()
                    },
                    n.ink,
                )
            }
            val box = Size(outer * 2f, outer * 2f)
            val at = c - Offset(outer, outer)
            if (progress >= 0f) {
                drawArc(
                    Color.White.copy(alpha = 0.9f),
                    -90f,
                    360f * progress.coerceIn(0f, 1f),
                    false,
                    topLeft = at,
                    size = box,
                    style = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round),
                )
            }
        }
        if (busy && progress < 0f) BusyArc(Modifier.fillMaxSize())
    }
}

/** A white arc turning round the shutter ring while a photo is being taken. */
@Composable
private fun BusyArc(modifier: Modifier) {
    val spin = rememberInfiniteTransition(label = "busy")
    val turn by spin.animateFloat(0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "turn")
    Canvas(modifier) {
        val outer = 42.dp.toPx()
        drawArc(
            Color.White.copy(alpha = 0.85f),
            turn,
            70f,
            false,
            topLeft = center - Offset(outer, outer),
            size = Size(outer * 2f, outer * 2f),
            style = Stroke(2.6.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

/** Square button tinted in the theme colour (switch camera, pause). */
@Composable
private fun NeonIco(
    icon: ImageVector,
    n: NeonColors,
    rotation: Float,
    description: String?,
    modifier: Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .size(56.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
            .clip(shape)
            .background(n.tint)
            .border(1.dp, n.tintB, shape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, tint = n.p, modifier = Modifier.size(25.dp).rotate(rotation))
    }
}

/** Last photo; its frame pulses in the theme colour while a photo is still being finished. */
@Composable
private fun NeonThumb(
    thumb: Bitmap?,
    busy: Boolean,
    rotation: Float,
    n: NeonColors,
    onBounds: (Rect) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val shape = RoundedCornerShape(15.dp)
    Box(
        modifier
            .size(56.dp)
            .onGloballyPositioned { onBounds(it.boundsInRoot()) }
            .clip(shape)
            .background(n.card)
            .clickable(onClick = onClick)
    ) {
        if (thumb != null) {
            Image(
                thumb.asImageBitmap(),
                "Last photo",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer { rotationZ = rotation },
            )
        }
        if (busy) PulseFrame(n, shape) else Box(Modifier.fillMaxSize().border(1.dp, n.line2, shape))
    }
}

@Composable
private fun PulseFrame(n: NeonColors, shape: RoundedCornerShape) {
    val pulse = rememberInfiniteTransition(label = "pulse")
    val a by pulse.animateFloat(0.25f, 1f, infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "a")
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = a }.border(1.8.dp, n.p, shape))
}

/** One lens of the lens selection: filled when it is the one in use. */
@Composable
private fun LensChip(text: String, on: Boolean, n: NeonColors, onClick: () -> Unit) {
    Box(
        Modifier.height(28.dp)
            .then(
                if (on) Modifier.clip(Pill).background(n.p)
                else Modifier.clip(Pill).background(Color.Black.copy(alpha = 0.35f)).border(1.dp, n.line2, Pill)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (on) n.onP else Color.White,
            fontFamily = Mono,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Pill button (the Photo / Video switch, calibration): the chosen one filled and glowing. */
@Composable
private fun NeonPill(
    icon: ImageVector,
    text: String,
    filled: Boolean,
    n: NeonColors,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier.height(36.dp)
            .then(
                if (filled)
                    Modifier.dropShadow(Pill, Shadow(radius = 11.dp, color = n.p, alpha = 0.42f))
                        .clip(Pill)
                        .background(n.p)
                else Modifier.clip(Pill).border(1.dp, n.line2, Pill)
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = 13.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (filled) n.onP else n.mut, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            color = if (filled) n.onP else n.ink,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.14.em,
        )
    }
}

@Composable
private fun NeonHint(text: String, n: NeonColors) {
    val shape = RoundedCornerShape(15.dp)
    Text(
        text,
        color = n.ink,
        fontSize = 12.5.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        modifier =
            Modifier.clip(shape)
                .background(Color(0xB3080B0D))
                .border(1.dp, n.line2, shape)
                .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}

/** Tap-to-focus: corner brackets round the point and an AF LOCK tag. */
@Composable
internal fun AfBrackets(at: Offset) {
    val n = neonColors()
    val measurer = rememberTextMeasurer()
    val tagStyle =
        TextStyle(
            color = n.onP,
            fontSize = 9.5.sp,
            fontFamily = Mono,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.12.em,
        )
    val s = remember(at) { Animatable(1.25f) }
    LaunchedEffect(at) { s.animateTo(1f, tween(220)) }
    Canvas(Modifier.fillMaxSize()) {
        val half = 48.dp.toPx() * s.value
        val tagH = 16.dp.toPx()
        val cx = at.x.coerceIn(half, size.width - half)
        val cy = at.y.coerceIn(half + tagH + 6.dp.toPx(), (size.height - half).coerceAtLeast(half + tagH + 6.dp.toPx()))
        val arm = 20.dp.toPx()
        val w = 2.5.dp.toPx()
        listOf(
                Triple(Offset(cx - half, cy - half), 1f, 1f),
                Triple(Offset(cx + half, cy - half), -1f, 1f),
                Triple(Offset(cx - half, cy + half), 1f, -1f),
                Triple(Offset(cx + half, cy + half), -1f, -1f),
            )
            .forEach { (p, dx, dy) ->
                drawLine(n.glow, p, Offset(p.x + dx * arm, p.y), w * 3f, cap = StrokeCap.Round)
                drawLine(n.glow, p, Offset(p.x, p.y + dy * arm), w * 3f, cap = StrokeCap.Round)
                drawLine(n.p, p, Offset(p.x + dx * arm, p.y), w, cap = StrokeCap.Round)
                drawLine(n.p, p, Offset(p.x, p.y + dy * arm), w, cap = StrokeCap.Round)
            }
        val label = measurer.measure("AF LOCK", tagStyle)
        val tl = Offset(cx - half, cy - half - tagH - 6.dp.toPx())
        drawRoundRect(
            n.p,
            topLeft = tl,
            size = Size(label.size.width + 12.dp.toPx(), tagH),
            cornerRadius = CornerRadius(5.dp.toPx()),
        )
        drawText(label, topLeft = Offset(tl.x + 6.dp.toPx(), tl.y + (tagH - label.size.height) / 2f))
    }
}

@Composable
private fun NeonCountdown(value: Int, n: NeonColors) {
    Box(
        Modifier.size(128.dp).clip(CircleShape).background(Dark).border(1.dp, n.tintB, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "$value",
            color = n.p,
            fontFamily = Mono,
            fontSize = 62.sp,
            fontWeight = FontWeight.Bold,
            style = TextStyle(shadow = TextGlow(n.glow, blurRadius = 24f)),
        )
    }
}

/** Slow captures (Night): what to do and how long is left. */
@Composable
private fun NeonWait(state: CamState, frac: Float, n: NeonColors) {
    val shape = RoundedCornerShape(18.dp)
    val left =
        if (state.waitEnd > state.waitStart) ((state.waitEnd - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        else -1L
    Column(
        Modifier.clip(shape)
            .background(Color(0xCC080B0D))
            .border(1.dp, n.line2, shape)
            .padding(horizontal = 26.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            if (state.wait == 1) "HOLD STILL" else "PROCESSING",
            color = n.p,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.18.em,
        )
        Text(
            when {
                left > 0 -> String.format(Locale.ROOT, "%.1f s", left / 1000f)
                left == 0L -> "ALMOST"
                state.waitProgress >= 0 -> "${state.waitProgress}%"
                else -> "…"
            },
            color = n.ink,
            fontFamily = Mono,
            fontSize = 38.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (frac >= 0f) {
            Box(Modifier.padding(top = 8.dp).width(150.dp).height(3.dp).clip(Pill).background(n.line2)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(n.p))
            }
        }
    }
}

@Composable
private fun NeonCalibration(state: CamState, n: NeonColors, onStart: () -> Unit, onLater: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(Color(0xE6080B0D)).border(1.dp, n.line2, shape).padding(16.dp)
    ) {
        Text("COLOUR CALIBRATION", color = n.p, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.18.em)
        if (state.calProgress != null) {
            Text(
                state.calProgress,
                color = n.ink,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 6.dp),
            )
            Text(state.calHint, color = n.mut, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
        } else {
            Text(
                "Once per camera. Point at something RED, then something GREEN, then something BLUE (clothes, books, plants), one at a time, in good light. Hold each still until it says to move on.",
                color = n.mut,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 6.dp, bottom = 12.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NeonPill(
                    Icons.Outlined.CenterFocusStrong,
                    "START",
                    filled = true,
                    n = n,
                    enabled = true,
                    onClick = onStart,
                )
                Box(
                    Modifier.height(36.dp)
                        .clip(Pill)
                        .border(1.dp, n.line2, Pill)
                        .clickable(onClick = onLater)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "LATER",
                        color = n.ink,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.14.em,
                    )
                }
            }
        }
    }
}
