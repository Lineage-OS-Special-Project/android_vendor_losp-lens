package app.gpcam

import android.app.ActivityManager
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.featuregroup.GroupableFeature
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.GroupableFeatures
import androidx.camera.video.HighSpeedVideoSessionConfig
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.RecordingStats
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.round
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "GPCam"

/** Back shots allowed to wait for processing at once (each holds only its JPEG bytes, ~4 MB). */
private const val MAX_INFLIGHT = 4
/** Our engine's digital zoom: up to this many times the longest lens. */
private const val OWN_MAX_CROP = 3f
/** Longest the shutter waits for auto exposure to settle before taking the photo anyway. */
private const val AE_SETTLE_MAX_MS = 300L
/** Night engines: the phone's own Night as Ultra HDR, the same at its largest plain-JPEG size, GPCam's own merge. */
const val NIGHT_GOOGLE_HDR = 0
const val NIGHT_GOOGLE_MAX = 1
const val NIGHT_OWN = 2

/** A lens of the back camera the photo can be locked to: its camera id and zoom ratio against the main lens. */
data class LensChoice(val id: String, val ratio: Float)

val PROFILE_NAMES = listOf("Natural", "Natural+", "Punchy", "Mono")

/**
 * Video choices for one camera, as values the camera itself reports. res: 0 auto, else the short side in pixels (2160,
 * 1080, 720...). fps: 0 auto, else a fixed rate (24, 30, 60...). hdr: 0 auto, else one of the HDR_* codes. Auto lets
 * the phone pick its best supported combination.
 */
data class VideoPrefs(val res: Int = 0, val fps: Int = 0, val hdr: Int = 0)

/** Live exposure of the viewfinder (Neon readout); 0 = not known. */
data class Exposure(val iso: Int = 0, val expNs: Long = 0L, val aperture: Float = 0f, val focal35: Int = 0)

/** While recording: microphone level 0..1 and the minutes the free storage still holds (-1 = not known yet). */
data class RecMeter(val level: Float = 0f, val minutesLeft: Int = -1)

const val HDR_SDR = 1
const val HDR_HLG = 2
const val HDR_HDR10 = 3
const val HDR_HDR10_PLUS = 4
const val HDR_DV10 = 5
const val HDR_DV8 = 6

/**
 * What the current camera can record, read from the camera and the encoders: every resolution, frame rate and dynamic
 * range it reports, and which of them work with the other current choices.
 */
data class VideoOpts(
    val res: List<Int> = emptyList(),
    val resOk: Set<Int> = emptySet(),
    val fps: List<Int> = emptyList(),
    val fpsOk: Set<Int> = emptySet(),
    val hdr: List<Int> = emptyList(),
    val hdrOk: Set<Int> = emptySet(),
    /** What Auto resolved to on the bound session: short side, fps, HDR code. */
    val now: VideoPrefs = VideoPrefs(),
)

data class CamState(
    val back: Boolean = true,
    val ultraHdr: Boolean = false,
    val busy: Boolean = false,
    val message: String = "",
    val thumb: Bitmap? = null,
    /** One-time colour calibration: asked for this camera (card shown), and its progress while running. */
    val calAsk: Boolean = false,
    val calProgress: String? = null,
    val calHint: String = "",
    /** Presses of the shutter: the viewfinder's fly-to-thumbnail plays once per shot, not per thumbnail update. */
    val shots: Int = 0,
    val processing: Int = 0,
    val zoom: Float = 1f,
    val zoomMin: Float = 1f,
    val zoomMax: Float = 1f,
    val lastUri: Uri? = null,
    val profile: Int = 0,
    val portrait: Boolean = false,
    /** Portrait is running on the phone maker's own Bokeh pipeline (CameraX extension). */
    val bokeh: Boolean = false,
    /** The camera reports the subject is closer than the lens can focus (Portrait shows a hint). */
    val tooClose: Boolean = false,
    /** Portrait video subject tracking: 0 none, 1 locking, 2 locked on the tapped subject, 3 lost. */
    val track: Int = 0,
    /** Physical telephoto camera id behind the logical back camera, if the phone has one. */
    val teleId: String? = null,
    /** Portrait is shooting through the physical telephoto lens. */
    val tele: Boolean = false,
    /** Zoom ratio of the telephoto lens relative to the main lens, as the camera's optics give it. */
    val teleRatio: Float = 5f,
    /** Lenses the user can lock a photo to (back camera, two or more), widest first. */
    val lensChoices: List<LensChoice> = emptyList(),
    /** The locked lens (camera id), or null: AUTO, the phone picks the lens for the zoom. */
    val lensLock: String? = null,
    /** Zoom ring detents: the real lenses of the bound camera, as zoom ratios relative to the main lens. */
    val lensStops: List<Float> = listOf(1f),
    /**
     * Back camera id bound for the current zoom on phones that list every lens as its own camera; null = the main one.
     */
    val lensId: String? = null,
    /** The phone has a fixed-focus close-up (macro) lens; it is offered as its own toggle, not on the ring. */
    val hasMacro: Boolean = false,
    val macro: Boolean = false,
    /** The front camera gives RAW, so it runs GPCam's own multi-frame merge; without RAW it runs on CameraX. */
    val frontRaw: Boolean = true,
    /** Night mode is on; nightVendor = the phone's own Night (camera extension) runs it. */
    val night: Boolean = false,
    val nightVendor: Boolean = false,
    /** Long exposure is offered (our Night, phone on a support, dark scene) / picked by the user. */
    val longAvail: Boolean = false,
    val longExposure: Boolean = false,
    /** Night is offered: the phone has its own Night or a RAW camera on this side for ours. */
    val canNight: Boolean = true,
    /** Night engines this camera really offers (id to label with megapixels), and the one in use. */
    val nightOpts: List<Pair<Int, String>> = emptyList(),
    val nightOpt: Int = NIGHT_GOOGLE_HDR,
    /** Portrait is offered: the phone has its own Bokeh, or LOSP Lens Engine is installed for ours. */
    val canPortrait: Boolean = true,
    /** The viewfinder runs on our own RAW engine (front HDR+ or our Night), not CameraX. */
    val ownRaw: Boolean = false,
    /** Back camera Photo at 1x through our own burst (FrontZsl.photoBurst); other zooms use CameraX. */
    val photoIsp: Boolean = false,
    /** Our engine: digital zoom on the bound lens (zoom / lens ratio), on the viewfinder and the photo. */
    val ownCrop: Float = 1f,
    /** Our engine: the back lens bound (LensChoice id), null for the main camera. */
    val ownLens: String? = null,
    /**
     * A slow capture on screen: 1 = hold still, 2 = processing. Times are SystemClock.elapsedRealtime; waitEnd 0 =
     * length not known yet. waitProgress 0-100 from the phone, or -1.
     */
    val wait: Int = 0,
    val waitStart: Long = 0L,
    val waitEnd: Long = 0L,
    val waitProgress: Int = -1,
    /** Portrait video blur is really running (the camera advertises BOKEH_CONTINUOUS). */
    val videoBokeh: Boolean = false,
    /** Video modes the current camera really has (the screen shows only these). */
    val canVideoPortrait: Boolean = true,
    val canSlowMo: Boolean = true,
    val canPan: Boolean = true,
    val video: Boolean = false,
    /** Video Portrait mode: background blur while recording. */
    val videoPortrait: Boolean = false,
    /** Slow Motion video: a constrained high-speed session, encoded for slow playback. */
    val slowMo: Boolean = false,
    /** Slow Motion capture rate: 0 = the camera's fastest, else 120 or 240. */
    val slowFps: Int = 0,
    /** Time Lapse: records 1080p30, then keeps one frame in tlSpeed and plays it back at 30 fps. */
    val timeLapse: Boolean = false,
    /** Pan: 1080p60 with stabilization, played back at half speed for smooth, slow camera moves. */
    val pan: Boolean = false,
    val tlSpeed: Int = 10,
    val recording: Boolean = false,
    val recSeconds: Int = 0,
    /** The running recording is paused (Video and Portrait video). */
    val paused: Boolean = false,
    /** What the bound video stream really is, e.g. "4K · 60 fps · HDR". */
    val videoInfo: String = "",
    /** The current camera's video choices, and which non-auto ones it can run with the others. */
    val videoPrefs: VideoPrefs = VideoPrefs(),
    val videoAvail: Set<String> = emptySet(),
    val videoOpts: VideoOpts = VideoOpts(),
    /**
     * Photo flash: 0 off, 1 auto, 2 on. Video uses the torch instead. Shown only when the bound camera has a flash
     * unit.
     */
    val flash: Int = 0,
    val torch: Boolean = false,
    val hasFlash: Boolean = false,
    /** Bumped when the user changes a video choice, so the screen rebinds once. */
    val videoRev: Int = 0,
)

/**
 * Pixel vendor keys (com.google.android.camera.experimental2025 on the phone, the same keys Pixel Camera's "Macro
 * Focus" uses). afMacroMode 0 keeps the HAL from switching the logical back camera to the ultrawide when the subject
 * gets close; bObjectTooClose reports the main lens cannot focus that close. Phones without them ignore the request key
 * and never send the result.
 */
private val AF_MACRO_MODE =
    CaptureRequest.Key("com.google.pixel.experimental2022.afMacroMode", Byte::class.javaObjectType)
/**
 * Portrait video blur strength on Pixels, 0-100 (Pixel Camera's slider; it sent 75), Float, from the phone's
 * com.google.android.camera.experimental2025 library. The blur itself is Android's public
 * CONTROL_EXTENDED_SCENE_MODE_BOKEH_CONTINUOUS, which the camera advertises with a maximum stream size (1920x1080 on
 * Pixel 10 Pro): any bigger stream and the HAL renders no blur.
 */
private val VIDEO_BOKEH_LEVEL =
    CaptureRequest.Key("com.google.pixel.experimental2023.videoBokehBlurLevel", Float::class.javaObjectType)
private val VIDEO_BOKEH_LEVEL_RESULT =
    CaptureResult.Key("com.google.pixel.experimental2023.videoBokehBlurLevel", Float::class.javaObjectType)
/**
 * Session keys Pixel Camera sets for its Portrait video (camera service dump while it ran): the HAL renders
 * BOKEH_CONTINUOUS only for a session marked as the first-party camera app, with look-ahead EIS. Both are listed in the
 * camera's availableSessionKeys; other phones ignore them.
 */
private val IS_CAMERA_APP_1P = CaptureRequest.Key("com.google.internal.IsCameraApp1P", Byte::class.javaObjectType)
private val LOOKAHEAD_EIS =
    CaptureRequest.Key("com.google.pixel.experimental2021.lookaheadEisMode", Byte::class.javaObjectType)
/**
 * Pixel HAL subject tracking from a touch (experimental2024 roi_track; the camera advertises
 * enableHalTouchRoiTracking). Handshake as Pixel Camera runs it: STOP (2) ends the previous track, START (1) with AF/AE
 * regions around the tap locks onto the subject, then UPDATE (3) with the same regions on every request keeps it
 * following; the HAL moves focus itself. Each step advances when the result echoes the trigger. The tracked box and its
 * confidence come back in the results.
 */
private const val TRACK_START = 1
private const val TRACK_STOP = 2
private const val TRACK_UPDATE = 3
private val ROI_TRACK_AF =
    CaptureRequest.Key("com.google.pixel.experimental2024.roi_track.trigger_af", Int::class.javaObjectType)
private val ROI_TRACK_AE =
    CaptureRequest.Key("com.google.pixel.experimental2024.roi_track.trigger_ae", Int::class.javaObjectType)
/** Where the HAL's autofocus is aiming, sensor pixels (left, top, right, bottom, valid). */
private val AF_TARGET_FOCUS_ROI =
    CaptureResult.Key("com.google.pixel.experimental2025.afTargetFocusRoi", IntArray::class.java)
private val ROI_TRACK_AF_RESULT =
    CaptureResult.Key("com.google.pixel.experimental2024.roi_track.trigger_af", Int::class.javaObjectType)
private val ROI_TRACK_DATA =
    CaptureResult.Key("com.google.pixel.experimental2024.hal_roi_tracking_data", IntArray::class.java)
private val ROI_TRACK_CONFIDENCE =
    CaptureResult.Key("com.google.pixel.experimental2024.roiTrackConfidence", Int::class.javaObjectType)
private val OBJECT_TOO_CLOSE =
    CaptureResult.Key("com.google.pixel.experimental2018.af.bObjectTooClose", Byte::class.javaObjectType)

/**
 * Binds CameraX (preview + still capture) and turns each capture into a clean gallery photo.
 *
 * Ultra HDR: requested on the back camera whenever the HAL offers JPEG_R. The front camera stays plain JPEG for now:
 * its HAL JPEG_R shows mosaic artifacts on the Pixel 10 Pro (verified 2026-12-03); our own multi-frame merge will
 * replace it later. No ViewPort is set, so the HAL image is never cropped and the gain map always matches.
 */
/**
 * Shots in processing outlive the screen: a scope of the whole process (with ProcessingService keeping the process
 * running), not the view model's, which ends when the screen is closed for good. One processing thread for the process:
 * a screen opened again never merges a second burst alongside.
 */
private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val processDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

/** Shots taken and not saved yet, across screens. */
private val pending = AtomicInteger(0)

/** Front RAW bursts waiting (each holds its RAW frames, so fewer are allowed than back shots). */
private val frontPending = AtomicInteger(0)

/** Native memory the last burst held (its frames), to size the queue; 0 before the first. */
@Volatile private var lastBurstBytes = 0L

class CameraEngine(app: Application) : AndroidViewModel(app) {
    init {
        if (BuildConfig.RAW_DUMP) NativePipeline.dumpDir = app.getExternalFilesDir("rawdump")
    }

    private val _state = MutableStateFlow(CamState())
    val state: StateFlow<CamState> = _state

    private val _surfaceRequest = MutableStateFlow<SurfaceRequest?>(null)
    val surfaceRequest: StateFlow<SurfaceRequest?> = _surfaceRequest

    private val _saved = MutableSharedFlow<Uri>(extraBufferCapacity = 4)

    /** Each photo or video once it is final (a postview does not count): a capture request takes the first. */
    val saved: SharedFlow<Uri> = _saved

    private val _exposure = MutableStateFlow(Exposure())
    val exposure: StateFlow<Exposure> = _exposure
    private val _recMeter = MutableStateFlow(RecMeter())
    val recMeter: StateFlow<RecMeter> = _recMeter
    @Volatile private var exposureAt = 0L
    private val focal35 = ConcurrentHashMap<String, Float>()

    /** Readout of a viewfinder frame, four times a second at most. */
    private fun publishExposure(r: CaptureResult, cameraId: String?, chars: () -> CC?) {
        val t = SystemClock.elapsedRealtime()
        if (t - exposureAt < 250) return
        exposureAt = t
        val eq = cameraId?.let { id -> focal35.getOrPut(id) { chars()?.let { equivalentFocal(it) } ?: 0f } } ?: 0f
        _exposure.value =
            Exposure(
                iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                expNs = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                aperture = r.get(CaptureResult.LENS_APERTURE) ?: 0f,
                focal35 = round(eq * (r.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f)).toInt(),
            )
    }

