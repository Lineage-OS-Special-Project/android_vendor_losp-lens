package app.gpcam

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.util.Log
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer

/**
 * The looks of profile.cpp, live on the GPU: the same per-pixel maths (Rec.601 luma, saturation, vibrance, smoothstep
 * contrast curve, mono), so the viewfinder and the look cards show what the photo gets.
 */
private const val LOOK_AGSL =
    """
uniform shader content;
uniform float sat;
uniform float vib;
uniform float s;
uniform float mono;

float curve(float x) {
    float sm = x * x * (3.0 - 2.0 * x);
    return x + (sm - x) * s;
}

half4 main(float2 p) {
    half4 c = content.eval(p);
    float a = c.a;
    if (a <= 0.0) return c;
    float3 rgb = clamp(float3(c.rgb) / a, 0.0, 1.0);
    float luma = dot(rgb, float3(0.30078125, 0.5859375, 0.11328125));
    float3 o;
    if (mono > 0.5) {
        o = float3(curve(luma));
    } else {
        float sq = sat * (1.0 + vib * (1.0 - (max(rgb.r, max(rgb.g, rgb.b)) - min(rgb.r, min(rgb.g, rgb.b)))));
        float3 v = clamp(luma + (rgb - luma) * sq, 0.0, 1.0);
        o = float3(curve(v.r), curve(v.g), curve(v.b));
    }
    return half4(half3(o * a), half(a));
}
"""

/** Same numbers as profile.cpp: 0 Natural (no change), 1 Natural+, 2 Punchy, 3 Mono. */
private fun lookEffect(profile: Int): RenderEffect? {
    val (sat, vib, s, mono) =
        when (profile) {
            1 -> listOf(1f, 0.18f, 0f, 0f)
            2 -> listOf(1.15f, 0f, 0.35f, 0f)
            3 -> listOf(0f, 0f, 0.25f, 1f)
            else -> return null
        }
    val sh = RuntimeShader(LOOK_AGSL)
    sh.setFloatUniform("sat", sat)
    sh.setFloatUniform("vib", vib)
    sh.setFloatUniform("s", s)
    sh.setFloatUniform("mono", mono)
    return RenderEffect.createRuntimeShaderEffect(sh, "content")
}

/** Compiled once, on the first viewfinder frame; a shader the GPU driver refuses only costs the live look. */
private val lookEffects by lazy {
    runCatching { (0..3).map { lookEffect(it)?.asComposeRenderEffect() } }
        .onSuccess { Log.i("GPCam", "looks: live shaders ready") }
        .onFailure { Log.e("GPCam", "looks: shader failed, viewfinder shows Natural", it) }
        .getOrElse { List(4) { null } }
}

/** Draws this content through a look; Natural costs nothing. */
internal fun Modifier.look(profile: Int): Modifier {
    val fx = lookEffects.getOrNull(profile) ?: return this
    return graphicsLayer { renderEffect = fx }
}
