package app.gpcam

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** LOSP's teal, for a phone that gives no theme colour. */
private val LospTeal =
    darkColorScheme(
        primary = Color(0xFF4FE0D8),
        onPrimary = Color(0xFF00201E),
        primaryContainer = Color(0xFF00534F),
        onPrimaryContainer = Color(0xFF8AF8F0),
        secondary = Color(0xFFB0CCC9),
        onSecondary = Color(0xFF1B3533),
        secondaryContainer = Color(0xFF1F3735),
        onSecondaryContainer = Color(0xFFCDECE8),
        background = Color.Black,
        onBackground = Color(0xFFE0E8E6),
        surface = Color(0xFF0B1110),
        onSurface = Color(0xFFE0E8E6),
        onSurfaceVariant = Color(0xFF9FB0AD),
        surfaceContainerLowest = Color(0xFF080B0D),
        surfaceDim = Color(0xFF080B0D),
        surfaceBright = Color(0xFF2A3433),
        surfaceContainerLow = Color(0xFF111818),
        surfaceContainer = Color(0xFF151D1C),
        surfaceContainerHigh = Color(0xFF1C2625),
        surfaceContainerHighest = Color(0xFF25302F),
        outline = Color(0xFF6F7F7C),
        outlineVariant = Color(0xFF2C3836),
    )

/**
 * The app's colours follow the phone's theme colour (Material You: LOSP's teal on LOSP, the wallpaper's or the picked
 * colour elsewhere). A camera is always dark, whatever the system mode.
 */
@Composable
fun GpTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val scheme = remember(context) { runCatching { dynamicDarkColorScheme(context) }.getOrDefault(LospTeal) }
    MaterialTheme(colorScheme = scheme, content = content)
}

/** LOSP's hero light: two soft diagonal bands and a glow from the top right, in the theme colour. */
fun DrawScope.lospStreaks(accent: Color) {
    drawRect(
        Brush.radialGradient(
            listOf(accent.copy(alpha = 0.16f), Color.Transparent),
            center = Offset(size.width * 0.85f, size.height * 0.05f),
            radius = size.maxDimension * 0.6f,
        )
    )
    fun band(deg: Float, stops: Array<Pair<Float, Color>>) {
        val rad = Math.toRadians(deg.toDouble())
        val dx = sin(rad).toFloat()
        val dy = -cos(rad).toFloat()
        val len = abs(size.width * dx) + abs(size.height * dy)
        val c = Offset(size.width / 2f, size.height / 2f)
        drawRect(
            Brush.linearGradient(*stops, start = c - Offset(dx, dy) * (len / 2f), end = c + Offset(dx, dy) * (len / 2f))
        )
    }
    band(
        115f,
        arrayOf(
            0.42f to Color.Transparent,
            0.47f to accent.copy(alpha = 0.08f),
            0.49f to accent.copy(alpha = 0.22f),
            0.52f to Color.Transparent,
        ),
    )
    band(
        120f,
        arrayOf(
            0.58f to Color.Transparent,
            0.62f to accent.copy(alpha = 0.06f),
            0.635f to accent.copy(alpha = 0.17f),
            0.66f to Color.Transparent,
        ),
    )
}