    /** 35 mm-equivalent focal length of a camera's (main) lens, from its sensor diagonal. */
    private fun equivalentFocal(c: CC): Float {
        val f = c.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val s = c.get(CC.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        val diag = hypot(s.width, s.height)
        return if (diag > 0f) f * 43.27f / diag else 0f
    }

    private var freeAt = 0L
    private var freeBytes = 0L

    /** Microphone level, and the minutes the free storage still holds at the bitrate recorded so far. */
    private fun meter(st: RecordingStats) {
        val amp = runCatching { st.audioStats.audioAmplitude }.getOrDefault(0.0)
        val t = SystemClock.elapsedRealtime()
        if (t - freeAt > 2000) {
            freeAt = t
            freeBytes =
                runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(0L)
        }
        val secs = st.recordedDurationNanos / 1e9
        val rate = if (secs > 2) st.numBytesRecorded / secs else 0.0
        val left = if (rate > 0 && freeBytes > 0) (freeBytes / rate / 60).toInt() else -1
        val level = amp.toFloat().coerceIn(0f, 1f)
        val cur = _recMeter.value
        if (left != cur.minutesLeft || abs(level - cur.level) > 0.02f) _recMeter.value = RecMeter(level, left)
    }

    val front =
        FrontZsl(app).apply {
            onResult = { r, id, chars -> publishExposure(r, id) { chars } }
            onLongAvail = { a -> _state.update { it.copy(longAvail = a) } }
            // Our Night saves Ultra HDR only from RAW; from the phone's processed YUV frames it is plain JPEG.
            onNightSource = { hdr -> _state.update { if (it.ownRaw && it.night) it.copy(ultraHdr = hdr) else it } }
            onPhotoReady = { cam ->
                calCamera = cam
                if (!ColorCal.isDone(app, cam) && cam !in calLater) _state.update { it.copy(calAsk = true) }
            }
        }

    /** Camera whose Photo viewfinder is live, and cameras the owner said "later" to (this run only). */
    @Volatile private var calCamera: String? = null
    private val calLater = Collections.synchronizedSet(HashSet<String>())

    fun startColourCal() {
        _state.update {
            it.copy(calAsk = false, calProgress = "1 of 3 · RED", calHint = "Point at something RED and hold still.")
        }
        front.calibrateColours(
            onStep = { n, hint ->
                _state.update {
                    it.copy(
                        calProgress =
                            "${minOf(n + 1, CAL_NAMES.size)} of ${CAL_NAMES.size} · ${CAL_NAMES[minOf(n, CAL_NAMES.lastIndex)].uppercase()}",
                        calHint = hint,
                    )
                }
            },
            onDone = { o -> _state.update { it.copy(calProgress = null, message = o.text) } },
        )
    }

    fun laterColourCal() {
        calCamera?.let { calLater += it }
        _state.update { it.copy(calAsk = false) }
    }

    /** Settings: calibrate this camera's colours again. */
    fun redoColourCal() {
        val cam = calCamera ?: return
        ColorCal.reset(getApplication(), cam)
        calLater -= cam
        _state.update { it.copy(calAsk = true) }
    }

    /**
     * The Night engines this camera offers, each labelled with what it saves: the phone's own Night (camera extension)
     * as Ultra HDR and, when the extension gives clearly more pixels as plain JPEG, also that; and GPCam's own burst
     * merge at the sensor's full RAW size. Read from the camera every time, never a fixed list.
     */
    private fun nightOptions(
        p: ProcessCameraProvider,
        back: Boolean,
        vNight: Boolean,
        ownNight: Boolean,
    ): List<Pair<Int, String>> {
        fun area(s: Size) = s.width.toLong() * s.height
        fun mp(s: Size) = (area(s) / 1e6).let { if (it < 10) "%.1f MP".format(it) else "%.0f MP".format(it) }
        fun largest(sizes: List<Size>?) =
            sizes
                .orEmpty()
                .let { l -> l.filter { it.width * 3 == it.height * 4 }.ifEmpty { l } }
                .maxByOrNull { area(it) }
        val out = ArrayList<Pair<Int, String>>()
        val mgr = getApplication<Application>().getSystemService(CameraManager::class.java)
        if (vNight)
            runCatching {
                val base = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                val id = Camera2CameraInfo.from(p.getCameraInfo(base)).cameraId
                val ec = mgr.getCameraExtensionCharacteristics(id)
                val ext = CameraExtensionCharacteristics.EXTENSION_NIGHT
                val jr = largest(runCatching { ec.getExtensionSupportedSizes(ext, ImageFormat.JPEG_R) }.getOrNull())
                val j = largest(runCatching { ec.getExtensionSupportedSizes(ext, ImageFormat.JPEG) }.getOrNull())
                Log.i(TAG, "night extension camera=$id jpeg=$j jpegR=$jr")
                if (jr != null) out += NIGHT_GOOGLE_HDR to "Google · Ultra HDR · ${mp(jr)}"
                if (j != null && (jr == null || area(j) > area(jr) * 6 / 5))
                    out += NIGHT_GOOGLE_MAX to "Google · ${mp(j)}"
            }
                .onFailure { Log.w(TAG, "night extension sizes unreadable: ${it.message}") }
        if (ownNight)
            runCatching {
                val id = (if (back) front.backRawId else front.rawCameraId)!!
                val raw =
                    largest(
                        mgr.getCameraCharacteristics(id)
                            .get(CC.SCALER_STREAM_CONFIGURATION_MAP)
                            ?.getOutputSizes(ImageFormat.RAW_SENSOR)
                            ?.toList()
                    )
                out += NIGHT_OWN to "GPCam · ${raw?.let { mp(it) } ?: "RAW"}"
            }
        return out
    }

    /** Next Night engine this camera offers; remembered for the next time Night opens. */
    fun cycleNight() {
        val s = _state.value
        if (s.busy || s.nightOpts.size < 2) return
        val i = s.nightOpts.indexOfFirst { it.first == s.nightOpt }
        val next = s.nightOpts[(i + 1) % s.nightOpts.size].first
        prefs.edit().putInt("night_engine", next).apply()
        _state.update { it.copy(nightOpt = next) }
        rebindAfter()
    }

    fun toggleLong() {
        val on = !_state.value.longExposure
        front.longExposure = on
        _state.update { it.copy(longExposure = on) }
    }

    init {
        runCatching {
            val mgr = app.getSystemService(CameraManager::class.java)
            for (id in mgr.cameraIdList) {
                val ext = mgr.getCameraExtensionCharacteristics(id)
                val names =
                    ext.supportedExtensions.map {
                        when (it) {
                            CameraExtensionCharacteristics.EXTENSION_AUTOMATIC -> "AUTO"
                            CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH -> "FACE_RETOUCH"
                            CameraExtensionCharacteristics.EXTENSION_BOKEH -> "BOKEH"
                            CameraExtensionCharacteristics.EXTENSION_HDR -> "HDR"
                            CameraExtensionCharacteristics.EXTENSION_NIGHT -> "NIGHT"
                            else -> "ext$it"
                        }
                    }
                Log.i(TAG, "camera $id extensions=$names")
            }
        }
            .onFailure { Log.w(TAG, "extension query failed: ${it.message}") }
    }

    private val captureExecutor = Executors.newSingleThreadExecutor()
    private val captureDispatcher = captureExecutor.asCoroutineDispatcher()

    private var provider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    // The screen stays portrait, so the HAL photo takes its rotation from how the phone is held
    // (2026-12-15 Pixel: landscape shots in Photo and Google Night were saved standing up).
    @Volatile private var heldRotation = Surface.ROTATION_0
    private val held =
        object : OrientationEventListener(app) {
                override fun onOrientationChanged(o: Int) {
                    if (o == ORIENTATION_UNKNOWN) return
                    heldRotation =
                        when (o) {
                            in 45 until 135 -> Surface.ROTATION_270
                            in 135 until 225 -> Surface.ROTATION_180
                            in 225 until 315 -> Surface.ROTATION_90
                            else -> Surface.ROTATION_0
                        }
                }
            }
            .also { it.enable() }
    private var camera: Camera? = null

    private val ratio43 = AspectRatioStrategy(AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO)

    @Volatile private var activeLens: String? = null
    @Volatile private var activeStreams: Set<String> = emptySet()

    /** Auto-exposure state of the newest preview frame and when it arrived (elapsedRealtime ms). */
    @Volatile private var previewAe: Int? = null
    @Volatile private var previewAeAt = 0L

    private val previewResults =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                if (SystemClock.elapsedRealtime() - exposureAt >= 250) {
                    camera?.let { cam ->
                        val id = runCatching { Camera2CameraInfo.from(cam.cameraInfo).cameraId }.getOrNull()
                        publishExposure(result, id) {
                            id?.let {
                                runCatching {
                                    getApplication<Application>()
                                        .getSystemService(CameraManager::class.java)
                                        .getCameraCharacteristics(it)
                                }
                                    .getOrNull()
                            }
                        }
                    }
                }
                previewAe = result.get(CaptureResult.CONTROL_AE_STATE)
                previewAeAt = SystemClock.elapsedRealtime()
                val lens = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                val physical = result.physicalCameraTotalResults
                if (lens != activeLens || physical.keys != activeStreams) {
                    activeLens = lens
                    activeStreams = physical.keys.toSet()
                    val streams = physical.keys.sorted().joinToString(",")
                    val phys = physical.values.firstOrNull() ?: result
                    Log.i(
                        TAG,
                        "active lens=$lens physicalStreams=[$streams] ois=${phys.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)} exp=${phys.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { it / 1000 }}us iso=${phys.get(CaptureResult.SENSOR_SENSITIVITY)} portrait=${_state.value.portrait} videoPortrait=${_state.value.videoPortrait} tele=${_state.value.tele} zoom=${result.get(CaptureResult.CONTROL_ZOOM_RATIO)}",
                    )
                }
                val st = _state.value
                if (st.video) {
                    val lvl = runCatching { result.get(VIDEO_BOKEH_LEVEL_RESULT) }.getOrNull()
                    if (lvl != lastBokeh) {
                        lastBokeh = lvl
                        Log.i(
                            TAG,
                            "video bokeh result level=$lvl requested=${if (st.videoPortrait) bokehLevel else 0f} portrait=${st.videoPortrait}",
                        )
                    }
                }
                if (st.video && st.videoBokeh) {
                    val t = SystemClock.elapsedRealtime()
                    if (t - lastRateLog > 2000) {
                        lastRateLog = t
                        Log.i(
                            TAG,
                            "portrait rate aeFps=${result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)} frameDuration=${result.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { it / 1000 }}us exp=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { it / 1000 }}us iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)}",
                        )
                    }
                    trackStep(result)
                }
                val close = runCatching { result.get(OBJECT_TOO_CLOSE) }.getOrNull()?.let { it.toInt() != 0 } ?: false
                if (close != st.tooClose) _state.update { it.copy(tooClose = close) }
            }
        }

    /** A preview whose stream comes from the given physical lens (Portrait 5x). */
    private fun telePreview(id: String) =
        Preview.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(ratio43)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(2016, 1512), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER)
                    )
                    .build()
            )
            .also { Camera2Interop.Extender(it).setPhysicalCameraId(id).setSessionCaptureCallback(previewResults) }
            .build()
            .apply { setSurfaceProvider { _surfaceRequest.value = it } }

    private val preview =
        Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio43).build())
            .also { Camera2Interop.Extender(it).setSessionCaptureCallback(previewResults) }
            .build()
            .apply { setSurfaceProvider { _surfaceRequest.value = it } }

    private var extensions: ExtensionsManager? = null

    /**
     * Portrait through the phone maker's own Bokeh pipeline (on Pixel: Google's portrait). The pipeline only blurs the
     * background; GPCam adds no model and touches no pixels itself.
     */
    private suspend fun extensionsOf(p: ProcessCameraProvider) =
        extensions
            ?: runCatching {
                withContext(Dispatchers.IO) { ExtensionsManager.getInstanceAsync(getApplication(), p).get() }
            }
                .onFailure { Log.e(TAG, "extensions manager failed", it) }
                .getOrNull()
                ?.also { extensions = it }

    private suspend fun vendorNight(p: ProcessCameraProvider, back: Boolean): Boolean =
        extensionsOf(p)?.let { ext ->
            runCatching {
                    ext.isExtensionAvailable(
                        if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA,
                        ExtensionMode.NIGHT,
                    )
                }
                .getOrDefault(false)
        } ?: false

    private suspend fun bindBokeh(
        p: ProcessCameraProvider,
        owner: LifecycleOwner,
        back: Boolean,
        mode: Int = ExtensionMode.BOKEH,
        /** Save Ultra HDR when the extension offers it; false = plain JPEG at the largest size. */
        ultra: Boolean = true,
    ): Boolean {
        val ext = extensionsOf(p) ?: return false
        val base = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val modes =
            mapOf(
                    "BOKEH" to ExtensionMode.BOKEH,
                    "NIGHT" to ExtensionMode.NIGHT,
                    "HDR" to ExtensionMode.HDR,
                    "FACE_RETOUCH" to ExtensionMode.FACE_RETOUCH,
                    "AUTO" to ExtensionMode.AUTO,
                )
                .filter { ext.isExtensionAvailable(base, it.value) }
                .keys
        Log.i(TAG, "extensions back=$back available=$modes")
        if (!ext.isExtensionAvailable(base, mode)) return false
        val selector = ext.getExtensionEnabledCameraSelector(base, mode)
        val formats = ImageCapture.getImageCaptureCapabilities(p.getCameraInfo(selector)).supportedOutputFormats
        val ultraHdr = ultra && ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR in formats
        val capture =
            ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setJpegQuality(100)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(ratio43)
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .build()
                )
                .apply { if (ultraHdr) setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR) }
                .build()
        p.unbindAll()
        val cam =
            runCatching { p.bindToLifecycle(owner, selector, preview, capture) }
                .onFailure { Log.e(TAG, "bokeh bind failed", it) }
                .getOrNull() ?: return false
        camera = cam
        imageCapture = capture
        val zs = cam.cameraInfo.zoomState.value
        cam.cameraControl.setZoomRatio(1f)
        val night = mode == ExtensionMode.NIGHT
        Log.i(
            TAG,
            "bound ${if (night) "Night" else "portrait via Bokeh"} extension back=$back ultraHdr=$ultraHdr formats=$formats res=${capture.resolutionInfo?.resolution}",
        )
        _state.update {
            it.copy(
                bokeh = !night,
                nightVendor = night,
                ownRaw = false,
                ultraHdr = ultraHdr,
                zoom = 1f,
                zoomMin = zs?.minZoomRatio ?: 1f,
                zoomMax = zs?.maxZoomRatio ?: 1f,
                lensStops = stopsFor(cam.cameraInfo, zs?.minZoomRatio ?: 1f, zs?.maxZoomRatio ?: 1f),
            )
        }
        return true
    }

    private var owner: LifecycleOwner? = null
    private var rebind: Job? = null

    /** Binds the camera again after [delayMs], replacing a rebind still waiting. */
    private fun rebindAfter(delayMs: Long = 0L) {
        rebind?.cancel()
        rebind = viewModelScope.launch {
            if (delayMs > 0) delay(delayMs)
            owner?.let { bind(it) }
        }
    }

    /**
     * Field of view of one camera as a number (active sensor diagonal over focal length, both mm): the ratio of two of
     * them is the zoom one lens gives over the other. SENSOR_INFO_PHYSICAL_SIZE covers the whole pixel array; some
     * phones (Poco X3 NFC) report a binned active array inside a full-resolution pixel array, so only the active share
     * of the sensor counts.
     */
    private fun fovOf(c: Camera2CameraInfo): Float? {
        val f =
            c.getCameraCharacteristic(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.takeIf { it > 0f }
                ?: return null
        val size = c.getCameraCharacteristic(CC.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val px = c.getCameraCharacteristic(CC.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return null
        val act = c.getCameraCharacteristic(CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val w = size.width * minOf(1f, act.width().toFloat() / px.width)
        val h = size.height * minOf(1f, act.height().toFloat() / px.height)
        return hypot(w, h) / f
    }

    /** A lens ratio as people read it on a zoom ring: 0.6, 1, 2, 5. */
    private fun niceRatio(r: Float): Float =
        when {
            r < 0.95f -> round(r * 10f) / 10f
            r < 1.1f -> 1f
            else -> round(r).coerceAtLeast(1f)
        }

    /** A back lens that is its own camera, with the zoom it gives relative to the main lens. */
    private class Lens(val info: CameraInfo, val cameraId: String, val ratio: Float)

    /** Back lenses that are separate cameras, the main one included at 1x, sorted by ratio. */
    private var lenses: List<Lens> = emptyList()
    private var macroLens: Lens? = null
    private var mainMaxZoom = 1f
    private var lensesFound = false
    /** Zoom the user asked for while the matching lens is being bound. */
    @Volatile private var pendingZoom: Float? = null

    /**
     * Reads every back camera the phone lists and keeps the ones that are real, different lenses. Phones like the Pixel
     * put all lenses behind one logical camera (zoom switches lenses by itself, nothing to do here); phones like the
     * Poco X3 NFC list each lens as its own camera, which the app then binds itself when the zoom crosses into its
     * range. Skipped: cameras that are not colour cameras (depth, monochrome), logical groups, exact duplicates of a
     * lens already taken (Xiaomi lists the main and front sensors twice), and anything without optics data. A
     * fixed-focus, lower-resolution lens with the main lens's view is the macro lens.
     */
    private fun discoverLenses(p: ProcessCameraProvider) {
        if (lensesFound) return
        lensesFound = true
        runCatching {
            val mainInfo = p.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)
            val main = Camera2CameraInfo.from(mainInfo)
            val ref = fovOf(main) ?: return
            mainMaxZoom =
                mainInfo.zoomState.value?.maxZoomRatio
                    ?: main.getCameraCharacteristic(CC.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                    ?: 1f
            if (mainInfo.physicalCameraInfos.size > 1) {
                Log.i(TAG, "back lenses: logical camera ${main.cameraId}, the HAL switches lenses with zoom")
                return
            }
            fun key(c: Camera2CameraInfo) =
                listOf(
                        c.getCameraCharacteristic(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList(),
                        c.getCameraCharacteristic(CC.SENSOR_INFO_PIXEL_ARRAY_SIZE),
                        c.getCameraCharacteristic(CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                        c.getCameraCharacteristic(CC.SENSOR_INFO_PHYSICAL_SIZE),
                    )
                    .toString()
            fun pixels(c: Camera2CameraInfo) =
                c.getCameraCharacteristic(CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { it.width().toLong() * it.height() }
                    ?: 0L
            val seen = mutableSetOf(key(main))
            val found = mutableListOf(Lens(mainInfo, main.cameraId, 1f))
            val notes = StringBuilder()
            for (info in p.availableCameraInfos) {
                if (info.lensFacing != CameraSelector.LENS_FACING_BACK) continue
                val c = Camera2CameraInfo.from(info)
                if (c.cameraId == main.cameraId) continue
                val caps = c.getCameraCharacteristic(CC.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                val fov = fovOf(c)
                val skip =
                    when {
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in caps ->
                            "not a colour camera"
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME in caps -> "monochrome"
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in caps -> "logical group"
                        !seen.add(key(c)) -> "duplicate"
                        fov == null -> "no optics data"
                        else -> null
                    }
                if (skip != null) {
                    notes.append(" ${c.cameraId}=skip($skip)")
                    continue
                }
                val ratio = ref / fov!!
                if (ratio in 0.8f..1.25f) {
                    val fixedFocus = (c.getCameraCharacteristic(CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) == 0f
                    if (fixedFocus && pixels(c) < pixels(main) / 2 && macroLens == null) {
                        macroLens = Lens(info, c.cameraId, ratio)
                        notes.append(" ${c.cameraId}=macro")
                    } else {
                        notes.append(" ${c.cameraId}=skip(same view as main)")
                    }
                    continue
                }
                found += Lens(info, c.cameraId, ratio)
                notes.append(" ${c.cameraId}=%.2fx".format(ratio))
            }
            lenses = found.sortedBy { it.ratio }
            Log.i(TAG, "back lenses main=${main.cameraId} maxZoom=$mainMaxZoom:$notes")
        }
            .onFailure { Log.e(TAG, "lens discovery failed", it) }
        _state.update { it.copy(hasMacro = macroLens != null) }
    }

    /** Ring detents for a bound camera: its physical lenses (logical camera) or the separate lenses. */
    private fun stopsFor(info: CameraInfo, zMin: Float, zMax: Float): List<Float> {
        val ref = fovOf(Camera2CameraInfo.from(info))
        val ratios =
            if (info.lensFacing != CameraSelector.LENS_FACING_BACK) {
                emptyList()
            } else if (info.physicalCameraInfos.size > 1 && ref != null) {
                physicalLenses(info).map { it.second }
            } else {
                lenses.map { it.ratio }
            }
        // Cameras that name no lenses of their own still say how far they zoom: a camera that
        // zooms out below 1x has a wider lens or sensor area behind it (the Pixel front camera
        // goes to 0.9x on its full sensor), and a back camera that reaches 2x gets a 2x detent.
        val named = ratios.map { niceRatio(it) }
        val wide =
            if (zMin < 0.95f && named.none { it < 0.95f }) listOf(niceRatio(zMin).coerceAtLeast(zMin)) else emptyList()
        val tele =
            if (info.lensFacing == CameraSelector.LENS_FACING_BACK && zMax >= 1.95f && named.none { it >= 1.4f })
                listOf(2f)
            else emptyList()
        return (named + wide + tele + 1f).filter { it >= zMin - 0.05f && it <= zMax + 0.01f }.distinct().sorted()
    }

    /**
     * The physical lenses of a logical camera with their zoom against the main lens, as the camera maker names it, and
     * whether the lens is only a centre crop of another one. Pixels list sensor crops as cameras of their own (same
     * focal length, half the sensor size: "2x" of the main, "10x" of the tele); a crop is named after its full lens (5x
     * tele -> 10x), not its own optics (which give 4.5x and 9x on a Pixel 10 Pro).
     */
    private fun physicalLenses(info: CameraInfo): List<Triple<Camera2CameraInfo, Float, Boolean>> {
        val ref = fovOf(Camera2CameraInfo.from(info)) ?: return emptyList()
        class P(val c2: Camera2CameraInfo, val ratio: Float, val focal: Float, val diag: Float)
        val ps =
            info.physicalCameraInfos.mapNotNull { pc ->
                val c2 = Camera2CameraInfo.from(pc)
                val fov = fovOf(c2) ?: return@mapNotNull null
                val focal =
                    c2.getCameraCharacteristic(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                        ?: return@mapNotNull null
                val size = c2.getCameraCharacteristic(CC.SENSOR_INFO_PHYSICAL_SIZE) ?: return@mapNotNull null
                P(c2, ref / fov, focal, hypot(size.width, size.height))
            }
        return ps.map { p ->
            val full = ps.filter { abs(it.focal - p.focal) < 0.01f }.maxBy { it.diag }
            if (full === p || full.diag < p.diag * 1.2f) Triple(p.c2, niceRatio(p.ratio), false)
            else Triple(p.c2, niceRatio(niceRatio(full.ratio) * full.diag / p.diag), true)
        }
    }

    /**
     * The back camera's telephoto physical lens (at least 2.5x the main lens), with its ratio and largest 4:3 still
     * size.
     */
    private fun findTele(p: ProcessCameraProvider): Triple<String, Float, Size?>? = runCatching {
        val info = p.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)
        val lenses = physicalLenses(info)
        Log.i(
            TAG,
            "back physical lenses ${lenses.joinToString { "${it.first.cameraId}:${it.second}x${if (it.third) "(crop)" else ""}" }}",
        )
        val (c2, ratio, _) = lenses.filter { !it.third && it.second >= 2.5f }.maxByOrNull { it.second } ?: return null
        val size =
            c2.getCameraCharacteristic(CC.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.JPEG)
                ?.filter { it.width * 3 == it.height * 4 }
                ?.maxByOrNull { it.width.toLong() * it.height }
        Triple(c2.cameraId, niceRatio(ratio), size)
    }
        .onFailure { Log.e(TAG, "tele lookup failed", it) }
        .getOrNull()

    private var teleSize: Size? = null

    /**
     * Lens selection: each real lens of the back camera once (crops of a bigger sensor left out), as separate camera
     * ids where the phone lists them, else as physical lenses of the logical camera.
     */
    private fun findLensChoices(p: ProcessCameraProvider) {
        runCatching {
            choicesSeparate = lenses.size > 1
            val list =
                if (choicesSeparate) {
                        lenses.map { LensChoice(it.cameraId, it.ratio) }
                    } else {
                        physicalLenses(p.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA))
                            .filter { !it.third }
                            .map { (c2, ratio, _) ->
                                physSizes[c2.cameraId] =
                                    c2.getCameraCharacteristic(CC.SCALER_STREAM_CONFIGURATION_MAP)
                                        ?.getOutputSizes(ImageFormat.JPEG)
                                        ?.filter { it.width * 3 == it.height * 4 }
                                        ?.maxByOrNull { it.width.toLong() * it.height }
                                LensChoice(c2.cameraId, ratio)
                            }
                    }
                    .distinctBy { it.ratio }
                    .sortedBy { it.ratio }
            val shown = if (list.size > 1) list else emptyList()
            Log.i(
                TAG,
                "lens choices separate=$choicesSeparate ${shown.joinToString { "${it.id}:${it.ratio}x size=${physSizes[it.id]}" }}",
            )
            _state.update { it.copy(lensChoices = shown) }
        }
            .onFailure { Log.e(TAG, "lens choices lookup failed", it) }
    }

    /** Rebinds our engine once the zoom has settled (never mid-drag); the lens is chosen again then. */
    private fun ownRebind(why: String) {
        rebind?.cancel()
        rebind = viewModelScope.launch {
            delay(300)
            val st = _state.value
            if (!st.portrait && ownLensFor(st.zoom)?.id == st.ownLens) {
                Log.i(TAG, "zoom settled at ${st.zoom} on the same lens: no rebind")
                _state.update {
                    it.copy(
                        ownCrop =
                            (st.zoom / (it.lensChoices.firstOrNull { l -> l.id == it.ownLens }?.ratio ?: 1f))
                                .coerceAtLeast(1f)
                    )
                }
                pendingZoom = null
                return@launch
            }
            Log.i(TAG, "own engine rebind: $why (zoom ${st.zoom})")
            pendingZoom = st.zoom
            owner?.let { bind(it) }
        }
    }

    /** The lens our engine uses for a zoom in AUTO: the longest lens the zoom has reached (main: null). */
    private fun ownLensFor(z: Float): LensChoice? {
        val ch = _state.value.lensChoices
        val l = ch.lastOrNull { it.ratio <= z + 0.01f } ?: ch.firstOrNull()
        return l?.takeIf { abs(it.ratio - 1f) >= 0.03f }
    }

    /** Back photo through our engine: picks the lens (macro, portrait, locked, or by zoom) and binds it. */
    private fun bindOwnBack(p: ProcessCameraProvider, lockC: LensChoice?) {
        val s = _state.value
        val ch = s.lensChoices
        val pz = pendingZoom
        pendingZoom = null
        val macro = s.macro && macroLens != null
        val teleId = s.teleId
        data class Pick(
            val lens: LensChoice?,
            val zoom: Float,
            val zMin: Float,
            val zMax: Float,
            val stops: List<Float>,
        )
        val pick =
            when {
                macro -> Pick(LensChoice(macroLens!!.cameraId, 1f), 1f, 1f, 1f, listOf(1f))
                s.portrait -> {
                    val tele = s.tele && teleId != null
                    Pick(
                        if (tele) LensChoice(teleId, s.teleRatio) else null,
                        if (tele) s.teleRatio else 1f,
                        1f,
                        if (teleId != null) s.teleRatio else 1f,
                        listOfNotNull(1f, s.teleRatio.takeIf { teleId != null }),
                    )
                }
                lockC != null ->
                    Pick(
                        lockC.takeIf { abs(it.ratio - 1f) >= 0.03f },
                        lockC.ratio,
                        lockC.ratio,
                        lockC.ratio,
                        listOf(lockC.ratio),
                    )
                else -> {
                    val lo = minOf(ch.firstOrNull()?.ratio ?: 1f, 1f)
                    val hi = maxOf((ch.lastOrNull()?.ratio ?: 1f) * OWN_MAX_CROP, 2f)
                    val z = (pz ?: s.zoom).coerceIn(lo, hi)
                    val last = ch.lastOrNull()?.ratio ?: 1f
                    val stops =
                        (ch.map { it.ratio } + 1f + 2f + (if (last >= 2f) listOf(last * 2f) else emptyList()))
                            .filter { it in lo - 0.01f..hi + 0.01f }
                            .distinct()
                            .sorted()
                    Pick(ownLensFor(z), z, lo, hi, stops)
                }
            }
        val lens = pick.lens
        val lensRatio = lens?.ratio ?: 1f
        val crop = (pick.zoom / lensRatio).coerceAtLeast(1f)
        val separate = macro || choicesSeparate
        p.unbindAll()
        imageCapture = null
        camera = null
        front.configure(
            back = true,
            night = false,
            lensOpen = lens?.id?.takeIf { separate },
            lensPhysical = lens?.id?.takeIf { !separate },
        )
        val flashUnit = runCatching {
            val id = lens?.id?.takeIf { separate } ?: front.backRawId!!
            (getApplication<Application>()
                .getSystemService(CameraManager::class.java)
                .getCameraCharacteristics(id)
                .get(CC.FLASH_INFO_AVAILABLE)) == true
        }
            .getOrDefault(false)
        Log.i(
            TAG,
            "bound photo: own engine lens=${lens?.let { "${it.id} (${it.ratio}x)" } ?: "main"} zoom=${pick.zoom} crop=%.2f macro=$macro portrait=${s.portrait} lock=${lockC?.id ?: "AUTO"} ring ${pick.zMin}..${pick.zMax} stops=${pick.stops}"
                .format(crop),
        )
        _state.update {
            it.copy(
                ownRaw = true,
                photoIsp = true,
                ultraHdr = false,
                ownLens = lens?.id,
                ownCrop = crop,
                zoom = pick.zoom,
                zoomMin = pick.zMin,
                zoomMax = pick.zMax,
                lensStops = pick.stops,
                hasFlash = flashUnit,
                tooClose = false,
            )
        }
    }

    /** Lens selection: lock the photo to this lens (null: AUTO). */
    fun lockLens(id: String?) {
        val s = _state.value
        if (s.lensLock == id) return
        val c = id?.let { x -> s.lensChoices.firstOrNull { it.id == x } }
        Log.i(TAG, "lens lock ${c?.let { "${it.id} (${it.ratio}x)" } ?: "AUTO"}")
        pendingZoom = c?.ratio
        _state.update {
            it.copy(
                lensLock = c?.id,
                zoom = c?.ratio ?: 1f,
                lensId = if (choicesSeparate && c != null && c.ratio != 1f) c.id else null,
            )
        }
        rebindAfter(100)
    }

    /**
     * Lens selection: the lenses are separate camera ids (Poco) rather than physical lenses of one logical camera
     * (Pixel).
     */
    private var choicesSeparate = false
    /** Largest 4:3 still size of each physical lens a photo can be locked to. */
    private val physSizes = HashMap<String, Size?>()

    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null

    @Volatile private var lastBokeh: Float? = -1f
    private var bokehLevel = 75f
    /** Trigger on the requests now (0 = keys absent), the one to send after a STOP, the regions. */
    @Volatile private var trackTrigger = 0
    @Volatile private var trackAfterStop = 0
    @Volatile private var trackRegion: Array<MeteringRectangle>? = null
    private var trackWeak = 0
    private var trackFedAt = 0L
    private var lastTrackConf: Int? = -1
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastRateLog = 0L

    /** Video Portrait: the ring sets the HAL's blur level instead of zoom (the lens stays at 1x). */
    private fun setBokehLevel(v: Float) {
        bokehLevel = v.coerceIn(0f, 100f)
        _state.update { it.copy(zoom = bokehLevel) }
        applyVideoBokeh()
    }

    fun setSlowMo(on: Boolean) {
        if (_state.value.slowMo == on) return
        _state.update { it.copy(slowMo = on, slowFps = prefs.getInt("v_slow_fps", 0)) }
    }

    fun setTimeLapse(on: Boolean) {
        if (_state.value.timeLapse == on) return
        _state.update { it.copy(timeLapse = on, tlSpeed = prefs.getInt("v_tl_speed", 10)) }
    }

    fun setPan(on: Boolean) {
        if (_state.value.pan == on) return
        _state.update { it.copy(pan = on) }
    }

    fun setTimeLapseSpeed(speed: Int) {
        prefs.edit().putInt("v_tl_speed", speed).apply()
        _state.update { it.copy(tlSpeed = speed) }
    }

    /**
     * Time Lapse from a plain 1080p30 recording (Media3 Transformer): a fixed-ratio frame drop keeps one frame in
     * [speed] and the speed change compresses time by the same factor, so the result plays at 30 fps. The finished clip
     * goes to DCIM/Camera; if making it fails, the original recording is saved instead so nothing is lost.
     */
    @OptIn(markerClass = [UnstableApi::class])
    private fun makeSpeedClip(src: File, name: String, speed: Float, keepOneIn: Int) {
        val app = getApplication<Application>()
        val out = File(app.cacheDir, "tl_out_${System.currentTimeMillis()}.mp4")
        _state.update {
            it.copy(processing = it.processing + 1, message = if (speed > 1f) "Making time lapse…" else "Making pan…")
        }
        val provider =
            object : SpeedProvider {
                override fun getSpeed(timeUs: Long) = speed

                override fun getNextSpeedChangeTimeUs(timeUs: Long) = C.TIME_UNSET
            }
        val effects =
            if (keepOneIn > 1) {
                listOf<Effect>(FrameDropEffect.createSimpleFrameDropEffect(30f, 30f / keepOneIn))
            } else {
                emptyList()
            }
        val item =
            EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(src)))
                .setRemoveAudio(true)
                .setSpeed(provider)
                .setEffects(Effects(emptyList(), effects))
                .build()
        val t0 = System.currentTimeMillis()
        fun done(file: File, label: String) {
            viewModelScope.launch(Dispatchers.IO) {
                val uri = runCatching {
                    saveVideoFile(file, label)
                }
                    .onFailure { Log.e(TAG, "time lapse save failed", it) }
                    .getOrNull()
                src.delete()
                out.delete()
                _state.update { it.copy(processing = (it.processing - 1).coerceAtLeast(0)) }
                if (uri != null) checkVideo(uri, label, 0)
                else _state.update { it.copy(message = "Time lapse not saved") }
            }
        }
        val transformer =
            Transformer.Builder(app)
                .addListener(
                    object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, result: ExportResult) {
                            Log.i(
                                TAG,
                                "speed clip made ${speed}x keep 1/$keepOneIn in ${System.currentTimeMillis() - t0}ms frames=${result.videoFrameCount} dur=${result.approximateDurationMs}ms",
                            )
                            done(out, name)
                        }

                        override fun onError(composition: Composition, result: ExportResult, e: ExportException) {
                            Log.e(
                                TAG,
                                "speed clip failed ${ExportException.getErrorCodeName(e.errorCode)}, saving the original",
                                e,
                            )
                            done(src, "VID_" + name.substringAfter('_'))
                        }
                    }
                )
                .build()
        transformer.start(item, out.path)
    }

    /** Copies a finished video file into DCIM/Camera and returns its MediaStore uri. */
    private fun saveVideoFile(file: File, name: String): Uri {
        val r = getApplication<Application>().contentResolver
        val values =
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        val uri =
            r.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: error("MediaStore insert failed")
        r.openOutputStream(uri)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
        r.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        return uri
    }

    fun setSlowFps(fps: Int) {
        prefs.edit().putInt("v_slow_fps", fps).apply()
        _state.update { it.copy(slowFps = fps, videoRev = it.videoRev + 1) }
    }

    /**
     * Slow Motion: the camera's high-speed video (Pixel 10 Pro back: 1080p at 120 or 240 fps), recorded with CameraX's
     * slow-motion encoding so it plays back at 30 fps (4x or 8x slower). High-speed sessions take only the preview and
     * the video stream and no vendor keys.
     */
    private fun bindSlowMo(p: ProcessCameraProvider, owner: LifecycleOwner, back: Boolean) {
        val selector = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val info = runCatching { p.getCameraInfo(selector) }.getOrNull()
        val caps = info?.let { runCatching { Recorder.getHighSpeedVideoCapabilities(it) }.getOrNull() }
        val qualities = caps?.getSupportedQualities(DynamicRange.SDR).orEmpty()
        if (info == null || qualities.isEmpty()) {
            Log.w(TAG, "slow motion: no high-speed video on back=$back")
            _state.update {
                it.copy(message = "Slow motion isn't available on this camera", videoInfo = "", videoAvail = emptySet())
            }
            p.unbindAll()
            camera = null
            return
        }
        val recorder = Recorder.Builder().setQualitySelector(QualitySelector.from(qualities.first())).build()
        val vc = VideoCapture.Builder(recorder).build()
        val vp = Preview.Builder().build().apply { setSurfaceProvider { _surfaceRequest.value = it } }
        val probe = HighSpeedVideoSessionConfig.Builder(vc).setPreview(vp).setSlowMotionEnabled(true).build()
        val ranges = runCatching { info.getSupportedFrameRateRanges(probe) }.getOrDefault(emptySet())
        val fixed = ranges.filter { it.lower == it.upper }.ifEmpty { ranges.toList() }
        val want = _state.value.slowFps
        val range =
            fixed.filter { want == 0 || it.upper == want }.maxByOrNull { it.upper } ?: fixed.maxByOrNull { it.upper }
        val avail = fixed.map { "slow${it.upper}" }.toSet()
        Log.i(TAG, "slow motion back=$back qualities=$qualities ranges=$ranges pick=$range want=$want")
        if (range == null) {
            _state.update {
                it.copy(message = "Slow motion isn't available on this camera", videoInfo = "", videoAvail = emptySet())
            }
            p.unbindAll()
            camera = null
            return
        }
        val config =
            HighSpeedVideoSessionConfig.Builder(vc)
                .setPreview(vp)
                .setFrameRateRange(range)
                .setSlowMotionEnabled(true)
                .build()
        p.unbindAll()
        val cam = runCatching {
            p.bindToLifecycle(owner, selector, config)
        }
            .onFailure { Log.e(TAG, "slow motion bind failed back=$back range=$range", it) }
            .getOrNull()
        if (cam == null) {
            _state.update { it.copy(message = "Slow motion not available", videoInfo = "") }
            return
        }
        camera = cam
        imageCapture = null
        videoCapture = vc
        val res = vc.resolutionInfo?.resolution
        val zs = cam.cameraInfo.zoomState.value
        cam.cameraControl.setZoomRatio(1f)
        _state.update {
            it.copy(
                zoom = 1f,
                zoomMin = zs?.minZoomRatio ?: 1f,
                zoomMax = zs?.maxZoomRatio ?: 1f,
                ultraHdr = false,
                videoBokeh = false,
                lensStops = stopsFor(cam.cameraInfo, zs?.minZoomRatio ?: 1f, zs?.maxZoomRatio ?: 1f),
                videoAvail = avail,
                videoInfo =
                    "${res?.let { r -> "${minOf(r.width, r.height)}p · " } ?: ""}${range.upper} fps · ${range.upper / 30}× slower",
            )
        }
        Log.i(TAG, "bound slow motion back=$back video=$res preview=${vp.resolutionInfo?.resolution} range=$range")
    }

    fun setVideoPortrait(on: Boolean) {
        if (_state.value.videoPortrait == on) return
        _state.update { it.copy(videoPortrait = on) }
        applyVideoBokeh()
    }

    private fun applyVideoBokeh() {
        val cam = camera ?: return
        if (!_state.value.video || _state.value.slowMo) return
        val c2 = Camera2CameraControl.from(cam.cameraControl)
        lastBokeh = -1f
        val on = _state.value.videoPortrait && _state.value.videoBokeh
        if (on) {
            // Portrait video stays on the main lens: no macro switch to the ultrawide, no zoom.
            // As Pixel Camera's Portrait video sends it (read from the camera service while it ran).
            c2.setCaptureRequestOptions(
                CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_EXTENDED_SCENE_MODE,
                        CaptureRequest.CONTROL_EXTENDED_SCENE_MODE_BOKEH_CONTINUOUS,
                    )
                    .setCaptureRequestOption(VIDEO_BOKEH_LEVEL, bokehLevel)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_SCENE_MODE,
                        CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY,
                    )
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON,
                    )
                    .setCaptureRequestOption(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON,
                    )
                    .setCaptureRequestOption(AF_MACRO_MODE, 0.toByte())
                    .setCaptureRequestOption(IS_CAMERA_APP_1P, 1.toByte())
                    .setCaptureRequestOption(LOOKAHEAD_EIS, 1.toByte())
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_CAPTURE_INTENT,
                        CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD,
                    )
                    .setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                    )
                    .apply {
                        val t = trackTrigger
                        trackRegion?.let { r ->
                            val w = if (t == TRACK_START) 1 else 2
                            val rs = arrayOf(MeteringRectangle(r[0].rect, w))
                            setCaptureRequestOption(CaptureRequest.CONTROL_AF_REGIONS, rs)
                            setCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS, rs)
                        }
                        if (t != 0) {
                            setCaptureRequestOption(ROI_TRACK_AF, t)
                            setCaptureRequestOption(ROI_TRACK_AE, t)
                        }
                    }
                    .build()
            )
            cam.cameraControl.setZoomRatio(1f)
            _state.update { it.copy(zoom = bokehLevel) }
        } else {
            // The HAL keeps the last level it was given; normal video sends an explicit 0 (off).
            c2.setCaptureRequestOptions(
                CaptureRequestOptions.Builder().setCaptureRequestOption(VIDEO_BOKEH_LEVEL, 0f).build()
            )
            _state.update { it.copy(tooClose = false) }
        }
        Log.i(TAG, "video bokeh request on=$on level=$bokehLevel mainLensLock=$on")
    }

    fun setVideo(on: Boolean) {
        if (_state.value.video == on) return
        if (!on) recording?.stop()
        _state.update { it.copy(video = on, message = "") }
    }

    /**
     * Portrait video as Pixel Camera's Portrait video mode records it (read from the camera service while it ran):
     * 1080p 24 fps, BOKEH_CONTINUOUS. The HAL's blur engine renders about 22-24 frames a second whatever the sensor
     * runs at (a 60 fps session delivered 21-23 fps with gaps of 2-4 sensor frames), and Pixel Camera itself offers
     * only 24 or 30 for this mode. Streams must stay within the camera's advertised BOKEH_CONTINUOUS maximum size; a 4K
     * session renders no blur.
     */
    private fun bindPortraitVideo(p: ProcessCameraProvider, owner: LifecycleOwner, back: Boolean) {
        resetTrack()
        val selector = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val recorder = Recorder.Builder().setQualitySelector(QualitySelector.from(Quality.FHD)).build()
        val vc = VideoCapture.Builder(recorder).setTargetFrameRate(Range(24, 24)).build()
        // Every stream within the camera's BOKEH_CONTINUOUS maximum size (1920x1080 here). Session
        // keys and the VIDEO_RECORD intent go on the repeating request from the first frame, as
        // Pixel Camera sends them (CameraX applies listed session keys as session parameters).
        val vp =
            Preview.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER)
                        )
                        .build()
                )
                .also {
                    Camera2Interop.Extender(it)
                        .setSessionCaptureCallback(previewResults)
                        .setCaptureRequestOption(IS_CAMERA_APP_1P, 1.toByte())
                        .setCaptureRequestOption(LOOKAHEAD_EIS, 1.toByte())
                        .setCaptureRequestOption(
                            CaptureRequest.CONTROL_CAPTURE_INTENT,
                            CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD,
                        )
                        .setCaptureRequestOption(
                            CaptureRequest.CONTROL_EXTENDED_SCENE_MODE,
                            CaptureRequest.CONTROL_EXTENDED_SCENE_MODE_BOKEH_CONTINUOUS,
                        )
                }
                .build()
                .apply { setSurfaceProvider { _surfaceRequest.value = it } }
        p.unbindAll()
        val cam = runCatching {
            p.bindToLifecycle(owner, selector, vp, vc)
        }
            .onFailure { Log.e(TAG, "portrait video bind failed back=$back", it) }
            .getOrNull()
        if (cam == null) {
            _state.update { it.copy(message = "Portrait video not available", videoInfo = "") }
            return
        }
        camera = cam
        imageCapture = null
        videoCapture = vc
        val res = vc.resolutionInfo?.resolution
        _state.update {
            it.copy(
                videoInfo = "${res?.let { "${minOf(it.width, it.height)}p · " } ?: ""}24 fps",
                ultraHdr = false,
                videoBokeh = true,
            )
        }
        Log.i(TAG, "bound portrait video back=$back video=$res preview=${vp.resolutionInfo?.resolution} 24fps SDR")
        applyVideoBokeh()
    }

    private val prefs by lazy { getApplication<Application>().getSharedPreferences("gpcam", Context.MODE_PRIVATE) }

    private fun loadVideoPrefs(back: Boolean): VideoPrefs {
        val k = if (back) "back" else "front"
        return VideoPrefs(prefs.getInt("v2_res_$k", 0), prefs.getInt("v2_fps_$k", 0), prefs.getInt("v2_hdr_$k", 0))
    }

    /** Saves one video choice for the current camera; the screen rebinds on the new prefs. */
    fun setVideoPrefs(v: VideoPrefs) {
        val k = if (_state.value.back) "back" else "front"
        prefs.edit().putInt("v2_res_$k", v.res).putInt("v2_fps_$k", v.fps).putInt("v2_hdr_$k", v.hdr).apply()
        _state.update { it.copy(videoPrefs = v, videoRev = it.videoRev + 1) }
    }

    private fun hdrCode(d: DynamicRange): Int =
        when (d) {
            DynamicRange.SDR -> HDR_SDR
            DynamicRange.HLG_10_BIT -> HDR_HLG
            DynamicRange.HDR10_10_BIT -> HDR_HDR10
            DynamicRange.HDR10_PLUS_10_BIT -> HDR_HDR10_PLUS
            DynamicRange.DOLBY_VISION_10_BIT -> HDR_DV10
            DynamicRange.DOLBY_VISION_8_BIT -> HDR_DV8
            else -> 0
        }

    private fun hdrName(c: Int) =
        when (c) {
            HDR_HLG -> "HDR"
            HDR_HDR10 -> "HDR10"
            HDR_HDR10_PLUS -> "HDR10+"
            HDR_DV10,
            HDR_DV8 -> "Dolby Vision"
            else -> ""
        }

    /** One recordable combination the camera reports: a quality in a dynamic range, with its frame rates. */
    private class VideoCombo(
        val quality: Quality,
        val side: Int,
        val range: DynamicRange,
        val hdr: Int,
        val fps: List<Int>,
        val stab: Set<Int> = emptySet(),
    )

    private fun videoUseCases(
        q: Quality,
        d: DynamicRange,
        stabPreview: Boolean,
        stabVideo: Boolean,
    ): Pair<Preview, VideoCapture<Recorder>> {
        val recorder = Recorder.Builder().setQualitySelector(QualitySelector.from(q)).build()
        val vc = VideoCapture.Builder(recorder).setDynamicRange(d).setVideoStabilizationEnabled(stabVideo).build()
        val vp =
            Preview.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                VIDEO_PREVIEW,
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                            )
                        )
                        .build()
                )
                .setDynamicRange(d)
                .setPreviewStabilizationEnabled(stabPreview)
                .also { Camera2Interop.Extender(it).setSessionCaptureCallback(previewResults) }
                .build()
        return vp to vc
    }

    private val VIDEO_PREVIEW = Size(1920, 1080)
    private val halCache = mutableMapOf<String, Boolean>()

    private fun hdrProfile(c: Int): Long =
        when (c) {
            HDR_HLG -> DynamicRangeProfiles.HLG10
            HDR_HDR10 -> DynamicRangeProfiles.HDR10
            HDR_HDR10_PLUS -> DynamicRangeProfiles.HDR10_PLUS
            HDR_DV10 -> DynamicRangeProfiles.DOLBY_VISION_10B_HDR_REF
            HDR_DV8 -> DynamicRangeProfiles.DOLBY_VISION_8B_HDR_REF
            else -> DynamicRangeProfiles.STANDARD
        }

    /**
     * Asks the camera HAL itself, without opening the camera, whether it runs this exact video session: preview + video
     * stream in the dynamic range, the fixed frame rate and the stabilization mode as session parameters (Android 15
     * CameraDeviceSetup). This is the same feature-combination check the HAL does when the session is configured, so a
     * "yes" here is what the camera really runs. Null when the phone can't be asked.
     */
    private fun halVideoSupported(camId: String, video: Size, profile: Long, fps: Int, stabMode: Int): Boolean? {
        if (Build.VERSION.SDK_INT < 35) return null
        val key = "$camId $video $profile $fps $stabMode"
        halCache[key]?.let {
            return it
        }
        val mgr = getApplication<Application>().getSystemService(CameraManager::class.java)
        val r = runCatching {
            if (!mgr.isCameraDeviceSetupSupported(camId)) return null
            val setup = mgr.getCameraDeviceSetup(camId)
            val outs =
                listOf(
                    OutputConfiguration(ImageFormat.PRIVATE, VIDEO_PREVIEW, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
                        .apply { setDynamicRangeProfile(profile) },
                    OutputConfiguration(ImageFormat.PRIVATE, video, HardwareBuffer.USAGE_VIDEO_ENCODE).apply {
                        setDynamicRangeProfile(profile)
                    },
                )
            val sc = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs)
            val req = setup.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            if (fps > 0) req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
            req.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stabMode)
            sc.setSessionParameters(req.build())
            setup.isSessionConfigurationSupported(sc)
        }
            .onFailure { Log.w(TAG, "HAL session query failed $key", it) }
            .getOrNull()
        if (r != null) halCache[key] = r
        return r
    }

    private var videoTable: List<VideoCombo> = emptyList()

    private fun match(c: VideoCombo, v: VideoPrefs) =
        (v.res == 0 || c.side == v.res) && (v.hdr == 0 || c.hdr == v.hdr) && (v.fps == 0 || v.fps in c.fps)

    /**
     * One video choice picked by the user. The picked value stays; if the camera can't run it with the other fixed
     * choices, those move to the nearest value it can (HDR first, then frame rate, then resolution; lower before
     * higher), and to Auto only if nothing else fits.
     */
    fun pickVideo(field: Char, value: Int) {
        val cur = _state.value.videoPrefs
        fun with(v: VideoPrefs, f: Char, x: Int) =
            when (f) {
                'r' -> v.copy(res = x)
                'f' -> v.copy(fps = x)
                else -> v.copy(hdr = x)
            }
        fun get(v: VideoPrefs, f: Char) =
            when (f) {
                'r' -> v.res
                'f' -> v.fps
                else -> v.hdr
            }
        var v = with(cur, field, value)
        val t = videoTable
        fun ok(x: VideoPrefs) = t.isEmpty() || t.any { match(it, x) }
        if (!ok(v)) {
            val o = _state.value.videoOpts
            val values = mapOf('r' to o.res, 'f' to o.fps, 'h' to listOf(HDR_SDR) + o.hdr.filter { it != HDR_SDR })
            fun near(f: Char, from: Int): List<Int> {
                val all = values[f].orEmpty()
                if (f == 'h') return all
                return all.filter { it < from }.sortedDescending() + all.filter { it > from }.sorted()
            }
            val others = listOf('h', 'f', 'r').filter { it != field && get(v, it) != 0 }
            val one = others.firstNotNullOfOrNull { f -> near(f, get(v, f)).map { with(v, f, it) }.firstOrNull(::ok) }
            v =
                one
                    ?: run {
                        val two =
                            if (others.size == 2)
                                near(others[0], get(v, others[0])).firstNotNullOfOrNull { a ->
                                    near(others[1], get(v, others[1]))
                                        .map { b -> with(with(v, others[0], a), others[1], b) }
                                        .firstOrNull(::ok)
                                }
                            else null
                        two ?: others.fold(v) { acc, f -> with(acc, f, 0) }
                    }
            Log.i(TAG, "video pick $field=$value adjusted $cur -> $v")
        }
        setVideoPrefs(v)
    }

    /**
     * Normal video. Everything offered comes from the camera: the qualities the camera and the encoders support in each
     * dynamic range (CameraX VideoCapabilities), and for each of those the fixed frame rates the camera reports for
     * that exact session. The saved choices pick from that table; Auto takes HDR first, then the highest resolution,
     * then the highest frame rate.
     *
     * Video on either camera through CameraX. The phone itself decides the combination: CameraX's feature groups ask
     * the HAL (isSessionConfigurationSupported) which of 10-bit HLG HDR, 4K, stabilization (preview, else video), 60
     * fps (else 1080p) work together, in that priority, before the session is opened. Handheld video needs
     * stabilization more than 60 fps. Quality is one of those features, so the Recorder sets none itself. A combination
     * the HAL cannot run (it left the screen black) is therefore never requested. Preview stabilization covers the
     * recording too, so the viewfinder shows what is recorded.
     */
    private fun bindVideo(p: ProcessCameraProvider, owner: LifecycleOwner, back: Boolean, fixed: VideoPrefs? = null) {
        val selector = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        var vprefs = fixed ?: loadVideoPrefs(back)
        val info = runCatching { p.getCameraInfo(selector) }.getOrNull()
        if (info == null) {
            _state.update { it.copy(message = "Video not available", videoInfo = "") }
            return
        }
        val caps = Recorder.getVideoCapabilities(info)
        val stabVideo = caps.isStabilizationSupported
        val stabPreview = runCatching {
            Preview.getPreviewCapabilities(info).isStabilizationSupported
        }
            .getOrDefault(false)
        val c2 = Camera2CameraInfo.from(info)
        val camId = c2.cameraId
        val map =
            c2.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val aeFixed =
            c2.getCameraCharacteristic(
                    android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                )
                .orEmpty()
                .filter { it.lower == it.upper && it.upper >= 15 }
                .map { it.upper }
                .distinct()
                .sortedDescending()
        // Mode the HAL gets for "stabilization on": CameraX uses preview stabilization when it has it.
        val stabMode =
            when {
                stabPreview -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                stabVideo -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else -> -1
            }
        val t0 = SystemClock.elapsedRealtime()
        val combos = buildList {
            for (d in caps.supportedDynamicRanges) {
                val code = hdrCode(d)
                if (code == 0) continue
                for (q in caps.getSupportedQualities(d)) {
                    val size = caps.getResolution(q, d) ?: continue
                    val minNs = runCatching {
                        map?.getOutputMinFrameDuration(ImageFormat.PRIVATE, size) ?: 0L
                    }
                        .getOrDefault(0L)
                    val candidates = aeFixed.filter { minNs <= 0 || 1_000_000_000.0 / minNs >= it - 0.5 }
                    val fps = mutableListOf<Int>()
                    val stab = mutableSetOf<Int>()
                    var asked = false
                    for (f in candidates) {
                        val withStab =
                            if (stabMode >= 0) halVideoSupported(camId, size, hdrProfile(code), f, stabMode) else false
                        if (withStab == null) break
                        asked = true
                        if (withStab) {
                            fps += f
                            stab += f
                            continue
                        }
                        if (
                            halVideoSupported(
                                camId,
                                size,
                                hdrProfile(code),
                                f,
                                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                            ) == true
                        )
                            fps += f
                    }
                    if (!asked) {
                        // Phone can't be asked: fall back to CameraX's own frame rate table.
                        val (vp, vc) = videoUseCases(q, d, stabPreview, stabVideo)
                        val ranges = runCatching {
                            info.getSupportedFrameRateRanges(SessionConfig.Builder(vp, vc).build())
                        }
                            .onFailure { Log.w(TAG, "frame rates query failed $q $d", it) }
                            .getOrDefault(emptySet())
                        fps +=
                            ranges
                                .filter { it.lower == it.upper && it.upper >= 15 }
                                .map { it.upper }
                                .distinct()
                                .sortedDescending()
                        // Stabilization can't be asked either: try it when the camera lists it; the
                        // bind below steps down to no stabilization if the HAL refuses.
                        if (stabMode >= 0) stab += fps
                    }
                    if (fps.isNotEmpty()) add(VideoCombo(q, minOf(size.width, size.height), d, code, fps, stab))
                }
            }
        }
        Log.i(TAG, "video HAL table back=$back cam=$camId aeFixed=$aeFixed in ${SystemClock.elapsedRealtime() - t0} ms")
        Log.i(
            TAG,
            "video caps back=$back stab=$stabVideo/$stabPreview " +
                combos.joinToString { "${it.side}p ${hdrName(it.hdr).ifEmpty { "SDR" }} ${it.fps} stab=${it.stab}" },
        )
        if (combos.isEmpty()) {
            _state.update { it.copy(message = "Video not available", videoInfo = "", videoOpts = VideoOpts()) }
            return
        }
        videoTable = combos
        if (combos.none { match(it, vprefs) }) {
            // A saved choice this camera does not report (other phone, update): use Auto.
            Log.w(TAG, "video choices $vprefs not supported together, using auto")
            vprefs =
                listOfNotNull(fixed?.copy(fps = 0), fixed?.let { VideoPrefs(hdr = HDR_SDR) }, VideoPrefs()).first { v ->
                    combos.any { match(it, v) } || v == VideoPrefs()
                }
            if (fixed == null) _state.update { it.copy(message = "That video combination isn't supported, using Auto") }
        }
        val opts =
            VideoOpts(
                res = combos.map { it.side }.distinct().sortedDescending(),
                resOk = combos.filter { match(it, vprefs.copy(res = 0)) }.map { it.side }.toSet(),
                fps = combos.flatMap { it.fps }.distinct().sortedDescending(),
                fpsOk = combos.filter { match(it, vprefs.copy(fps = 0)) }.flatMap { it.fps }.toSet(),
                hdr = combos.map { it.hdr }.distinct().sorted(),
                hdrOk = combos.filter { match(it, vprefs.copy(hdr = 0)) }.map { it.hdr }.toSet(),
            )
        val pick =
            combos
                .filter { match(it, vprefs) }
                .sortedWith(
                    compareByDescending<VideoCombo> { vprefs.hdr == 0 && it.hdr != HDR_SDR }
                        .thenByDescending { it.side }
                        .thenByDescending { it.fps.maxOrNull() ?: 0 }
                )
                .first()
        val usedFps = if (vprefs.fps != 0) vprefs.fps else pick.fps.filter { it <= 60 }.maxOrNull() ?: pick.fps.max()
        // Stabilization only where the HAL said the chosen mode still runs with it.
        val usedStab = usedFps in pick.stab
        val label = if (pick.side >= 2160) "4K" else "${pick.side}p"
        val hdr = hdrName(pick.hdr)
        fun infoText(stab: Boolean) =
            "$label${if (usedFps > 0) " · $usedFps fps" else ""}${if (hdr.isNotEmpty()) " · $hdr" else ""}${if (stab) " · Stab" else ""}"
        _state.update {
            it.copy(
                videoPrefs = vprefs,
                videoOpts = opts.copy(now = VideoPrefs(pick.side, usedFps, pick.hdr)),
                videoAvail = emptySet(),
                videoInfo = infoText(usedStab),
            )
        }
        Log.i(TAG, "video prefs=$vprefs pick=${pick.side}p hdr=${pick.hdr} fps=$usedFps stab=$usedStab opts=$opts")

        /*
         * CameraX checks a plain session against Android's guaranteed stream tables, which are
         * stricter than this camera (it refuses e.g. 4K60 with preview stabilization that the HAL
         * runs). A required feature group makes CameraX ask the HAL instead, so whatever the table
         * above offers binds. Feature groups only know SDR/HLG and 30/60 fps; anything else binds
         * plain. Each try steps down (stabilization off, then plain) only if the bind is refused.
         */
        val F = GroupableFeature
        val G = GroupableFeatures
        val qualityFeature =
            when (pick.side) {
                2160 -> G.UHD_RECORDING
                1080 -> G.FHD_RECORDING
                720 -> G.HD_RECORDING
                480 -> G.SD_RECORDING
                else -> null
            }
        val groupable = qualityFeature != null && pick.hdr in setOf(HDR_SDR, HDR_HLG) && usedFps in setOf(30, 60)
        fun grouped(stab: Boolean): Triple<Preview, VideoCapture<Recorder>, SessionConfig> {
            val vc = VideoCapture.Builder(Recorder.Builder().build()).build()
            val vp =
                Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                            .build()
                    )
                    .also { Camera2Interop.Extender(it).setSessionCaptureCallback(previewResults) }
                    .build()
            val features = buildList {
                add(qualityFeature!!)
                if (pick.hdr == HDR_HLG) add(F.HDR_HLG10)
                if (usedFps == 60) add(F.FPS_60)
                if (stab) add(if (stabPreview) F.PREVIEW_STABILIZATION else G.VIDEO_STABILIZATION)
            }
            return Triple(
                vp,
                vc,
                SessionConfig.Builder(vp, vc).setRequiredFeatureGroup(*features.toTypedArray()).build(),
            )
        }
        fun plain(stab: Boolean): Triple<Preview, VideoCapture<Recorder>, SessionConfig> {
            val (vp, vc) = videoUseCases(pick.quality, pick.range, stab && stabPreview, stab && stabVideo)
            return Triple(vp, vc, SessionConfig.Builder(vp, vc).setFrameRateRange(Range(usedFps, usedFps)).build())
        }
        val tries = buildList {
            if (groupable) {
                if (usedStab) add("grouped+stab" to { grouped(true) })
                add("grouped" to { grouped(false) })
            }
            if (usedStab) add("plain+stab" to { plain(true) })
            add("plain" to { plain(false) })
        }
        var cam: Camera? = null
        var vp: Preview? = null
        var vc: VideoCapture<Recorder>? = null
        for ((name, make) in tries) {
            val (tvp, tvc, cfg) = make()
            tvp.setSurfaceProvider { _surfaceRequest.value = it }
            p.unbindAll()
            cam =
                runCatching { p.bindToLifecycle(owner, selector, cfg) }
                    .onFailure { Log.w(TAG, "video bind $name refused: ${it.cause?.cause?.message ?: it.message}") }
                    .getOrNull()
            if (cam != null) {
                vp = tvp
                vc = tvc
                Log.i(TAG, "video bound with $name")
                if (!name.contains("stab") && usedStab) _state.update { it.copy(videoInfo = infoText(false)) }
                break
            }
        }
        if (cam == null || vc == null) {
            Log.e(TAG, "video bind failed back=$back after ${tries.map { it.first }}")
            _state.update { it.copy(message = "Video not available", videoInfo = "") }
            return
        }
        camera = cam
        imageCapture = null
        videoCapture = vc
        val zs = cam.cameraInfo.zoomState.value
        cam.cameraControl.setZoomRatio(1f)
        _state.update {
            it.copy(
                zoom = 1f,
                zoomMin = zs?.minZoomRatio ?: 1f,
                zoomMax = zs?.maxZoomRatio ?: 1f,
                ultraHdr = false,
                videoBokeh = false,
                lensStops = stopsFor(cam.cameraInfo, zs?.minZoomRatio ?: 1f, zs?.maxZoomRatio ?: 1f),
            )
        }
        Log.i(
            TAG,
            "bound video back=$back video=${vc.resolutionInfo?.resolution} preview=${vp?.resolutionInfo?.resolution}",
        )
        applyVideoBokeh()
    }

    /** Pauses or resumes the running recording; the clip goes on where it stopped. */
    fun togglePause() {
        val r = recording ?: return
        if (_state.value.paused) r.resume() else r.pause()
    }

    fun toggleRecording(audio: Boolean) {
        recording?.let {
            it.stop()
            return
        }
        val vc = videoCapture ?: return
        val app = getApplication<Application>()
        val t0 = System.currentTimeMillis()
        if (_state.value.timeLapse || _state.value.pan) {
            recordSpeedClip(vc, app, t0)
            return
        }
        val name = "VID_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(t0)) + ".mp4"
        val values =
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
            }
        val out =
            MediaStoreOutputOptions.Builder(
                    app.contentResolver,
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                )
                .setContentValues(values)
                .build()
        val pending =
            vc.output.prepareRecording(app, out).let {
                if (audio) runCatching { it.withAudioEnabled() }.getOrDefault(it) else it
            }
        recording =
            pending.start(ContextCompat.getMainExecutor(app)) { ev ->
                when (ev) {
                    is VideoRecordEvent.Start -> {
                        _state.update { it.copy(recording = true, recSeconds = 0, paused = false, message = "") }
                        Log.i(TAG, "video recording $name audio=$audio ${_state.value.videoInfo}")
                    }
                    is VideoRecordEvent.Status -> {
                        val s = (ev.recordingStats.recordedDurationNanos / 1_000_000_000L).toInt()
                        if (s != _state.value.recSeconds) _state.update { it.copy(recSeconds = s) }
                        meter(ev.recordingStats)
                    }
                    is VideoRecordEvent.Pause -> _state.update { it.copy(paused = true) }
                    is VideoRecordEvent.Resume -> _state.update { it.copy(paused = false) }
                    is VideoRecordEvent.Finalize -> {
                        recording = null
                        _state.update { it.copy(recording = false, recSeconds = 0, paused = false) }
                        _recMeter.value = RecMeter()
                        val uri = ev.outputResults.outputUri
                        if (ev.hasError() && uri == Uri.EMPTY) {
                            fail(
                                "video not saved: error ${ev.error}",
                                ev.cause ?: RuntimeException("error ${ev.error}"),
                            )
                        } else {
                            viewModelScope.launch(Dispatchers.IO) { checkVideo(uri, name, ev.error) }
                        }
                    }
                    else -> {}
                }
            }
    }

    /**
     * Time Lapse and Pan: a silent recording into the app's cache, made into the clip when it stops. Time Lapse keeps
     * one frame in N and speeds up by N; Pan plays its 60 fps at half speed.
     */
    private fun recordSpeedClip(vc: VideoCapture<Recorder>, app: Application, t0: Long) {
        val pan = _state.value.pan
        val name =
            (if (pan) "PAN_" else "TL_") + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(t0)) + ".mp4"
        val src = File(app.cacheDir, "tl_src_$t0.mp4")
        val speed = if (pan) 0.5f else _state.value.tlSpeed.toFloat()
        val keep = if (pan) 1 else _state.value.tlSpeed
        recording =
            vc.output.prepareRecording(app, FileOutputOptions.Builder(src).build()).start(
                ContextCompat.getMainExecutor(app)
            ) { ev ->
                when (ev) {
                    is VideoRecordEvent.Start -> {
                        _state.update { it.copy(recording = true, recSeconds = 0, paused = false, message = "") }
                        Log.i(TAG, "speed clip recording ${speed}x pan=$pan ${_state.value.videoInfo}")
                    }
                    is VideoRecordEvent.Status -> {
                        val s = (ev.recordingStats.recordedDurationNanos / 1_000_000_000L).toInt()
                        if (s != _state.value.recSeconds) _state.update { it.copy(recSeconds = s) }
                        meter(ev.recordingStats)
                    }
                    is VideoRecordEvent.Finalize -> {
                        recording = null
                        _state.update { it.copy(recording = false, recSeconds = 0, paused = false) }
                        _recMeter.value = RecMeter()
                        if (ev.hasError() && !src.exists()) {
                            fail(
                                "time lapse not recorded: error ${ev.error}",
                                ev.cause ?: RuntimeException("error ${ev.error}"),
                            )
                        } else {
                            makeSpeedClip(src, name, speed, keep)
                        }
                    }
                    else -> {}
                }
            }
    }

    /** Reads the saved file back: real size, frame rate, HDR transfer and a thumbnail. */
    private fun checkVideo(uri: Uri, name: String, error: Int) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(getApplication(), uri)
            fun k(key: Int) = r.extractMetadata(key)
            val w = k(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val h = k(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val ms = k(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val frames = k(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() ?: 0L
            val transfer = k(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)
            val fps = if (ms > 0) frames * 1000f / ms else 0f
            val hdr = transfer == "7" || transfer == "6"
            val audio = k(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
            val thumb =
                r.getFrameAtTime(0)?.let { b ->
                    Bitmap.createScaledBitmap(b, b.width / 8, b.height / 8, true).also { if (it != b) b.recycle() }
                }
            _state.update {
                it.copy(
                    lastUri = uri,
                    thumb = thumb ?: it.thumb,
                    message = "Saved $name · ${w}x$h · ${"%.0f".format(fps)} fps${if (hdr) " · HDR" else ""}",
                )
            }
            _saved.tryEmit(uri)
            Log.i(
                TAG,
                "video saved $name ${w}x$h frames=$frames dur=${ms}ms fps=${"%.2f".format(fps)} transfer=$transfer hdr=$hdr audio=$audio finalizeError=$error",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "video check failed $name", t)
        } finally {
            r.release()
        }
    }

    suspend fun bind(owner: LifecycleOwner) {
        _exposure.value = Exposure()
        bindCamera(owner)
        applyFlash()
    }

    private fun flashModeOf(f: Int) =
        when (f) {
            1 -> ImageCapture.FLASH_MODE_AUTO
            2 -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }

    /** Flash follows the camera just bound: only a camera with a flash unit offers it; video keeps the torch state. */
    private fun applyFlash() {
        val cam = camera
        val has = cam?.cameraInfo?.hasFlashUnit() == true
        val video = _state.value.video
        val f = prefs.getInt("flash", 0)
        _state.update { it.copy(hasFlash = has, flash = f, torch = has && video && it.torch) }
        if (!has) return
        imageCapture?.flashMode = flashModeOf(f)
        if (video) cam.cameraControl.enableTorch(_state.value.torch)
        Log.i(TAG, "flash applied video=$video flash=$f torch=${_state.value.torch}")
    }

    /** Photo: off → auto → on. Video: torch on/off. */
    fun cycleFlash() {
        val s = _state.value
        if (!s.hasFlash) return
        if (s.video) {
            val t = !s.torch
            _state.update { it.copy(torch = t) }
            camera?.cameraControl?.enableTorch(t)
        } else {
            val f = (s.flash + 1) % 3
            prefs.edit().putInt("flash", f).apply()
            _state.update { it.copy(flash = f) }
            imageCapture?.flashMode = flashModeOf(f)
            // flash ON needs the phone's own capture (pre-flash metering): our engine <-> CameraX
            if (s.back && (f == 2 || s.flash == 2)) {
                Log.i(TAG, "flash ${if (f == 2) "ON: phone's single shot" else "off/auto: own engine"}, rebind")
                pendingZoom = s.zoom
                owner?.let { o -> viewModelScope.launch { bind(o) } }
            }
        }
    }

    private suspend fun bindCamera(owner: LifecycleOwner) {
        this.owner = owner
        val p = provider ?: ProcessCameraProvider.awaitInstance(getApplication()).also { provider = it }
        if (!lensesFound) {
            findTele(p)?.let { (id, ratio, size) ->
                teleSize = size
                _state.update { it.copy(teleId = id, teleRatio = ratio) }
            }
            discoverLenses(p)
            findLensChoices(p)
        }
        val back = _state.value.back
        refreshVideoModes(p, back)
        val frontRaw = front.rawCameraId != null
        if (frontRaw != _state.value.frontRaw) _state.update { it.copy(frontRaw = frontRaw) }
        videoCapture = null
        if (_state.value.video) {
            if (_state.value.ownRaw) _state.update { it.copy(ownRaw = false, nightVendor = false) }
            when {
                _state.value.videoPortrait && _state.value.canVideoPortrait -> bindPortraitVideo(p, owner, back)
                _state.value.slowMo && _state.value.canSlowMo -> bindSlowMo(p, owner, back)
                _state.value.timeLapse -> bindVideo(p, owner, back, VideoPrefs(res = 1080, fps = 30, hdr = HDR_SDR))
                _state.value.pan && _state.value.canPan ->
                    bindVideo(p, owner, back, VideoPrefs(res = 1080, fps = 60, hdr = HDR_SDR))
                // A mode this camera doesn't have is hidden on screen; if one is still set
                // (camera just flipped), record normal video until the screen moves off it.
                else -> bindVideo(p, owner, back)
            }
            return
        }
        _state.update { it.copy(videoBokeh = false) }
        val vBokeh =
            extensionsOf(p)?.let { ext ->
                runCatching {
                        ext.isExtensionAvailable(
                            if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA,
                            ExtensionMode.BOKEH,
                        )
                    }
                    .getOrDefault(false)
            } ?: false
        val canPortrait = vBokeh || EngineClient.installed(getApplication())
        if (_state.value.canPortrait != canPortrait) _state.update { it.copy(canPortrait = canPortrait) }
        val ownNight = (if (back) front.backRawId else front.rawCameraId) != null
        val vNight = vendorNight(p, back)
        if (_state.value.canNight != (vNight || ownNight)) _state.update { it.copy(canNight = vNight || ownNight) }
        if (_state.value.night) {
            // The engine the user picked among the ones this camera offers (first one by default).
            val opts = nightOptions(p, back, vNight, ownNight)
            val want = prefs.getInt("night_engine", NIGHT_GOOGLE_HDR)
            val pick = opts.firstOrNull { it.first == want }?.first ?: opts.firstOrNull()?.first ?: NIGHT_OWN
            _state.update { it.copy(nightOpts = opts, nightOpt = pick) }
            Log.i(TAG, "night engines ${opts.joinToString { it.second }} -> $pick")
            if (
                pick != NIGHT_OWN &&
                    vNight &&
                    bindBokeh(p, owner, back, ExtensionMode.NIGHT, ultra = pick == NIGHT_GOOGLE_HDR)
            )
                return
            if (ownNight) {
                p.unbindAll()
                imageCapture = null
                camera = null
                front.configure(back, night = true)
                Log.i(TAG, "bound night: own RAW long-exposure burst merge back=$back")
                _state.update {
                    it.copy(
                        bokeh = false,
                        nightVendor = false,
                        ownRaw = true,
                        photoIsp = false,
                        ultraHdr = true,
                        lensStops = listOf(1f),
                    )
                }
                return
            }
        }
        if (_state.value.portrait && bindBokeh(p, owner, back)) return
        _state.update { it.copy(bokeh = false, nightVendor = false) }
        if (!back && frontRaw) {
            p.unbindAll()
            imageCapture = null
            camera = null
            front.configure(back = false, night = false)
            Log.i(TAG, "bound front: own engine (ISP burst merge, RAW if the ISP stream is refused)")
            _state.update {
                it.copy(
                    ownRaw = true,
                    photoIsp = true,
                    ultraHdr = false,
                    ownCrop = 1f,
                    ownLens = null,
                    zoom = 1f,
                    zoomMin = 1f,
                    zoomMax = 1f,
                    lensStops = listOf(1f),
                )
            }
            return
        }
        // Photo on the back camera: our own engine (the phone's ISP frames + our merge) on every lens and
        // zoom, the same pipeline the front uses (owner 2026-12-16: "isn't it the same engine?"). The
        // phone's single-shot path (CameraX below) is left only for flash ON and phones without RAW.
        val lockC =
            _state.value.lensLock
                ?.let { id -> _state.value.lensChoices.firstOrNull { it.id == id } }
                ?.takeIf { back && !_state.value.portrait && !_state.value.macro }
        if (back && front.backRawId != null && _state.value.flash != 2) {
            bindOwnBack(p, lockC)
            return
        }
        if (back && _state.value.flash == 2) Log.i(TAG, "bind photo: flash ON -> the phone's single shot (CameraX)")
        _state.update { it.copy(ownRaw = false, photoIsp = false) }
        val portrait = _state.value.portrait
        val teleId = _state.value.teleId
        val tele = back && portrait && _state.value.tele && teleId != null
        // Macro and the separate lenses are photo-only and never used for portraits (main lens only).
        val macro = back && !portrait && _state.value.macro && macroLens != null
        // Lens selection: a locked lens is bound itself, so the phone can't swap it for a crop of
        // another lens in dim light (Pixel 10 Pro 5x fell back to the main lens, owner 2026-12-15).
        val lock = lockC?.takeIf { !macro }
        val physId =
            when {
                tele -> teleId
                lock != null && !choicesSeparate -> lock.id
                else -> null
            }
        val physSize = if (tele) teleSize else physId?.let { physSizes[it] }
        val lens =
            when {
                !back || portrait -> null
                macro -> macroLens
                lock != null && choicesSeparate -> lenses.firstOrNull { it.cameraId == lock.id }
                else -> lenses.firstOrNull { it.cameraId == _state.value.lensId }
            }
        Log.i(
            TAG,
            "bind photo lens: lock=${lock?.id ?: "AUTO"} physical=$physId size=$physSize separate=${lens?.cameraId}",
        )
        val selector =
            when {
                lens != null -> lens.info.cameraSelector
                back -> CameraSelector.DEFAULT_BACK_CAMERA
                else -> CameraSelector.DEFAULT_FRONT_CAMERA
            }
        val formats = ImageCapture.getImageCaptureCapabilities(p.getCameraInfo(selector)).supportedOutputFormats

        // Portrait tele: every stream is bound to the telephoto lens itself (OutputConfiguration
        // physical camera id). Left to the logical camera, the tele stop falls back to a crop of the
        // main sensor in dim light or at close range. If the HAL refuses Ultra HDR on the physical
        // stream, plain JPEG is tried before giving the tele lens up.
        // Sizes the HAL delivers slower than 20 fps count as "high resolution" for CameraX and are
        // left out unless asked for. When the largest one is the same sensor mode (at most 1.5x the
        // pixels of the normal largest: Poco X3 NFC 4624x3472 at 15 fps against 4000x3000), take
        // it, a still needs no 30 fps. Much bigger ones (a 50 MP remosaic mode) stay out.
        val highRes =
            physId == null &&
                runCatching {
                        val map =
                            Camera2CameraInfo.from(p.getCameraInfo(selector))
                                .getCameraCharacteristic(CC.SCALER_STREAM_CONFIGURATION_MAP)
                        val hi =
                            map?.getHighResolutionOutputSizes(ImageFormat.JPEG)?.maxOfOrNull {
                                it.width.toLong() * it.height
                            } ?: 0L
                        val normal =
                            map?.getOutputSizes(ImageFormat.JPEG)?.maxOfOrNull { it.width.toLong() * it.height } ?: 0L
                        hi > normal && hi <= normal * 3 / 2
                    }
                    .getOrDefault(false)
        // MINIMIZE_LATENCY: CameraX's MAXIMIZE_QUALITY first waits for AF/AE to settle (about 2 s
        // indoors on a Pixel 10 Pro, the photo came out after the phone had moved). The HAL's own
        // processing (HDR+ on Pixels) is the same in both modes, and JPEG quality is set to 100 below.
        fun buildCapture(ultra: Boolean) =
            ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setJpegQuality(100)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .apply {
                            if (highRes)
                                setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                        }
                        .setAspectRatioStrategy(ratio43)
                        .setResolutionStrategy(
                            // The tele sensor's own largest 4:3 size: the logical camera's sizes may not
                            // exist on it and the HAL then answers with a small square frame.
                            physSize?.let { ResolutionStrategy(it, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER) }
                                ?: ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY
                        )
                        .build()
                )
                .also { if (physId != null) Camera2Interop.Extender(it).setPhysicalCameraId(physId) }
                .apply { if (ultra) setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR) }
                .build()

        val view = if (physId != null) telePreview(physId) else preview
        // Ultra HDR only on the back camera: the Pixel front HAL's JPEG_R shows mosaic artifacts.
        var ultraHdr = back && ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR in formats
        var capture = buildCapture(ultraHdr)
        p.unbindAll()
        val cam = runCatching {
            p.bindToLifecycle(owner, selector, view, capture)
        }
            .recoverCatching { t ->
                if (physId == null || !ultraHdr) throw t
                Log.w(TAG, "physical lens $physId bind with Ultra HDR failed, trying JPEG: ${t.message}")
                p.unbindAll()
                ultraHdr = false
                capture = buildCapture(false)
                p.bindToLifecycle(owner, selector, view, capture)
            }
            .getOrElse { t ->
                when {
                    tele -> {
                        Log.e(TAG, "tele bind failed, back to main lens", t)
                        _state.update { it.copy(tele = false, message = "Tele lens not available") }
                    }
                    lock != null -> {
                        Log.e(TAG, "locked lens ${lock.id} bind failed, back to AUTO", t)
                        _state.update { it.copy(lensLock = null, lensId = null, message = "That lens isn't available") }
                        pendingZoom = null
                    }
                    lens != null -> {
                        Log.e(TAG, "lens ${lens.cameraId} bind failed, back to main lens", t)
                        _state.update { it.copy(lensId = null, macro = false, message = "That lens isn't available") }
                        pendingZoom = null
                    }
                    else -> throw t
                }
                return bind(owner)
            }
        camera = cam
        val zs = cam.cameraInfo.zoomState.value
        val camMin = zs?.minZoomRatio ?: 1f
        val camMax = zs?.maxZoomRatio ?: 1f
        // Portrait never uses the ultrawide: no zoom below 1x and no automatic macro switch.
        val c2 = Camera2CameraControl.from(cam.cameraControl)
        if (portrait) {
            c2.setCaptureRequestOptions(
                CaptureRequestOptions.Builder()
                    .setCaptureRequestOption(AF_MACRO_MODE, 0.toByte())
                    .setCaptureRequestOption(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON,
                    )
                    .build()
            )
        } else {
            c2.clearCaptureRequestOptions()
        }
        val teleRatio = _state.value.teleRatio
        // The ring spans every separate lens on phones that list them (ultrawide to the main
        // lens's digital zoom); the camera's own ratio is the ring value over the lens's ratio.
        val spanLenses = back && !portrait && !macro && lenses.size > 1
        val lensRatio = if (spanLenses) lens?.ratio ?: 1f else 1f
        val zMin =
            when {
                lock != null -> lock.ratio
                portrait -> maxOf(1f, camMin)
                spanLenses -> minOf(lenses.first().ratio, camMin)
                else -> camMin
            }
        val zMax =
            when {
                lock != null -> lock.ratio
                portrait -> if (back && teleId != null) teleRatio else 2f
                spanLenses -> maxOf(mainMaxZoom, lenses.last().ratio * camMax)
                else -> camMax
            }
        val want =
            when {
                lock != null -> lock.ratio
                tele -> teleRatio
                portrait -> 1f
                spanLenses -> (pendingZoom ?: lensRatio).coerceIn(zMin, zMax)
                else -> (pendingZoom ?: 1f).coerceIn(zMin, zMax)
            }
        pendingZoom = null
        cam.cameraControl.setZoomRatio(if (physId != null) 1f else (want / lensRatio).coerceIn(camMin, camMax))
        val stops =
            when {
                lock != null -> listOf(lock.ratio)
                portrait -> listOfNotNull(1f, 2f, teleRatio.takeIf { back && teleId != null }).distinct()
                macro -> listOf(1f)
                else ->
                    stopsFor(
                        if (spanLenses) p.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA) else cam.cameraInfo,
                        zMin,
                        zMax,
                    )
            }
        _state.update {
            it.copy(zoom = want, zoomMin = zMin, zoomMax = zMax, tooClose = false, tele = tele, lensStops = stops)
        }
        Log.i(
            TAG,
            "lens camera=${Camera2CameraInfo.from(cam.cameraInfo).cameraId} macro=$macro portrait=$portrait tele=$tele zoom=$want (camera ${want / lensRatio}) ring $zMin..$zMax stops=$stops",
        )
        imageCapture = capture
        Log.i(
            TAG,
            "bound back=$back tele=$tele ultraHdr=$ultraHdr highRes=$highRes formats=$formats res=${capture.resolutionInfo?.resolution} preview=${view.resolutionInfo?.resolution}",
        )
        _state.update { it.copy(ultraHdr = ultraHdr) }
    }

    /**
     * Which video modes the current camera really has, from what it reports: Portrait video needs the BOKEH_CONTINUOUS
     * extended scene mode, Slow Motion needs high-speed video, Pan needs 1080p at 60 fps (an AE range reaching 60 and a
     * 1080p stream fast enough for it). Time Lapse and normal video work everywhere. The screen hides the rest.
     */
    private fun refreshVideoModes(p: ProcessCameraProvider, back: Boolean) {
        val info =
            runCatching {
                p.getCameraInfo(if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA)
            }
                .getOrNull() ?: return
        val c2 = Camera2CameraInfo.from(info)
        val bokeh =
            c2.getCameraCharacteristic(CC.CONTROL_AVAILABLE_EXTENDED_SCENE_MODE_CAPABILITIES)?.any {
                it.mode == CaptureRequest.CONTROL_EXTENDED_SCENE_MODE_BOKEH_CONTINUOUS
            } == true
        val slow = runCatching {
            Recorder.getHighSpeedVideoCapabilities(info)?.getSupportedQualities(DynamicRange.SDR)?.isNotEmpty() == true
        }
            .getOrDefault(false)
        val ae60 = c2.getCameraCharacteristic(CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.any { it.upper >= 60 } == true
        val fhd60 = runCatching {
            c2.getCameraCharacteristic(CC.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputMinFrameDuration(
                ImageFormat.PRIVATE,
                Size(1920, 1080),
            ) in 1..16_700_000L
        }
            .getOrDefault(false)
        val s = _state.value
        if (s.canVideoPortrait != bokeh || s.canSlowMo != slow || s.canPan != (ae60 && fhd60)) {
            _state.update { it.copy(canVideoPortrait = bokeh, canSlowMo = slow, canPan = ae60 && fhd60) }
        }
        Log.i(TAG, "video modes back=$back portrait=$bokeh slowMo=$slow pan=${ae60 && fhd60} (ae60=$ae60 fhd60=$fhd60)")
    }

    /** Macro lens on/off (photo, back camera); rebinds on the macro camera or the previous lens. */
    fun toggleMacro() {
        val s = _state.value
        if (macroLens == null || !s.back || s.video || s.portrait) return
        _state.update { it.copy(macro = !it.macro) }
        owner?.let { o -> viewModelScope.launch { bind(o) } }
    }

    /** Sensor orientation of the camera the viewfinder shows (taps map onto the sensor with it). */
    private fun sensorOrientation(front: Boolean): Int {
        val id =
            when {
                front && camera == null -> this.front.rawCameraId
                else -> camera?.let { Camera2CameraInfo.from(it.cameraInfo).cameraId }
            }
        val mgr = getApplication<Application>().getSystemService(CameraManager::class.java)
        return id?.let { runCatching { mgr.getCameraCharacteristics(it).get(CC.SENSOR_ORIENTATION) }.getOrNull() }
            ?: if (front) 270 else 90
    }

    fun setProfile(p: Int) = _state.update { it.copy(profile = p) }

    fun setNight(on: Boolean) {
        if (_state.value.night != on) _state.update { it.copy(night = on) }
    }

    fun setPortrait(on: Boolean) {
        if (_state.value.portrait == on) return
        _state.update { it.copy(portrait = on, tele = if (on) it.tele else false) }
        tap = null
        if (on)
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { EngineClient.await(getApplication())?.warm() }
                    .onFailure { Log.e(TAG, "portrait warm failed", it) }
            }
    }

    @Volatile private var tap: Tap? = null

    /** Viewfinder tap in upright view coordinates (0..1): becomes the portrait subject for 15 s. */
    fun tapAt(u: Float, v: Float) {
        val front = !_state.value.back
        val k = if (_state.value.ownRaw) _state.value.ownCrop else 1f
        val t = Depth.tapToSensor(0.5f + (u - 0.5f) / k, 0.5f + (v - 0.5f) / k, sensorOrientation(front), front)
        tap = t
        if (_state.value.ownRaw) this.front.focusAt(t.x, t.y)
        Log.i(TAG, "tap view=%.2f,%.2f sensor=%.2f,%.2f".format(u, v, t.x, t.y))
    }

    /** Portrait blur in LOSP Lens Engine; the photo comes back unchanged if the engine is missing or fails. */
    private fun portraitByEngine(bmp: Bitmap, rotation: Int, subject: Subject): Bitmap {
        val e =
            EngineClient.await(getApplication())
                ?: return bmp.also { Log.w(TAG, "portrait skipped: LOSP Lens Engine not available") }
        return runCatching {
                val t = tap?.takeIf { System.currentTimeMillis() - it.at < 15_000 }?.let { floatArrayOf(it.x, it.y) }
                val gm = bmp.gainmap
                val res = e.portrait(bmp, rotation, subject.rect, subject.kind, t, 1f)
                res.classLoader = Bitmap::class.java.classLoader
                val out = res.getParcelable("bitmap", Bitmap::class.java) ?: error("no bitmap back")
                if (out.gainmap == null && gm != null) out.gainmap = gm
                Log.i(TAG, "portrait by engine gainmap=${out.gainmap != null}: ${res.getString("info")}")
                bmp.recycle()
                out
            }
            .onFailure { Log.e(TAG, "portrait engine failed", it) }
            .getOrDefault(bmp)
    }

    /** Profile, then portrait blur, then Ultra HDR JPEG (the gain map travels with the bitmap). */
    private fun finishBitmap(
        bmp: Bitmap,
        rotation: Int,
        profile: Int,
        portrait: Boolean,
        subject: Subject = Subject(floatArrayOf(0.4f, 0.4f, 0.6f, 0.6f), 0),
        early: ((ByteArray) -> Unit)? = null,
    ): ByteArray {
        val t0 = System.currentTimeMillis()
        if (profile != 0) NativePipeline.applyProfile(bmp, profile)
        if (portrait && early != null) {
            val o = ByteArrayOutputStream(16 shl 20)
            if (bmp.compress(Bitmap.CompressFormat.JPEG, 100, o)) early(o.toByteArray())
        }
        val t1 = System.currentTimeMillis()
        val done = if (portrait) portraitByEngine(bmp, rotation, subject) else bmp
        val t2 = System.currentTimeMillis()
        val out = ByteArrayOutputStream(16 shl 20)
        check(done.compress(Bitmap.CompressFormat.JPEG, 100, out)) { "JPEG encode failed" }
        done.recycle()
        Log.i(
            TAG,
            "finish profile=$profile(${t1 - t0}ms) portrait=$portrait(${t2 - t1}ms) encode=${System.currentTimeMillis() - t2}ms",
        )
        return out.toByteArray()
    }

    fun setZoom(ratio: Float) {
        val s = _state.value
        if (s.ownRaw && s.photoIsp && s.back && !s.video && !s.night) {
            if (s.lensLock != null || s.macro) {
                Log.i(TAG, "zoom ignored: ${if (s.macro) "macro" else "lens ${s.lensLock} locked"} (AUTO to zoom)")
                return
            }
            if (s.portrait) {
                val wantTele = s.teleId != null && ratio >= maxOf(2.5f, s.teleRatio * 0.6f)
                if (wantTele != s.tele) {
                    _state.update { it.copy(tele = wantTele, zoom = if (wantTele) s.teleRatio else 1f) }
                    ownRebind("portrait ${if (wantTele) "tele" else "main"}")
                }
                return
            }
            val z = ratio.coerceIn(s.zoomMin, s.zoomMax)
            val want = ownLensFor(z)
            if (want?.id != s.ownLens) {
                // another lens: shown as a crop of the current one until the zoom settles, then rebound
                _state.update { it.copy(zoom = z) }
                pendingZoom = z
                ownRebind("zoom $z -> lens ${want?.id ?: "main"}")
            } else {
                val r = (z / (want?.ratio ?: 1f)).coerceAtLeast(1f)
                _state.update { it.copy(zoom = z, ownCrop = r) }
                if (rebind?.isActive == true) pendingZoom = z
            }
            return
        }
        val cam = camera ?: return
        if (s.video && s.videoBokeh) {
            setBokehLevel(ratio)
            return
        }
        if (s.portrait && s.back && !s.bokeh && !s.video) {
            // Portrait has two real lenses: main (1x-2x) and telephoto (its own camera).
            val wantTele = s.teleId != null && ratio >= maxOf(2.5f, s.teleRatio * 0.6f)
            if (wantTele != s.tele) {
                _state.update { it.copy(tele = wantTele, zoom = if (wantTele) s.teleRatio else 1f) }
                rebindAfter(150)
                return
            }
            if (wantTele) return
            val r = ratio.coerceIn(1f, 2f)
            cam.cameraControl.setZoomRatio(r)
            _state.update { it.copy(zoom = r) }
            return
        }
        val r = ratio.coerceIn(s.zoomMin, s.zoomMax)
        if (s.back && !s.video && !s.portrait && !s.macro && lenses.size > 1) {
            // Separate lenses (Poco X3 NFC style): the widest lens whose ratio the zoom has reached.
            val lens = lenses.lastOrNull { it.ratio <= r + 0.01f } ?: lenses.first()
            val id = lens.cameraId.takeIf { lens.ratio != 1f }
            if (id != s.lensId) {
                pendingZoom = r
                _state.update { it.copy(lensId = id, zoom = r) }
                rebindAfter(150)
                return
            }
            if (rebind?.isActive == true) {
                pendingZoom = r
                _state.update { it.copy(zoom = r) }
                return
            }
            val (lo, hi) = cam.cameraInfo.zoomState.value?.let { it.minZoomRatio to it.maxZoomRatio } ?: (1f to 1f)
            cam.cameraControl.setZoomRatio((r / lens.ratio).coerceIn(lo, hi))
            _state.update { it.copy(zoom = r) }
            return
        }
        cam.cameraControl.setZoomRatio(r)
        _state.update { it.copy(zoom = r) }
    }

    /** Tap to focus/meter on the back camera; the point is in preview-surface coordinates. */
    fun focus(x: Float, y: Float) {
        val cam = camera ?: return
        val req = _surfaceRequest.value ?: return
        val nx = (x / req.resolution.width).coerceIn(0f, 1f)
        val ny = (y / req.resolution.height).coerceIn(0f, 1f)
        if (_state.value.video && _state.value.videoBokeh && _state.value.back) {
            startTrack(cam, nx, ny, req.resolution)
            return
        }
        val factory =
            SurfaceOrientedMeteringPointFactory(req.resolution.width.toFloat(), req.resolution.height.toFloat())
        val action =
            FocusMeteringAction.Builder(factory.createPoint(x, y)).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        cam.cameraControl.startFocusAndMetering(action)
        Log.i(TAG, "focus tap ${"%.2f".format(nx)},${"%.2f".format(ny)}")
    }

    /**
     * Portrait video tap: a region of +-6.125% of the sensor's short side around the tap (Pixel Camera's size), in
     * active-array pixels. The preview buffer is the sensor's centred crop at the buffer's aspect, unrotated, so the
     * tap maps straight onto it.
     */
    private fun startTrack(cam: Camera, nx: Float, ny: Float, buf: Size) {
        val active =
            Camera2CameraInfo.from(cam.cameraInfo)
                .getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: return
        val aw = active.width().toFloat()
        val ah = active.height().toFloat()
        val bufAspect = buf.width.toFloat() / buf.height
        val cw = if (aw / ah > bufAspect) ah * bufAspect else aw
        val ch = if (aw / ah > bufAspect) ah else aw / bufAspect
        val cx = active.left + (aw - cw) / 2 + nx * cw
        val cy = active.top + (ah - ch) / 2 + ny * ch
        val half = minOf(aw, ah) * 0.06125f
        val rect =
            Rect(
                (cx - half).toInt().coerceAtLeast(active.left),
                (cy - half).toInt().coerceAtLeast(active.top),
                (cx + half).toInt().coerceAtMost(active.right - 1),
                (cy + half).toInt().coerceAtMost(active.bottom - 1),
            )
        trackRegion = arrayOf(MeteringRectangle(rect, 2))
        trackWeak = 0
        lastTrackConf = -1
        if (trackTrigger == 0) {
            trackTrigger = TRACK_START
        } else {
            trackTrigger = TRACK_STOP
            trackAfterStop = TRACK_START
        }
        _state.update { it.copy(track = 1) }
        applyVideoBokeh()
        Log.i(TAG, "track tap ${"%.2f".format(nx)},${"%.2f".format(ny)} region=$rect trigger=$trackTrigger")
    }

    /** Advances the tracking handshake from what the HAL echoes; runs on every portrait result. */
    private fun trackStep(result: TotalCaptureResult) {
        val echo = runCatching { result.get(ROI_TRACK_AF_RESULT) }.getOrNull()
        val conf = runCatching { result.get(ROI_TRACK_CONFIDENCE) }.getOrNull()
        val t = trackTrigger
        val box = runCatching { result.get(ROI_TRACK_DATA) }.getOrNull()
        if (conf != lastTrackConf && (t == TRACK_UPDATE || t == TRACK_START)) {
            lastTrackConf = conf
            Log.i(
                TAG,
                "track confidence=$conf box=${box?.joinToString(",")} afAim=${runCatching { result.get(AF_TARGET_FOCUS_ROI) }.getOrNull()?.joinToString(",")} echo=$echo",
            )
        }
        // While locked, the tracked box becomes the AF/AE region (at most 5 times a second) so
        // focus, and with it the sharp plane of the blur, follows the subject.
        val now = SystemClock.elapsedRealtime()
        if (
            t == TRACK_UPDATE &&
                (conf ?: 0) >= 30 &&
                box != null &&
                box.size >= 4 &&
                box[2] > box[0] &&
                box[3] > box[1] &&
                now - trackFedAt > 200
        ) {
            trackFedAt = now
            val r = Rect(box[0], box[1], box[2], box[3])
            val old = trackRegion?.firstOrNull()?.rect
            if (old == null || abs(old.centerX() - r.centerX()) + abs(old.centerY() - r.centerY()) > 40) {
                mainHandler.post {
                    if (trackTrigger != TRACK_UPDATE) return@post
                    trackRegion = arrayOf(MeteringRectangle(r, 2))
                    applyVideoBokeh()
                }
            }
        }
        when {
            t == TRACK_STOP && echo == TRACK_STOP ->
                mainHandler.post {
                    if (trackTrigger != TRACK_STOP) return@post
                    trackTrigger = trackAfterStop
                    trackAfterStop = 0
                    Log.i(TAG, "track stopped, next=$trackTrigger")
                    applyVideoBokeh()
                }
            t == TRACK_START && echo == TRACK_START && (conf ?: 0) > 0 ->
                mainHandler.post {
                    if (trackTrigger != TRACK_START) return@post
                    trackTrigger = TRACK_UPDATE
                    _state.update { it.copy(track = 2) }
                    Log.i(TAG, "track locked confidence=$conf")
                    applyVideoBokeh()
                }
            t == TRACK_UPDATE -> {
                trackWeak = if ((conf ?: 0) < 30) trackWeak + 1 else 0
                // Lost for 15 frames, as Pixel Camera counts it: end the track, keep focus at the
                // last region so the shot stays steady until the next tap.
                if (trackWeak == 15)
                    mainHandler.post {
                        if (trackTrigger != TRACK_UPDATE) return@post
                        trackTrigger = TRACK_STOP
                        trackAfterStop = 0
                        _state.update { it.copy(track = 3) }
                        Log.i(TAG, "track lost")
                        applyVideoBokeh()
                    }
            }
        }
    }

    /** Clears tracking when the portrait video session goes away. */
    private fun resetTrack() {
        trackTrigger = 0
        trackAfterStop = 0
        trackRegion = null
        trackWeak = 0
        _state.update { it.copy(track = 0) }
    }

    private fun thumbOf(bytes: ByteArray, rotation: Int): Bitmap? {
        val b =
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 16 })
                ?: return null
        if (rotation % 360 == 0) return b
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    fun switchCamera() {
        if (_state.value.busy || _state.value.recording) return
        _state.update { it.copy(back = !it.back, message = "") }
    }

    fun takePhoto() {
        if (_state.value.busy || _state.value.video) return
        val prof = _state.value.profile
        val port = _state.value.portrait && !_state.value.bokeh
        if (_state.value.ownRaw) {
            frontShot()
            return
        }
        val capture = imageCapture ?: return
        if (pending.get() >= MAX_INFLIGHT) {
            Log.w(TAG, "shutter ignored: ${pending.get()} shots still processing")
            _state.update { it.copy(message = "Processing ${pending.get()} shots…") }
            return
        }
        _state.update { it.copy(busy = true, message = "", shots = it.shots + 1) }
        val t0 = System.currentTimeMillis()
        val nightV = _state.value.nightVendor
        var procMs = 0L
        if (nightV) {
            val est = runCatching { capture.realtimeCaptureLatencyEstimate }.getOrNull()
            val learned = prefs.getLong("night_vendor_ms", 0L)
            val capMs = est?.captureLatencyMillis?.takeIf { it > 0 } ?: learned
            procMs = est?.processingLatencyMillis?.takeIf { it > 0 } ?: 0L
            val now = SystemClock.elapsedRealtime()
            _state.update {
                it.copy(wait = 1, waitStart = now, waitEnd = if (capMs > 0) now + capMs else 0L, waitProgress = -1)
            }
            Log.i(
                TAG,
                "night vendor estimate capture=${est?.captureLatencyMillis} processing=${est?.processingLatencyMillis} learned=$learned",
            )
        }
        // Shutter pressed while auto exposure is still moving (light changed, phone just turned):
        // wait briefly for it to settle so the photo is not taken mid-change. Capped, so the
        // shutter never feels slow; MAXIMIZE_QUALITY waited up to 2 s for the same reason.
        val aeMoving =
            !nightV &&
                previewAe == CaptureResult.CONTROL_AE_STATE_SEARCHING &&
                SystemClock.elapsedRealtime() - previewAeAt < 200
        if (!aeMoving) {
            shoot(capture, t0, nightV, procMs, prof, port)
            return
        }
        viewModelScope.launch {
            val start = SystemClock.elapsedRealtime()
            while (
                previewAe == CaptureResult.CONTROL_AE_STATE_SEARCHING &&
                    SystemClock.elapsedRealtime() - start < AE_SETTLE_MAX_MS
            ) {
                delay(10)
            }
            Log.i(TAG, "shutter waited ${SystemClock.elapsedRealtime() - start} ms for exposure, ae=$previewAe")
            shoot(capture, t0, nightV, procMs, prof, port)
        }
    }

    private fun shoot(capture: ImageCapture, t0: Long, nightV: Boolean, procMs: Long, prof: Int, port: Boolean) {
        capture.targetRotation = heldRotation
        capture.takePicture(
            captureExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureProcessProgressed(progress: Int) {
                    if (!nightV) return
                    _state.update {
                        if (it.wait == 1 && progress > 0) {
                            val now = SystemClock.elapsedRealtime()
                            it.copy(
                                wait = 2,
                                waitStart = now,
                                waitEnd = if (procMs > 0) now + procMs else 0L,
                                waitProgress = progress,
                            )
                        } else it.copy(waitProgress = progress)
                    }
                }

                override fun onCaptureSuccess(image: ImageProxy) {
                    if (nightV) {
                        prefs.edit().putLong("night_vendor_ms", System.currentTimeMillis() - t0).apply()
                        _state.update { it.copy(wait = 0, waitProgress = -1) }
                    }
                    val format = image.format
                    val rotation = image.imageInfo.rotationDegrees
                    val raw =
                        try {
                            require(format == ImageFormat.JPEG || format == ImageFormat.JPEG_R) { "format $format" }
                            val buf = image.planes[0].buffer
                            ByteArray(buf.remaining()).also { buf.get(it) }
                        } catch (t: Throwable) {
                            fail("capture: ${t.message}", t)
                            return
                        } finally {
                            image.close()
                        }
                    // The shutter is free the moment the bytes are copied; processing runs on its own
                    // thread so it never holds back the next capture's callback.
                    val heavy = prof != 0 || port
                    val queued = if (heavy) pending.incrementAndGet() else pending.get()
                    _state.update { it.copy(busy = false, processing = queued) }
                    Log.i(TAG, "back shutter released after ${System.currentTimeMillis() - t0}ms, queued=$queued")
                    if (heavy)
                        viewModelScope.launch(Dispatchers.Default) {
                            thumbOf(raw, rotation)?.let { t -> _state.update { it.copy(thumb = t) } }
                        }
                    viewModelScope.launch(if (heavy) Dispatchers.IO else captureDispatcher) {
                        try {
                            // Portrait (as Pixel Camera): the unprocessed photo is in the gallery at
                            // once, so nothing is lost if the app closes; the portrait replaces it.
                            val early = if (port) saveEarly(raw, rotation, t0) else null
                            if (heavy)
                                withContext(processDispatcher) { finish(raw, format, rotation, t0, prof, port, early) }
                            else finish(raw, format, rotation, t0, prof, port, null)
                        } finally {
                            if (heavy)
                                _state.update { it.copy(processing = pending.decrementAndGet().coerceAtLeast(0)) }
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) =
                    fail("capture: ${exception.message}", exception)
            },
        )
    }

    private fun saveEarly(jpeg: ByteArray, rotation: Int, t0: Long): Pair<Uri, String>? = runCatching {
        val clean = JpegPrivacy.clean(jpeg, rotation)
        PhotoStore.save(getApplication(), clean.bytes, t0).also { (uri, name) ->
            _state.update { it.copy(lastUri = uri) }
            Log.i(TAG, "early saved $name ${System.currentTimeMillis() - t0}ms, portrait follows")
        }
    }
        .onFailure { Log.e(TAG, "early save failed", it) }
        .getOrNull()

    private suspend fun finish(
        raw0: ByteArray,
        format: Int,
        rotation: Int,
        t0: Long,
        profile: Int,
        portrait: Boolean,
        early: Pair<Uri, String>?,
    ) {
        val heavy = profile != 0 || portrait
        try {
            val raw =
                if (!heavy) raw0
                else {
                    val bmp =
                        BitmapFactory.decodeByteArray(
                            raw0,
                            0,
                            raw0.size,
                            BitmapFactory.Options().apply { inMutable = true },
                        ) ?: error("decode failed")
                    finishBitmap(bmp, rotation, profile, portrait, Depth.subject(null, null, tap))
                }
            val clean = JpegPrivacy.clean(raw, rotation)
            val gainmap = clean.hasGainmap
            val (uri, name) =
                withContext(Dispatchers.IO) {
                    early?.also { PhotoStore.replace(getApplication(), it.first, clean.bytes) }
                        ?: PhotoStore.save(getApplication(), clean.bytes, t0)
                }
            val thumb = thumbOf(clean.bytes, rotation)
            _state.update { it.copy(lastUri = uri, thumb = thumb ?: it.thumb) }
            _saved.tryEmit(uri)
            val ms = System.currentTimeMillis() - t0
            Log.i(
                TAG,
                "${if (early != null) "replaced" else "saved"} $name fmt=0x${format.toString(16)} rot=$rotation orient=${clean.orientation} " +
                    "in=${raw.size} out=${clean.bytes.size} images=${clean.images} gainmap=$gainmap kept=${clean.keptSegments} ${ms}ms",
            )
            val kind = if (gainmap) "Ultra HDR" else "JPEG"
            val tag =
                listOfNotNull(if (portrait) "Portrait" else null, if (profile != 0) PROFILE_NAMES[profile] else null)
                    .joinToString(" · ")
            _state.update {
                it.copy(
                    busy = false,
                    message =
                        "Saved $name · $kind${if (tag.isNotEmpty()) " · $tag" else ""} · ${"%.1f".format(clean.bytes.size / 1e6)} MB",
                )
            }
        } catch (t: Throwable) {
            fail("not saved: ${t.message}", t)
        }
    }

    /** Automatic subject tracking on our own viewfinder: the box the UI draws, focus and metering follow it. */
    private val tracker = SubjectTracker(app, front).also { it.start() }
    val track
        get() = tracker.box

    /**
     * How many bursts may wait for processing (the work runs in the background, one at a time, as Pixel Camera's): as
     * many as fit in an eighth of the phone's memory, at least 2, at most 8.
     */
    private fun maxPending(): Int {
        val am = getApplication<Application>().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val total = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem
        val per = lastBurstBytes.takeIf { it > 0 } ?: return 2
        return (total / 8 / per).toInt().coerceIn(2, 8)
    }

    private fun frontShot() {
        if (frontPending.get() >= maxPending()) {
            Log.w(TAG, "front shutter ignored: ${frontPending.get()} bursts still processing")
            _state.update { it.copy(message = "Processing ${pending.get()} shots…") }
            return
        }
        val prof = _state.value.profile
        val port = _state.value.portrait
        val crop = if (_state.value.back) _state.value.ownCrop else 1f
        val thumb = front.view?.let { v -> v.getBitmap(v.width / 4, v.height / 4) }
        _state.update { it.copy(busy = true, message = "", thumb = thumb ?: it.thumb, shots = it.shots + 1) }
        val t0 = System.currentTimeMillis()
        processScope.launch {
            val burst =
                try {
                    (if (front.night)
                        front.nightBurst { ms ->
                            val now = SystemClock.elapsedRealtime()
                            _state.update { it.copy(wait = 1, waitStart = now, waitEnd = now + ms, waitProgress = -1) }
                        }
                    else
                        front.photoBurst()
                            ?: front.grab().also { Log.w(TAG, "photo: ISP stream not in session, RAW develop") })
                        ?: error("no frames yet")
                } catch (t: Throwable) {
                    fail("front not saved: ${t.message}", t)
                    return@launch
                }
            val t1 = System.currentTimeMillis()
            lastBurstBytes = burst.frames.size.toLong() * burst.width * burst.height * (if (burst.yuv) 3 else 4) / 2
            val queued = pending.incrementAndGet()
            if (queued == 1) ProcessingService.start(getApplication())
            frontPending.incrementAndGet()
            val night = front.night
            val waitId =
                if (night) {
                    val perFrame = prefs.getLong("night_proc_ms_per_frame", 0L)
                    val now = SystemClock.elapsedRealtime()
                    _state.update {
                        it.copy(
                            wait = 2,
                            waitStart = now,
                            waitEnd = if (perFrame > 0) now + perFrame * burst.frames.size else 0L,
                            waitProgress = -1,
                        )
                    }
                    now
                } else 0L
            _state.update { it.copy(busy = false, processing = queued) }
            Log.i(TAG, "front shutter released after ${t1 - t0}ms, queued=$queued")
            // Postview: the reference frame saved and shown at once, replaced by the merged photo when done.
            val early = if (burst.yuv && !night) postview(burst, t0) else null
            withContext(processDispatcher) {
                try {
                    processFront(burst, t0, t1, prof, port, early, crop)
                    if (night)
                        prefs
                            .edit()
                            .putLong(
                                "night_proc_ms_per_frame",
                                (System.currentTimeMillis() - t1) / burst.frames.size.coerceAtLeast(1),
                            )
                            .apply()
                } finally {
                    if (night) _state.update { if (it.waitStart == waitId) it.copy(wait = 0) else it }
                    burst.free()
                    frontPending.decrementAndGet()
                }
            }
            val left = pending.decrementAndGet()
            if (left <= 0) ProcessingService.stop(getApplication())
            _state.update { it.copy(processing = left) }
        }
    }

    private fun postview(burst: Burst, t0: Long): Pair<Uri, String>? = runCatching {
        // about 2000 px wide: quick to encode on any phone (Poco 16 MP at half size took 1.3-1.6 s)
        val bmp = NativePipeline.preview(burst, (burst.width + 1999) / 2000) ?: return@runCatching null
        val out = ByteArrayOutputStream(bmp.width * bmp.height / 4)
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        val small = Bitmap.createScaledBitmap(bmp, bmp.width / 8, bmp.height / 8, true)
        bmp.recycle()
        val m = Matrix().apply { postRotate(burst.rotation.toFloat()) }
        val thumb = Bitmap.createBitmap(small, 0, 0, small.width, small.height, m, true)
        _state.update { it.copy(thumb = thumb) }
        saveEarly(out.toByteArray(), burst.rotation, t0)?.also {
            Log.i(TAG, "postview ${System.currentTimeMillis() - t0}ms after press")
        }
    }
        .onFailure { Log.e(TAG, "postview failed", it) }
        .getOrNull()

    private fun processFront(
        burst: Burst,
        t0: Long,
        t1: Long,
        profile: Int,
        portrait: Boolean,
        early: Pair<Uri, String>? = null,
        crop: Float = 1f,
    ) {
        try {
            val ts = System.currentTimeMillis()
            var first: Pair<Uri, String>? = early
            val merged =
                NativePipeline.run(burst).let { b ->
                    if (crop <= 1.01f) b
                    else {
                        // digital zoom on the merged photo, the centre kept at full detail (no upscaling)
                        val w = round(b.width / crop).toInt() and 1.inv()
                        val h = round(b.height / crop).toInt() and 1.inv()
                        Bitmap.createBitmap(b, (b.width - w) / 2, (b.height - h) / 2, w, h).also {
                            Log.i(TAG, "zoom crop x%.2f: ${b.width}x${b.height} -> ${w}x$h".format(crop))
                            // the full merged photo is not needed any more: its pixels go now, not at the next GC
                            if (it !== b) b.recycle()
                        }
                    }
                }
            val t2 = System.currentTimeMillis()
            val jpeg =
                finishBitmap(
                    merged,
                    burst.rotation,
                    profile,
                    portrait,
                    Depth.subject(burst.frames.last().result, burst.chars, tap),
                ) { base ->
                    if (first == null) first = saveEarly(base, burst.rotation, t0)
                }
            val t3 = System.currentTimeMillis()
            val clean = JpegPrivacy.clean(jpeg, burst.rotation)
            val gainmap = clean.hasGainmap
            val (uri, name) =
                first?.also { PhotoStore.replace(getApplication(), it.first, clean.bytes) }
                    ?: PhotoStore.save(getApplication(), clean.bytes, t0)
            _state.update { it.copy(lastUri = uri) }
            _saved.tryEmit(uri)
            val t4 = System.currentTimeMillis()
            Log.i(
                TAG,
                "front saved $name frames=${burst.frames.size} grab=${t1 - t0}ms queue=${ts - t1}ms merge=${t2 - ts}ms develop=${t3 - t2}ms " +
                    "clean+save=${t4 - t3}ms total=${t4 - t0}ms orient=${clean.orientation} out=${clean.bytes.size} " +
                    "images=${clean.images} gainmap=$gainmap kept=${clean.keptSegments}",
            )
            val kind = if (gainmap) "Ultra HDR" else "JPEG"
            _state.update {
                it.copy(
                    message =
                        "Saved $name · $kind · ${burst.frames.size} frames · shutter ${t1 - t0} ms · ready ${"%.1f".format((t4 - t0) / 1000f)} s"
                )
            }
        } catch (t: Throwable) {
            fail("front not saved: ${t.message}", t)
        }
    }

    private fun fail(msg: String, t: Throwable) {
        Log.e(TAG, msg, t)
        _state.update { it.copy(busy = false, wait = 0, message = msg) }
    }

    override fun onCleared() {
        tracker.stop()
        held.disable()
        captureExecutor.shutdown()
        front.release()
    }
}
