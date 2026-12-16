package app.gpcam

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal data class Profile(val name: String)

/** The looks applied to every photo (native profile.cpp); Looks.kt shows them live on screen. Index = profile id. */
internal val Profiles = listOf(Profile("Natural"), Profile("Natural+"), Profile("Punchy"), Profile("Mono"))

/** Screen choices: grid and haptics are kept between launches, the self-timer only while the app is open. */
@Stable
class UiPrefs(context: Context) {
    private val sp = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
    private var gridOn by mutableStateOf(sp.getBoolean("grid", false))
    private var hapticsOn by mutableStateOf(sp.getBoolean("haptics", true))
    var timer by mutableIntStateOf(0)
    var grid: Boolean
        get() = gridOn
        set(v) {
            gridOn = v
            sp.edit().putBoolean("grid", v).apply()
        }

    var haptics: Boolean
        get() = hapticsOn
        set(v) {
            hapticsOn = v
            sp.edit().putBoolean("haptics", v).apply()
        }

    fun nextTimer() {
        timer =
            when (timer) {
                0 -> 3
                3 -> 10
                else -> 0
            }
    }
}

/** What the next photo or video will be, in one line for the settings page. */
internal fun cameraInfo(s: CamState, ring: Int): String =
    when {
        s.video -> if (s.videoInfo.isNotEmpty()) "Video: ${s.videoInfo}" else "Video"
        s.back && s.ultraHdr -> "Ultra HDR, zero-leak save"
        s.nightVendor -> "The phone's own Night, zero-leak save"
        s.ownRaw && s.night -> "GPCam Night ($ring-frame long-exposure RAW merge), Ultra HDR"
        !s.ownRaw -> "JPEG, zero-leak save"
        else -> "GPCam HDR+ ($ring-frame RAW merge), Ultra HDR"
    }
