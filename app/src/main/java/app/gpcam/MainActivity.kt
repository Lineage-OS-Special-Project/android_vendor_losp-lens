package app.gpcam

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "GPCam"

/** Another app asked for one photo or video (ACTION_IMAGE_CAPTURE / VIDEO_CAPTURE), to [output] if it gave one. */
internal class CaptureRequest(val video: Boolean, val output: Uri?)

/**
 * The camera, also as the phone's system camera: opened from the launcher, for photos or video (STILL_IMAGE_CAMERA,
 * VIDEO_CAMERA), from the lock screen (the _SECURE actions: shown over it, no unlock), or by another app that wants one
 * photo or video back.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val action = intent?.action
        val secure =
            action == MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE ||
                action == MediaStore.ACTION_IMAGE_CAPTURE_SECURE
        if (secure) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val request =
            when (action) {
                MediaStore.ACTION_IMAGE_CAPTURE,
                MediaStore.ACTION_IMAGE_CAPTURE_SECURE -> CaptureRequest(false, outputUri())
                MediaStore.ACTION_VIDEO_CAPTURE -> CaptureRequest(true, outputUri())
                else -> null
            }
        val video = action == MediaStore.INTENT_ACTION_VIDEO_CAMERA || request?.video == true
        Log.i(
            TAG,
            "opened action=$action secure=$secure request=${request?.let { if (it.video) "video" else "photo" }} output=${request?.output != null}",
        )
        setContent {
            GpTheme {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    PermissionGate(video, request) { uri -> if (request != null) deliver(request, uri) }
                }
            }
        }
    }

    private fun outputUri(): Uri? = intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java)

    /**
     * Gives the saved photo or video to the app that asked, then closes. With an output it is written there and the
     * gallery keeps no copy (it was taken for that app); without one a photo goes back as a small picture and a video
     * as its address.
     */
    private fun deliver(request: CaptureRequest, saved: Uri) {
        lifecycleScope.launch {
            val data =
                withContext(Dispatchers.IO) {
                    runCatching {
                        val out = request.output
                        when {
                            out != null -> {
                                val sink =
                                    runCatching { contentResolver.openOutputStream(out, "wt") }.getOrNull()
                                        ?: contentResolver.openOutputStream(out, "w")
                                        ?: error("no output stream")
                                sink.use { o ->
                                    (contentResolver.openInputStream(saved) ?: error("saved file gone")).use {
                                        it.copyTo(o)
                                    }
                                }
                                contentResolver.delete(saved, null, null)
                                if (request.video) Intent().setData(out) else Intent()
                            }
                            request.video -> Intent().setData(saved).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            else -> Intent().putExtra("data", thumbnailOf(saved))
                        }
                    }
                        .onFailure { Log.e(TAG, "capture request not delivered", it) }
                        .getOrNull()
                }
            Log.i(
                TAG,
                "capture request ${if (data != null) "delivered" else "failed"} video=${request.video} output=${request.output != null}",
            )
            setResult(if (data != null) RESULT_OK else RESULT_CANCELED, data)
            finish()
        }
    }

    /** The photo upright, at most 320 px a side: small enough to travel inside the result. */
    private fun thumbnailOf(uri: Uri) =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
            val k = maxOf(info.size.width, info.size.height) / 320f
            if (k > 1f) d.setTargetSize((info.size.width / k).toInt(), (info.size.height / k).toInt())
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
}

@Composable
private fun PermissionGate(video: Boolean, request: CaptureRequest?, onCaptured: (Uri) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    fun has() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(has()) }
    var asked by remember { mutableStateOf(false) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            granted = it
            asked = true
        }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
    // Back from the system settings with the camera allowed there.
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME && !granted && has()) granted = true
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    if (granted) {
        CameraScreen(startVideo = video, capture = request, onCaptured = onCaptured)
    } else {
        val accent = MaterialTheme.colorScheme.primary
        val onAccent = MaterialTheme.colorScheme.onPrimary
        val tile = RoundedCornerShape(22.dp)
        Box(Modifier.fillMaxSize()) {
            Canvas(Modifier.fillMaxSize()) { lospStreaks(accent) }
            Column(
                Modifier.align(Alignment.Center).padding(36.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.size(72.dp)
                        .dropShadow(tile, Shadow(radius = 20.dp, color = accent, alpha = 0.45f))
                        .clip(tile)
                        .background(accent),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Outlined.PhotoCamera, null, tint = onAccent, modifier = Modifier.size(36.dp))
                }
                Text(
                    "CAMERA ACCESS",
                    color = accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.7.sp,
                    modifier = Modifier.padding(top = 28.dp),
                )
                Text(
                    "Ready when you are",
                    color = Color.White,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Text(
                    "Allow the camera to take photos and videos.",
                    color = Color.White.copy(alpha = 0.7f),
                    fontSize = 15.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 10.dp),
                )
                Text(
                    "Allow camera",
                    color = onAccent,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier =
                        Modifier.padding(top = 30.dp)
                            .clip(RoundedCornerShape(50))
                            .background(accent)
                            .clickable {
                                val act = context as? Activity
                                // Once Android stops asking, only the app's settings page can allow it.
                                if (
                                    asked &&
                                        act != null &&
                                        !act.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
                                ) {
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                Uri.fromParts("package", context.packageName, null),
                                            )
                                        )
                                    }
                                } else {
                                    launcher.launch(Manifest.permission.CAMERA)
                                }
                            }
                            .padding(horizontal = 30.dp, vertical = 14.dp),
                )
            }
        }
    }
}
