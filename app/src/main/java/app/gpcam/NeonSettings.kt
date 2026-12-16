package app.gpcam

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Colorize
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.Hd
import androidx.compose.material.icons.outlined.HdrOn
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SlowMotionVideo
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timelapse
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

private val Capsule = RoundedCornerShape(50)
private val CardShape = RoundedCornerShape(14.dp)

/** Neon settings: a full page in the LOSP site's style, a kicker over a big title and cards with thin lines. */
@Composable
internal fun NeonSettings(c: Cam, onBack: () -> Unit) {
    val n = neonColors()
    val state = c.state
    val engine = c.engine
    val prefs = c.prefs
    val context = LocalContext.current
    val label = remember(context) { context.applicationInfo.loadLabel(context.packageManager).toString() }
    val side = if (state.back) "back" else "front"
    Box(
        Modifier.fillMaxSize()
            .background(n.bg)
            .drawBehind {
                drawRect(
                    Brush.radialGradient(
                        listOf(n.glow2, Color.Transparent),
                        center = Offset(size.width * 0.95f, 0f),
                        radius = size.width * 0.95f,
                    )
                )
            }
            // the camera underneath must not get the taps meant for this page
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
    ) {
        Column(
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .windowInsetsPadding(WindowInsets.systemBars)
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        ) {
            Box(
                Modifier.padding(top = 6.dp)
                    .offset(x = (-10).dp)
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", tint = n.ink, modifier = Modifier.size(24.dp))
            }
            Text(
                "SETTINGS",
                color = n.p,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.24.em,
                modifier = Modifier.padding(top = 14.dp),
            )
            Text(
                "Camera",
                color = n.ink,
                fontSize = 34.sp,
                fontWeight = FontWeight(760),
                letterSpacing = (-0.02).em,
                modifier = Modifier.padding(top = 2.dp),
            )
            Text(
                "${side.replaceFirstChar { it.uppercase() }} camera · ${cameraInfo(state, c.ring)}",
                color = n.mut,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 4.dp),
            )

            if (!state.video) {
                Heading("LOOK", n)
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Profiles.forEachIndexed { i, p ->
                        LookCard(p, i, state.thumb, state.profile == i, n) {
                            engine.setProfile(i)
                            c.tick()
                        }
                    }
                }
            }

            if (state.video) {
                Heading("VIDEO · ${side.uppercase()} CAMERA", n)
                if (state.slowMo) {
                    val speeds = state.videoAvail.mapNotNull { it.removePrefix("slow").toIntOrNull() }.sorted()
                    Card(
                        Icons.Outlined.SlowMotionVideo,
                        "Slow motion",
                        if (state.slowFps > 0) "${state.slowFps} fps" else "The camera picks the speed",
                        n,
                    ) {
                        Chips(listOf("AUTO" to 0) + speeds.map { "1/${it / 30}× · $it" to it }, state.slowFps, n) {
                            engine.setSlowFps(it)
                        }
                    }
                }
                if (state.timeLapse) {
                    Card(
                        Icons.Outlined.Timelapse,
                        "Time lapse",
                        "1 minute of recording becomes ${60 / state.tlSpeed.coerceAtLeast(1)} s at 30 fps",
                        n,
                    ) {
                        Chips(listOf("5×" to 5, "10×" to 10, "30×" to 30, "60×" to 60), state.tlSpeed, n) {
                            engine.setTimeLapseSpeed(it)
                        }
                    }
                }
                if (!state.videoPortrait && !state.slowMo && !state.timeLapse && !state.pan) {
                    val v = state.videoPrefs
                    val o = state.videoOpts
                    fun resName(r: Int) = if (r >= 2160) "4K" else "${r}P"
                    val names =
                        mapOf(
                            HDR_SDR to "OFF",
                            HDR_HLG to "HLG",
                            HDR_HDR10 to "HDR10",
                            HDR_HDR10_PLUS to "HDR10+",
                            HDR_DV10 to "DOLBY V",
                            HDR_DV8 to "DOLBY V 8-BIT",
                        )
                    fun auto(on: Boolean, now: String) = if (on && now.isNotEmpty()) "AUTO · $now" else "AUTO"
                    Card(Icons.Outlined.Hd, "Resolution", null, n) {
                        Chips(
                            listOf(auto(v.res == 0, if (o.now.res > 0) resName(o.now.res) else "") to 0) +
                                o.res.map { resName(it) to it },
                            v.res,
                            n,
                        ) {
                            engine.pickVideo('r', it)
                        }
                    }
                    Card(Icons.Outlined.Speed, "Frame rate", null, n) {
                        Chips(
                            listOf(auto(v.fps == 0, if (o.now.fps > 0) "${o.now.fps}" else "") to 0) +
                                o.fps.map { "$it" to it },
                            v.fps,
                            n,
                        ) {
                            engine.pickVideo('f', it)
                        }
                    }
                    if (o.hdr.size > 1) {
                        Card(Icons.Outlined.HdrOn, "HDR", null, n) {
                            Chips(
                                listOf(auto(v.hdr == 0, names[o.now.hdr] ?: "") to 0) +
                                    o.hdr.map { (names[it] ?: "?") to it },
                                v.hdr,
                                n,
                            ) {
                                engine.pickVideo('h', it)
                            }
                        }
                    }
                    Text(
                        "Pick anything: the other choices move to the nearest the camera can run with it.",
                        color = n.mut.copy(alpha = 0.8f),
                        fontSize = 12.sp,
                        modifier = Modifier.padding(start = 4.dp, top = 2.dp),
                    )
                }
            }

            Heading("CAPTURE", n)
            if (!state.video) {
                Card(
                    Icons.Outlined.Timer,
                    "Self-timer",
                    null,
                    n,
                    trailing = {
                        Chips(listOf("OFF" to 0, "3S" to 3, "10S" to 10), prefs.timer, n) {
                            prefs.timer = it
                            c.tick()
                        }
                    },
                )
            }
            Card(
                Icons.Outlined.GridOn,
                "Grid",
                "Rule-of-thirds lines on the picture",
                n,
                onClick = { prefs.grid = !prefs.grid },
                trailing = { NeonToggle(prefs.grid, n) },
            )
            Card(
                Icons.Outlined.Vibration,
                "Haptics",
                "A light tick on every control",
                n,
                onClick = { prefs.haptics = !prefs.haptics },
                trailing = { NeonToggle(prefs.haptics, n) },
            )
            if (!state.video && state.photoIsp) {
                Card(
                    Icons.Outlined.Colorize,
                    "Calibrate colours again",
                    "Red, green and blue, one at a time",
                    n,
                    onClick = {
                        engine.redoColourCal()
                        onBack()
                    },
                    trailing = {
                        Icon(Icons.Outlined.ChevronRight, null, tint = n.mut, modifier = Modifier.size(22.dp))
                    },
                )
            }
            if (!state.video) {
                Card(
                    Icons.Outlined.Shield,
                    "Zero-leak save",
                    "Photos keep only orientation, colour profile and HDR data. No location, model or time.",
                    n,
                    trailing = {
                        Text(
                            "ALWAYS ON",
                            color = n.p,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.14.em,
                            maxLines = 1,
                            modifier =
                                Modifier.clip(Capsule)
                                    .background(n.tint)
                                    .border(1.dp, n.tintB, Capsule)
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    },
                )
            }

            Text(
                "${label.uppercase()} ${BuildConfig.VERSION_NAME} · ANDROID ${Build.VERSION.RELEASE}",
                color = n.mut.copy(alpha = 0.75f),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                letterSpacing = 0.06.em,
                modifier = Modifier.padding(top = 26.dp),
            )
            Text(
                "Colours follow your theme",
                color = n.mut.copy(alpha = 0.6f),
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun Heading(t: String, n: NeonColors) {
    Row(Modifier.padding(top = 28.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(t, color = n.mut, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.22.em, maxLines = 1)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f).height(1.dp).background(n.line))
    }
}

/** One setting: theme-tinted icon tile, title and a line under it, a control on the right or the choices below. */
@Composable
private fun Card(
    icon: ImageVector,
    title: String,
    sub: String?,
    n: NeonColors,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = {},
    below: (@Composable () -> Unit)? = null,
) {
    Column(
        Modifier.padding(bottom = 10.dp)
            .fillMaxWidth()
            .clip(CardShape)
            .background(n.card)
            .border(1.dp, n.line, CardShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val tile = RoundedCornerShape(12.dp)
            Box(
                Modifier.size(40.dp).clip(tile).background(n.tint).border(1.dp, n.tintB, tile),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, tint = n.p, modifier = Modifier.size(21.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = n.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                if (sub != null) Text(sub, color = n.mut, fontSize = 12.5.sp, modifier = Modifier.padding(top = 1.dp))
            }
            Spacer(Modifier.width(10.dp))
            trailing()
        }
        if (below != null) {
            Spacer(Modifier.height(12.dp))
            below()
        }
    }
}

@Composable
private fun Chips(options: List<Pair<String, Int>>, value: Int, n: NeonColors, onPick: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (name, v) ->
            val on = value == v
            Box(
                Modifier.height(28.dp)
                    .then(
                        if (on)
                            Modifier.dropShadow(Capsule, Shadow(radius = 8.dp, color = n.p, alpha = 0.4f))
                                .clip(Capsule)
                                .background(n.p)
                        else Modifier.clip(Capsule).border(1.dp, n.line2, Capsule)
                    )
                    .clickable(enabled = !on) { onPick(v) }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    name,
                    color = if (on) n.onP else n.ink,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.12.em,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun NeonToggle(on: Boolean, n: NeonColors) {
    val x by animateDpAsState(if (on) 21.dp else 3.dp, tween(160), label = "toggle")
    Box(
        Modifier.size(44.dp, 26.dp)
            .then(if (on) Modifier.dropShadow(Capsule, Shadow(radius = 8.dp, color = n.p, alpha = 0.4f)) else Modifier)
            .clip(Capsule)
            .background(if (on) n.p else Color.Transparent)
            .border(1.dp, if (on) n.p else n.line2, Capsule)
    ) {
        Box(Modifier.offset(x = x, y = 3.dp).size(20.dp).background(if (on) n.onP else n.mut, CircleShape))
    }
}

/** A look, shown on the last photo (or on a small sunset scene before the first one). */
@Composable
private fun LookCard(p: Profile, id: Int, thumb: Bitmap?, on: Boolean, n: NeonColors, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    val image = remember(thumb) { thumb?.asImageBitmap() }
    Column(
        Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(80.dp, 102.dp)
                .then(
                    if (on) Modifier.dropShadow(shape, Shadow(radius = 14.dp, color = n.p, alpha = 0.4f)) else Modifier
                )
                .clip(shape)
                .background(n.card)
        ) {
            if (image != null) {
                Image(image, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().look(id))
            } else {
                Canvas(Modifier.fillMaxSize().look(id)) {
                    drawRect(Brush.verticalGradient(listOf(Color(0xFF2B4C7E), Color(0xFFE07A5F), Color(0xFFF2CC8F))))
                    drawCircle(
                        Color(0xFFF4F1DE),
                        radius = size.width * 0.13f,
                        center = Offset(size.width * 0.66f, size.height * 0.46f),
                    )
                    drawRect(
                        Color(0xFF3D5A40),
                        topLeft = Offset(0f, size.height * 0.74f),
                        size = Size(size.width, size.height * 0.26f),
                    )
                }
            }
            Box(Modifier.fillMaxSize().border(if (on) 2.dp else 1.dp, if (on) n.p else n.line2, shape))
        }
        Text(
            p.name.uppercase(),
            color = if (on) n.p else n.mut,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.16.em,
            maxLines = 1,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
