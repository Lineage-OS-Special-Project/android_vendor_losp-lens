package app.gpcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.Face
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import android.view.TextureView
import java.io.File
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val TAG = "GPCam"
/** Most RAW frames the ring keeps; fewer when the frames are big (see ringFor). */
private const val RING_MAX = 8
/** Memory the RAW ring may use in camera buffers, so big sensors on small phones stay safe. */
private const val RING_BUDGET_BYTES = 256L shl 20

/** Night (see FrontZsl.nightBurst): time caps per frame, held in hand and braced. */
private const val NIGHT_HAND_MAX_NS = 333_000_000L
private const val NIGHT_STILL_MAX_NS = 1_000_000_000L
/**
 * Mean angular speed (rad/s, see stability) under which the phone counts as on a support. 2026-12-15, the 0.8 s window
 * then in use: mounted 0.001-0.009 (Poco's gyroscope alone reads ~0.0045), held still 0.018-0.022.
 */
private const val NIGHT_STILL_RAD_S = 0.012f
/** Blur one frame may have from hand shake, in RAW pixels (alignment fixes the rest between frames). */
private const val NIGHT_BLUR_PX = 2.5f
/** Total capture time the burst aims at, and its frame count limits. */
private const val NIGHT_TIME_NS = 4_500_000_000L
/** Short, motion-safe frames at the end of a handheld burst: the last one is the merge reference. */
private const val NIGHT_SHORT_FRAMES = 4
/** Astro: on a tripod in real darkness, frames up to 16 s (Night Sight's astrophotography) for about a minute. */
private const val ASTRO_FRAME_NS = 16_000_000_000L
private const val ASTRO_MIN_FRAME_NS = 1_000_000_000L
private const val ASTRO_TIME_NS = 60_000_000_000L
private const val ASTRO_LEVEL = 0.03f
private const val NIGHT_MIN_FRAMES = 6
/** ISP-frame night: merged noise should match one frame at this ISO (the ISP denoises each frame too). */
private const val YUV_ISO_CLEAN = 400.0
private const val YUV_MIN_FRAMES = 3
/** Focus re-scan after the phone is moved (> AF_MOVE_RAD_S) and then held still (< AF_STILL_RAD_S) for AF_SETTLE_NS. */
private const val AF_MOVE_RAD_S = 0.35f
private const val SHAKE_BIN_NS = 100_000_000L
private const val AF_STILL_RAD_S = 0.08f
private const val AF_SETTLE_NS = 400_000_000L
private const val AF_OPEN_DELAY_MS = 400L
/** At the press a scan already running may finish (never a new one) before the lens is frozen. */
private const val AF_FINISH_MS = 1200L
private const val YUV_MAX_FRAMES = 20
/** ISP-frame night: motion blur allowed in one frame (px, from the gyroscope), and the drop limit. */
private const val YUV_BLUR_PX = 12f
private const val YUV_DROP_BLUR_PX = 4f
/**
 * RAW level ISP night frames are exposed to. 0.08 left the Poco too bright (2026-12-15, median 159 of 255); darker ISPs
 * (Pixel) are brought up by the levels stretch in the merge.
 */
private const val YUV_NIGHT_TARGET = 0.06
/** Share of a night photo allowed to reach white, and the RAW level the rest of the highlights are held under. */
private const val NIGHT_CLIP_SHARE = 0.02f
private const val NIGHT_HI_LIMIT = 0.9
/**
 * The same for ISP frames. 2026-12-15, RAW level of the brightest 2 % -> share of the photo at white: Poco 0.45 -> 1 %,
 * 0.53 -> 2 %, 0.90 -> 21 % (a lit monitor, burnt); Pixel 0.65 -> 10 % (the monitor, looked right).
 */
private const val YUV_HI_LIMIT = 0.6
/**
 * Night probe: longest probe frame, extra wait for it. Brightness the ISP night photo is made for: its median luma,
 * owner's ratings 2026-12-15 (Pixel 117-123 and Poco 118 liked, Poco 135 and 159 too bright), and the luma counted as
 * white.
 */
private const val PROBE_MAX_NS = 120_000_000L
private const val PROBE_WAIT_MS = 1500L
private const val YUV_OUT_MEDIAN = 120f
/** Photo through the ISP: frames merged per shot (HDR+ merges up to 8; memory and merge time). */
private const val PHOTO_FRAMES = 6
/** Tracking: shortest gap between two focus scans on a moving subject, and between metering updates. */
private const val TRACK_SCAN_MS = 1000L
/**
 * One-time colour calibration: a frame this often, this many usable frames, colours of this many hue sectors (of 12),
 * at most this long.
 */
private const val CAL_EVERY_MS = 350L
/** Guided: this many objects, each held for this many good frames in a row (~1 s); a hint after this long on one. */
private const val CAL_OBJECTS = 3
private const val CAL_HOLD = 3
private const val CAL_HINT_MS = 5000L
private const val CAL_MAX_MS = 120_000L
/** A good frame: this many colourful patches, a hue counts with this many. */
private const val CAL_COLOURFUL = 20
private const val CAL_HUE_PATCHES = 8
/**
 * The three objects: red, green, blue (the matrix's three axes). Hue sectors of 30°, 0° = red, 120° = green, 240° =
 * blue.
 */
internal val CAL_NAMES = listOf("red", "green", "blue")
private val CAL_TARGETS = listOf(intArrayOf(11, 0, 1), intArrayOf(3, 4, 5), intArrayOf(6, 7, 8))
private const val TRACK_SEND_MS = 1500L
/** Photo: farthest a frame may lie from the reference (px), inside the merge's alignment reach (~128 px). */
private const val PHOTO_MAX_SHIFT_PX = 90f
/** Full-size ISP frame buffers: the Photo ring (PHOTO_MAX_FRAMES) plus two in flight. */
private const val YUV_IMAGES = 10
/** Photo: most frames, in dim light (shutter time: frames x exposure, ~65 ms each indoors). */
private const val PHOTO_MAX_FRAMES = 8
/** Photo: ISO equivalent up to which PHOTO_FRAMES are enough; two stops above, PHOTO_MAX_FRAMES. */
private const val PHOTO_ISO_BASE = 1600f
private const val CLIP_LUMA = 250f
private const val YUV_STILL_TIME_NS = 5_000_000_000L
/** ISP night: whole shot in the hand, ISO aimed at and fewest frames on a support, highest ISO of any frame. */
private const val YUV_HAND_TIME_NS = 2_000_000_000L
private const val YUV_STILL_ISO = 200.0
private const val YUV_STILL_MIN_FRAMES = 2
private const val YUV_NIGHT_ISO_MAX = 800.0
private const val NIGHT_MAX_FRAMES = 15
private const val NIGHT_BUDGET_BYTES = 480L shl 20
/** Hand shake is metered over this window before the shutter press; the press itself is left out. */
private const val STABLE_WINDOW_NS = 1_466_000_000L
private const val STABLE_PRESS_NS = 400_000_000L
/** Gyroscope history kept: covers the longest burst (astro) so every frame's shake can be measured. */
private const val GYRO_KEEP_NS = 90_000_000_000L
/** Frames that moved more than this (RAW px) and more than twice the sharpest one are left out of the merge. */
private const val NIGHT_DROP_BLUR_PX = 6f
/** Hand-shake blur a long frame may carry (RAW px); the phone has no OIS, so longer frames only smear. */
private const val NIGHT_LONG_BLUR_PX = 12f
/** Tag on night burst requests: only frames of these requests are merged (preview frames still in flight are not). */
private val NIGHT_TAG = Any()
/** Tag on the two black-level ladder frames (1/4 exposure, same ISO) taken before a night burst. */
private val LADDER_TAG = Any()
/** Mean RAW level each night frame is exposed for (the tone curve sets the final brightness). */
private const val NIGHT_TARGET = 0.12
/** Request-to-first-frame delay added to the on-screen hold-still countdown. */
private const val NIGHT_LATENCY_MS = 300L
/** Exposure compensation the photo ring starts at, and its limits while it follows the scene (EV). */
private const val EV_START = -1f
private const val EV_MIN = -3f
private const val EV_MAX = -1f / 3
/** Brightest highlights (RAW, 0..1 of white): above CLIP the exposure goes down, below ROOM it goes up. */
private const val HI_CLIP = 0.92f
private const val HI_ROOM = 0.45f
/** Share of the frame counted as "the highlights" (the brightest 0.3 %, a lamp alone may still clip). */
private const val HI_QUANTILE = 0.997f
/** How often the highlights are measured, and how long the exposure is left to settle after a change. */
private const val EV_CHECK_MS = 400L
/** Longest wait for other cameras to be released before opening anyway. */
private const val OPEN_WAIT_MS = 2500L
/** Tries when opening fails (camera service restarting). */
private const val OPEN_RETRIES = 6
/** Live ISP colour fit of a placeholder camera: one RAW + ISP pair this often. */
private const val AUTO_CAL_MS = 2000L
private const val EV_SETTLE_MS = 700L
/** Newest ring frames the photo reference is chosen from (the sharpest by the gyroscope). */
private const val REF_CANDIDATES = 3

/**
 * Front camera on plain Camera2: preview plus a zero-shutter-lag ring of the last RAW frames (up to RING_MAX). Frames
 * are taken underexposed (about -1 EV) to keep highlights; the preview is lifted back with a tonemap curve so the
 * viewfinder looks normal. The shutter hands the ring to Merge/Develop.
 */
class FrontZsl(private val context: Context) {

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("gpcam-front").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    /** Full-size ISP output (YUV) for Night: the phone's own processing, merged by the app. */
    private var yuvReader: ImageReader? = null
    @Volatile private var yuvInSession = false
    @Volatile private var yuvTry = 0
    private var yuvCandidates: List<Size> = emptyList()
    @Volatile private var nightIsYuv = false
    private var previewSurface: Surface? = null
    private val ring = ArrayDeque<Image>()

    /**
     * Photo on the back camera, zero shutter lag as Pixel Camera's HDR+ does (Hasinoff et al. 2016, 2): the full-size
     * ISP stream runs with the viewfinder and its newest frames wait here, so the shutter takes frames already made
     * instead of asking the camera for new ones (2026-12-15: 1.6-1.9 s per press).
     */
    private val yuvRing = ArrayDeque<Image>()
    private val photoZsl
        get() = !night && yuvInSession && yuvReader != null

    /** Recent frames' results by sensor timestamp; the oldest go first (a few rings' worth is kept). */
    private val results =
        object : LinkedHashMap<Long, TotalCaptureResult>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, TotalCaptureResult>?) =
                size > RING_MAX * 3
        }
    @Volatile private var collecting = true
    @Volatile private var deviceRotation = 0
    private var evComp = 0f
    /** The fixed -1 EV a night burst is toned for (its frames are metered on their own). */
    private var evBase = 0f
    /** Exposure compensation the photo ring aims at (EV); follows the scene highlights. */
    @Volatile private var evTarget = EV_START
    private var evChangedAt = 0L
    private var openAttempts = 0
    private var texture: SurfaceTexture? = null
    var view: TextureView? = null

    private lateinit var cameraId: String
    private lateinit var chars: CameraCharacteristics
    /** Frames kept in the ring for the current RAW size. */
    var ringSize = RING_MAX
        private set

    /** Camera id we wait for: the phone said it is busy (another camera still closing). */
    private var waitingFor: String? = null
    private var openPending = false

    /**
     * The front camera with RAW output, if the phone has one. Without it the app uses CameraX for the front camera
     * instead (plain HAL JPEG), so this must be asked before binding.
     */
    val rawCameraId: String? by lazy { rawCamera(CameraMetadata.LENS_FACING_FRONT) }

    /** The first back camera with RAW output (the main one), used for our own Night merge. */
    val backRawId: String? by lazy { rawCamera(CameraMetadata.LENS_FACING_BACK) }

    private fun rawCamera(facing: Int): String? = runCatching {
        manager.cameraIdList
            .sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }
            .firstOrNull { id ->
                val c = manager.getCameraCharacteristics(id)
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                c.get(CameraCharacteristics.LENS_FACING) == facing &&
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps &&
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in caps &&
                    c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(ImageFormat.RAW_SENSOR)
                        ?.isNotEmpty() == true
            }
    }
        .onFailure { Log.e(TAG, "RAW camera lookup failed facing=$facing", it) }
        .getOrNull()
        .also { Log.i(TAG, "${if (facing == CameraMetadata.LENS_FACING_FRONT) "front" else "back"} RAW camera=$it") }

    /** Which camera this engine runs: the front one, or the back one (Night without a vendor Night). */
    var useBack = false
        private set

    /**
     * Back lens this engine runs on (owner 2026-12-16: one engine on every lens): a camera id opened directly (phones
     * listing each lens on its own, Poco X3 NFC 21/22), or a physical lens of the logical back camera (Pixel 10 Pro
     * 3/4), its streams routed to that lens. Both null: main camera.
     */
    private var lensOpen: String? = null
    private var lensPhysical: String? = null
    /** Colour calibration key: the lens itself (a physical lens shares the logical camera's id). */
    private val calId
        get() = lensPhysical ?: cameraId

    /** Shutter takes a fresh long-exposure burst instead of the zero-lag ring. */
    @Volatile
    var night = false
        private set

    /** The user picked Long exposure (offered only when longAvail: on a support, in the dark). */
    @Volatile var longExposure = false
    /** Every viewfinder frame's result, with the camera it came from (exposure readout). */
    var onResult: ((CaptureResult, String, CameraCharacteristics) -> Unit)? = null
    /** Called on the camera thread when Long exposure becomes available or not. */
    var onLongAvail: ((Boolean) -> Unit)? = null
    /** Called when Night's session is ready: true = it merges RAW (Ultra HDR), false = the phone's YUV frames. */
    var onNightSource: ((Boolean) -> Unit)? = null
    /** Photo's own viewfinder is live on this camera (ColorCal: is its one-time calibration done?). */
    var onPhotoReady: ((String) -> Unit)? = null
    private var longAvail = false

    /** Once a second while Night runs: is the phone on a support in real darkness? */
    private val longCheck =
        object : Runnable {
            override fun run() {
                if (session == null) return
                val dark =
                    synchronized(ring) { ring.lastOrNull()?.let { rawLevel(it) } }?.let { it < ASTRO_LEVEL } ?: false
                val avail = night && dark && stability < NIGHT_STILL_RAD_S
                if (avail != longAvail) {
                    longAvail = avail
                    Log.i(TAG, "long exposure available=$avail")
                    onLongAvail?.invoke(avail)
                }
                handler.postDelayed(this, 1000L)
            }
        }

    /**
     * Underexposure per scene (as HDR+ picks its short exposure): the ring frames are measured and the exposure goes
     * down a third of a stop while the brightest highlights clip, up a third while they have more than a stop of room.
     * The tone mapping and the viewfinder follow the exposure the frames were really taken at, so only highlights and
     * shadow noise change.
     */
    private val exposureCheck =
        object : Runnable {
            override fun run() {
                val s = session ?: return
                handler.postDelayed(this, EV_CHECK_MS)
                if (night || nightSink != null || focusFrozen != null) return
                val now = SystemClock.elapsedRealtime()
                if (now - evChangedAt < EV_SETTLE_MS) return
                val hi = synchronized(ring) { ring.lastOrNull()?.let { rawHighlight(it) } } ?: return
                val next =
                    when {
                        // fully clipped: two thirds at once; room: up to a stop at once, so a scene change settles fast
                        hi >= HI_CLIP -> (evTarget - if (hi >= 0.99f) 2f / 3 else 1f / 3).coerceAtLeast(EV_MIN)
                        hi < HI_ROOM ->
                            (evTarget + (round(3 * log2(0.7f / maxOf(hi, 1e-3f))) / 3).coerceIn(1f / 3, 1f))
                                .coerceAtMost(EV_MAX)
                        else -> evTarget
                    }
                if (abs(next - evTarget) < 0.01f) return
                Log.i(TAG, "exposure highlights=%.3f ev %.2f -> %.2f".format(hi, evTarget, next))
                evTarget = next
                evChangedAt = now
                runCatching { s.setRepeatingRequest(buildRequest(s.device), captureCallback, handler) }
            }
        }

    /** Picks the camera and the shutter kind; reopens on the viewfinder when the camera changes. */
    fun configure(back: Boolean, night: Boolean, lensOpen: String? = null, lensPhysical: String? = null) {
        this.night = night
        val lo = lensOpen.takeIf { back }
        val lp = lensPhysical.takeIf { back && lo == null }
        if (useBack == back && this.lensOpen == lo && this.lensPhysical == lp && ::chars.isInitialized) {
            if (night && session != null) onNightSource?.invoke(!(yuvInSession && yuvReader != null))
            // Photo and Night differ in the viewfinder request (Photo's frame ring): re-issue it.
            handler.post {
                if (night)
                    synchronized(yuvRing) {
                        yuvRing.forEach { it.close() }
                        yuvRing.clear()
                    }
                session?.let { s ->
                    runCatching { s.setRepeatingRequest(buildRequest(s.device), captureCallback, handler) }
                }
            }
            return
        }
        useBack = back
        this.lensOpen = lo
        this.lensPhysical = lp
        Log.i(TAG, "engine camera back=$back lens=${lo ?: "-"} physical=${lp ?: "-"} night=$night")
        val st = texture ?: return
        close()
        open(st)
    }

    /**
     * Cameras another client (CameraX, mid-close) still holds, and our own devices still closing. On phones that run
     * one camera at a time, the camera the app just released is still closing when the front opens and the phone
     * answers "busy". The phone announces when it is free again; the front opens then (a timed retry covers phones that
     * never announce it).
     */
    private val othersBusy = Collections.synchronizedSet(HashSet<String>())
    private val closingDevices = Collections.synchronizedSet(HashSet<CameraDevice>())
    /** Since when an open waits for those (0: not waiting). */
    private var deferSince = 0L
    private val deferTimeout = Runnable { if (deferSince != 0L) openNow() }
    private var openRetries = 0

    private val availability =
        object : CameraManager.AvailabilityCallback() {
            override fun onCameraUnavailable(id: String) {
                if (device == null || id != cameraId) othersBusy += id
            }

            override fun onCameraAvailable(id: String) {
                othersBusy -= id
                if (deferSince != 0L) handler.post { if (deferSince != 0L) openNow() }
                if (id != waitingFor || device != null || openPending || texture == null) return
                waitingFor = null
                Log.i(TAG, "front camera $id free again, opening")
                openNow()
            }
        }

    init {
        manager.registerAvailabilityCallback(executor, availability)
    }

    private fun ringFor(w: Int, h: Int): Int = (RING_BUDGET_BYTES / (w.toLong() * h * 2)).toInt().coerceIn(3, RING_MAX)

    @SuppressLint("MissingPermission")
    private fun openNow() {
        if (device != null || openPending) return
        val busy = synchronized(othersBusy) { othersBusy.filter { it != cameraId } }
        val closing = closingDevices.size
        if (busy.isNotEmpty() || closing > 0) {
            val now = SystemClock.uptimeMillis()
            if (deferSince == 0L) {
                deferSince = now
                Log.i(TAG, "open $cameraId waits: other cameras busy=$busy, ours closing=$closing")
                handler.postDelayed(deferTimeout, OPEN_WAIT_MS)
            }
            if (now - deferSince < OPEN_WAIT_MS) return
            Log.w(TAG, "open $cameraId: still busy=$busy closing=$closing after ${OPEN_WAIT_MS} ms, opening anyway")
        } else if (deferSince != 0L) {
            Log.i(TAG, "open $cameraId: cameras free after ${SystemClock.uptimeMillis() - deferSince} ms")
        }
        deferSince = 0L
        handler.removeCallbacks(deferTimeout)
        openPending = true
        runCatching { manager.openCamera(cameraId, executor, deviceCallback) }
            .onFailure {
                openPending = false
                Log.e(TAG, "front open call failed (try ${openRetries + 1})", it)
                if (texture != null && openRetries++ < OPEN_RETRIES) handler.postDelayed({ openNow() }, 1000L)
            }
    }

    private val orientation =
        object : OrientationEventListener(context) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) deviceRotation = ((o + 45) / 90 * 90) % 360
            }
        }

    val listener =
        object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = open(st)

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                texture = null
                close()
                return true
            }
        }

    private fun pickCamera() {
        cameraId =
            (if (useBack) lensOpen ?: backRawId else rawCameraId)
                ?: error("no ${if (useBack) "back" else "front"} camera with RAW")
        chars = manager.getCameraCharacteristics(lensPhysical ?: cameraId)
    }

    @SuppressLint("MissingPermission")
    fun open(st: SurfaceTexture) {
        texture = st
        handler.post {
            try {
                pickCamera()
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
                val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width * it.height }
                val sizes = map.getOutputSizes(SurfaceTexture::class.java)
                val pv =
                    sizes
                        .filter { it.width * 3 == it.height * 4 && it.width <= 1920 }
                        .maxByOrNull { it.width * it.height }
                        ?: sizes.filter { it.width <= 1920 }.maxBy { it.width * it.height }
                st.setDefaultBufferSize(pv.width, pv.height)
                previewSurface = Surface(st)
                ringSize = ringFor(rawSize.width, rawSize.height)
                reader =
                    ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, ringSize + 2).apply {
                        setOnImageAvailableListener({ onRaw(it) }, handler)
                    }
                // Night's ISP frames: the largest YUV size with the sensor's aspect. Full-sensor YUV is
                // often listed only among the high-resolution (slower) sizes; night frames are long
                // anyway. If the camera refuses that session, the next candidate is tried, then none.
                val same = { z: Size -> z.width.toLong() * rawSize.height == z.height.toLong() * rawSize.width }
                val hi = map.getHighResolutionOutputSizes(ImageFormat.YUV_420_888)?.filter(same).orEmpty()
                val reg = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
                yuvCandidates =
                    (hi.sortedByDescending { it.width * it.height } +
                            (reg.filter(same).maxByOrNull { it.width * it.height }
                                ?: reg.maxByOrNull { it.width * it.height }))
                        .filterNotNull()
                        .distinct()
                        .drop(yuvTry)
                val ys = yuvCandidates.firstOrNull()
                yuvReader =
                    if (ys == null) null
                    else
                        ImageReader.newInstance(ys.width, ys.height, ImageFormat.YUV_420_888, YUV_IMAGES).apply {
                            setOnImageAvailableListener({ onYuv(it) }, handler)
                        }
                Log.i(TAG, "front open id=$cameraId raw=$rawSize ring=$ringSize preview=$pv yuv=$ys")
                placeholderColour = NativePipeline.dngIsPlaceholder(chars)
                Log.i(
                    TAG,
                    "colour camera $cameraId: DNG matrices ${if (placeholderColour) "are PLACEHOLDERS -> live ISP colour fit on" else "are a real calibration"}",
                )
                openAttempts = 0
                waitingFor = null
                openNow()
                orientation.enable()
                sensors?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
                    sensors.registerListener(gyro, it, SensorManager.SENSOR_DELAY_GAME, handler)
                }
            } catch (t: Throwable) {
                // The camera service may be restarting (provider crash: "unknown device"): try again.
                Log.e(TAG, "front open failed (try ${openRetries + 1})", t)
                if (openRetries++ < OPEN_RETRIES) handler.postDelayed({ if (texture === st) open(st) }, 1000L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private val deviceCallback =
        object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                openPending = false
                openRetries = 0
                Log.i(TAG, "camera ${d.id} opened")
                waitingFor = null
                openAttempts = 0
                val ps = previewSurface
                val rd = reader
                if (ps == null || rd == null) {
                    // Closed while the camera was opening (app paused or switched away).
                    d.close()
                    return
                }
                device = d
                createSession(d)
            }

            override fun onClosed(d: CameraDevice) {
                closingDevices -= d
                Log.i(TAG, "camera ${d.id} closed")
                if (deferSince != 0L) handler.post { if (deferSince != 0L) openNow() }
            }

            override fun onDisconnected(d: CameraDevice) {
                openPending = false
                Log.w(TAG, "front disconnected camera=${d.id}: reopening when it is available again")
                d.close()
                device = null
                if (texture != null) waitingFor = cameraId
            }

            override fun onError(d: CameraDevice, error: Int) {
                Log.e(TAG, "front device error $error attempt=$openAttempts")
                openPending = false
                d.close()
                device = null
                val busy = error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE
                if (busy && texture != null && openAttempts++ < 10) {
                    waitingFor = cameraId
                    handler.postDelayed(
                        { if (waitingFor == cameraId && texture != null) openNow() },
                        300L * openAttempts,
                    )
                }
            }
        }

    /** Preview + RAW, plus the full-size YUV stream when the camera takes all three (else without it). */
    private fun createSession(d: CameraDevice) {
        val ps = previewSurface ?: return
        val rd = reader ?: return
        val yr = yuvReader
        val phys = lensPhysical
        fun oc(s: Surface) = OutputConfiguration(s).apply { if (phys != null) setPhysicalCameraId(phys) }
        val outputs = listOfNotNull(oc(ps), oc(rd.surface), yr?.let { oc(it.surface) })
        Log.i(TAG, "session camera=$cameraId physical=${phys ?: "-"} outputs=${outputs.size}")
        pendingYuv = yr != null
        runCatching {
            d.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, sessionCallback)
            )
        }
            .onFailure { Log.w(TAG, "front session create failed (camera closing): ${it.message}") }
    }

    @Volatile private var pendingYuv = false

    private val sessionCallback =
        object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                session = s
                yuvInSession = pendingYuv
                Log.i(TAG, "front session configured yuv=$yuvInSession")
                if (night) onNightSource?.invoke(!(yuvInSession && yuvReader != null))
                afScan = false
                s.setRepeatingRequest(buildRequest(s.device), captureCallback, handler)
                handler.removeCallbacks(longCheck)
                handler.postDelayed(longCheck, 1000L)
                handler.removeCallbacks(exposureCheck)
                handler.postDelayed(exposureCheck, EV_CHECK_MS)
                handler.removeCallbacks(autoCalRun)
                handler.postDelayed(autoCalRun, AUTO_CAL_MS)
                handler.postDelayed({ if (session === s) scanFocus(s, "open") }, AF_OPEN_DELAY_MS)
                cal = null
                if (photoZsl) onPhotoReady?.invoke(calId)
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (pendingYuv) {
                    val bad = yuvReader
                    yuvTry++
                    val next = yuvCandidates.getOrNull(1)
                    Log.w(
                        TAG,
                        "front session with YUV ${bad?.width}x${bad?.height} refused: retrying with ${next ?: "no YUV (Night uses RAW)"}",
                    )
                    runCatching { bad?.close() }
                    yuvCandidates = yuvCandidates.drop(1)
                    yuvReader = next?.let { z ->
                        ImageReader.newInstance(z.width, z.height, ImageFormat.YUV_420_888, YUV_IMAGES).apply {
                            setOnImageAvailableListener({ onYuv(it) }, handler)
                        }
                    }
                    yuvInSession = false
                    device?.let { createSession(it) }
                    return
                }
                Log.e(TAG, "front session config failed")
            }
        }

    private fun buildRequest(d: CameraDevice): CaptureRequest = requestBuilder(d).build()

    /**
     * Shutter press: the lens stays exactly where it is. Autofocus is switched off at the lens's current position (no
     * new scan) for the preview and the whole burst; it comes back after. Returns the frozen distance, or null when the
     * lens cannot be held manually.
     */
    private fun focusLock(s: CameraCaptureSession): Float? {
        val manual = (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f
        var last = synchronized(results) { results.maxByOrNull { it.key }?.value }
        val until = SystemClock.elapsedRealtime() + AF_FINISH_MS
        while (
            last?.get(CaptureResult.CONTROL_AF_STATE) == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN &&
                SystemClock.elapsedRealtime() < until
        ) {
            Thread.sleep(30)
            last = synchronized(results) { results.maxByOrNull { it.key }?.value }
        }
        val d = last?.get(CaptureResult.LENS_FOCUS_DISTANCE)
        if (!manual || d == null) {
            Log.i(TAG, "night focus not frozen (manual=$manual distance=$d)")
            return null
        }
        focusFrozen = d
        s.setRepeatingRequest(buildRequest(s.device), captureCallback, handler)
        Log.i(
            TAG,
            "night focus frozen at distance=$d (af was ${last.get(CaptureResult.CONTROL_AF_STATE)}, lens ${last.get(CaptureResult.LENS_STATE)}, scan=$afScan)",
        )
        return d
    }

    private fun focusUnlock(s: CameraCaptureSession) {
        focusFrozen = null
        runCatching { s.setRepeatingRequest(buildRequest(s.device), captureCallback, handler) }
    }

    /** Lens position held from the shutter press to the end of the burst (null = autofocus runs). */
    @Volatile private var focusFrozen: Float? = null

    /** Focus/metering point the user tapped (normalized sensor coordinates), applied to every request. */
    @Volatile private var tapRegion: MeteringRectangle? = null

    @Volatile private var faces: Array<Face> = emptyArray()
    @Volatile private var afState = 0
    /** Focus/metering region on the tracked subject (SubjectTracker); a tap's region wins over it. */
    @Volatile private var trackRegion: MeteringRectangle? = null
    private var trackScanAt = 0L
    private var trackScanned: RectF? = null
    private var trackScannedGen = -1
    private var trackSentAt = 0L
    private var trackSent: RectF? = null

    /** The tracker runs on our own viewfinder while it shows a live, unfrozen preview (not Night). */
    fun trackable(): Boolean = session != null && !night && focusFrozen == null && nightSink == null

    fun tapActive(): Boolean = tapRegion != null

    fun shooting(): Boolean = !collecting

    fun afFocused(): Boolean =
        afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
            afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED

    fun deviceRotationNow(): Int = deviceRotation

    private fun sensorDeg(): Int = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (useBack) 90 else 270

    /** Faces the camera found, as viewfinder boxes (0..1); eyes, when given, narrow the box to them. */
    fun facesInView(): List<RectF> {
        if (!::chars.isInitialized) return emptyList()
        val act = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return emptyList()
        val so = ((sensorDeg() % 360) + 360) % 360
        val mirror = !useBack
        fun view(px: Float, py: Float): Pair<Float, Float> {
            val x = (px - act.left) / act.width()
            val y = (py - act.top) / act.height()
            val (u, v) =
                when (so) {
                    90 -> 1f - y to x
                    180 -> 1f - x to 1f - y
                    270 -> y to 1f - x
                    else -> x to y
                }
            return (if (mirror) 1f - u else u) to v
        }
        return faces
            .filter { it.score >= 30 }
            .map { f ->
                val b = f.bounds
                val (x1, y1) = view(b.left.toFloat(), b.top.toFloat())
                val (x2, y2) = view(b.right.toFloat(), b.bottom.toFloat())
                RectF(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
            }
    }

    /**
     * The tracked subject (viewfinder box) or null. Focus and metering move to it; a new focus scan runs when the
     * subject is new, moved clearly or changed size (came nearer or went away), at most every TRACK_SCAN_MS so the lens
     * does not hunt. The tap's region, while it holds, wins.
     */
    fun setTrack(box: RectF?, kind: String, gen: Int) {
        handler.post {
            val s = session ?: return@post
            if (box == null) {
                if (trackRegion != null) {
                    trackRegion = null
                    trackScanned = null
                    trackSent = null
                    trackScannedGen = -1
                    // never touch the repeating request during a burst (frozen focus, Night): it would change
                    // mid-capture
                    if (trackable())
                        runCatching { s.setRepeatingRequest(buildRequest(s.device), captureCallback, handler) }
                }
                return@post
            }
            val act = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            // where to focus inside the box: a face whole, a body's head and shoulders, an animal's front half
            val w = box.width()
            val h = box.height()
            val f =
                when (kind) {
                    "person" -> RectF(box.left + 0.2f * w, box.top, box.right - 0.2f * w, box.top + 0.4f * h)
                    "animal" -> RectF(box.left + 0.15f * w, box.top, box.right - 0.15f * w, box.top + 0.55f * h)
                    "face" -> box
                    else -> RectF(box.left + 0.2f * w, box.top + 0.2f * h, box.right - 0.2f * w, box.bottom - 0.2f * h)
                }
            val so = sensorDeg()
            val a = Depth.tapToSensor(f.left, f.top, so, !useBack)
            val c = Depth.tapToSensor(f.right, f.bottom, so, !useBack)
            val minHalf = 0.03f
            var x1 = minOf(a.x, c.x)
            var x2 = maxOf(a.x, c.x)
            var y1 = minOf(a.y, c.y)
            var y2 = maxOf(a.y, c.y)
            if (x2 - x1 < 2 * minHalf) {
                val m = (x1 + x2) / 2
                x1 = m - minHalf
                x2 = m + minHalf
            }
            if (y2 - y1 < 2 * minHalf) {
                val m = (y1 + y2) / 2
                y1 = m - minHalf
                y2 = m + minHalf
            }
            val l = (act.left + x1.coerceIn(0f, 1f) * act.width()).toInt()
            val t = (act.top + y1.coerceIn(0f, 1f) * act.height()).toInt()
            val r = (act.left + x2.coerceIn(0f, 1f) * act.width()).toInt().coerceAtLeast(l + 2)
            val bt = (act.top + y2.coerceIn(0f, 1f) * act.height()).toInt().coerceAtLeast(t + 2)
            trackRegion = MeteringRectangle(l, t, r - l, bt - t, MeteringRectangle.METERING_WEIGHT_MAX - 1)
            if (tapRegion != null) return@post
            val now = SystemClock.uptimeMillis()
            // moves count against the subjects own size: a big, close subjects box wobbles more between
            // detections without really moving (2026-12-15: a sitting dog re-scanned every second)
            fun far(p: RectF?, moveBy: Float, sizeBy: Float): Boolean {
                p ?: return true
                val d =
                    hypot(p.centerX() - box.centerX(), p.centerY() - box.centerY()) /
                        maxOf(0.25f, maxOf(p.width(), p.height()))
                val sz = (box.width() * box.height()) / (p.width() * p.height()).coerceAtLeast(1e-6f)
                return d > moveBy || sz > sizeBy || sz < 1f / sizeBy
            }
            // Focus depends on distance, not on where the subject is in the frame: scan for a new subject
            // or when it grew or shrank (came nearer or went away), never for a sideways move. Each scan
            // shows on contrast-AF phones (Poco X3 NFC: the viewfinder blurred while the lens swept), and
            // every request change can stall a HAL's pipeline (Poco viewfinder fell to 13-22 fps with
            // metering updates every 250 ms, 2026-12-15).
            if ((gen != trackScannedGen || far(trackScanned, 99f, 1.35f)) && now - trackScanAt >= TRACK_SCAN_MS) {
                trackScannedGen = gen
                trackScanAt = now
                trackScanned = RectF(box)
                trackSentAt = now
                trackSent = RectF(box)
                scanFocus(s, "track $kind")
            } else if (far(trackSent, 0.4f, 1.25f) && now - trackSentAt >= TRACK_SEND_MS) {
                // metering follows the subject between scans (no new scan: the lens stays put)
                trackSentAt = now
                trackSent = RectF(box)
                runCatching { s.setRepeatingRequest(buildRequest(s.device), captureCallback, handler) }
            }
        }
    }

    /** Tap to focus on our own RAW viewfinder: region on the tapped point, then an AF trigger to lock there. */
    fun focusAt(x: Float, y: Float) {
        val act = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val hw = (act.width() * 0.06f).toInt()
        val hh = (act.height() * 0.06f).toInt()
        val cx = (act.left + x.coerceIn(0f, 1f) * act.width()).toInt()
        val cy = (act.top + y.coerceIn(0f, 1f) * act.height()).toInt()
        val l = (cx - hw).coerceIn(act.left, act.right - 2 * hw)
        val t = (cy - hh).coerceIn(act.top, act.bottom - 2 * hh)
        tapRegion = MeteringRectangle(l, t, 2 * hw, 2 * hh, MeteringRectangle.METERING_WEIGHT_MAX - 1)
        handler.post {
            val s = session ?: return@post
            scanFocus(s, "tap %.2f,%.2f".format(x, y))
        }
    }

    /**
     * A real focus scan (AF_MODE_AUTO + trigger): the lens sweeps, locks on the sharpest position and stays there.
     * Continuous AF on some HALs (Poco X3 NFC) never scans in low light and reports "focused" with the lens parked at
     * hyperfocal; a triggered scan works there. Runs when the camera opens, on tap, and when the phone settles after
     * being moved. Never during a burst.
     */
    private fun scanFocus(s: CameraCaptureSession, why: String) {
        if (focusFrozen != null || nightSink != null) return
        val afAll = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        if (CaptureRequest.CONTROL_AF_MODE_AUTO !in afAll) return
        runCatching {
            afScan = true
            s.setRepeatingRequest(buildRequest(s.device), captureCallback, handler)
            val c = requestBuilder(s.device)
            c.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            val b = requestBuilder(s.device)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            s.captureBurst(listOf(c.build(), b.build()), captureCallback, handler)
            scanTrace = 90
            scanLast = null
            Log.i(TAG, "focus scan ($why) region=$tapRegion")
        }
            .onFailure { Log.w(TAG, "focus scan failed ($why)", it) }
    }

    @Volatile private var afScan = false
    /** Frames left to log AF state changes after a scan starts. */
    private var scanTrace = 0
    private var scanLast: Int? = null
    private var moved = false
    private var stillSince = 0L

    /** Gyro (handler thread): a clear move, then AF_SETTLE_NS of stillness, re-scans focus. */
    private fun settleCheck(tNs: Long, w: Float) {
        if (w > AF_MOVE_RAD_S) {
            moved = true
            stillSince = 0L
            return
        }
        if (!moved) return
        if (w > AF_STILL_RAD_S) {
            stillSince = 0L
            return
        }
        if (stillSince == 0L) stillSince = tNs
        if (tNs - stillSince >= AF_SETTLE_NS) {
            moved = false
            stillSince = 0L
            if (trackRegion != null) return // a tracked subject: the tracker decides when to scan
            tapRegion = null
            session?.let { scanFocus(it, "settled") }
        }
    }

    private fun requestBuilder(d: CameraDevice): CaptureRequest.Builder {
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG)
        // No rotate-and-crop: left on AUTO, Android's camera compat mode may rotate, crop and stretch the
        // preview of a portrait app (2026-12-15 Pixel: viewfinder zoomed in and squeezed after the app
        // started, fixed only by reopening the camera). Our own code handles rotation.
        val rcAll = chars.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES) ?: intArrayOf()
        if (CaptureRequest.SCALER_ROTATE_AND_CROP_NONE in rcAll)
            b.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
        // faces from the camera itself (FULL adds eyes) for the subject tracker
        val fdAll = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: intArrayOf()
        listOf(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE)
            .firstOrNull { it in fdAll }
            ?.let { b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, it) }
        (tapRegion ?: trackRegion)?.let { r ->
            if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0)
                b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(r))
            if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0)
                b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(r))
        }
        val afAll = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        // every request (also AF triggers) carries the same AF mode as the preview, or the trigger is lost
        if (afScan && CaptureRequest.CONTROL_AF_MODE_AUTO in afAll) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
        } else if (CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afAll) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        focusFrozen?.let { d ->
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, d)
        }
        b.addTarget(previewSurface!!)
        val zsl = photoZsl
        if (zsl) {
            b.addTarget(yuvReader!!.surface)
            // Ring frames processed as the sharp post-press frames were (2026-12-15: Poco NR MINIMAL + edge
            // HIGH_QUALITY gave detail 22.6; its zero-shutter-lag modes gave soft, blotchy frames, 7.4).
            // Noise reduction MINIMAL, else OFF (FAST smeared the wood grain on the Pixel 10 Pro); edge
            // enhancement HIGH_QUALITY where offered.
            val nrAll = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            listOf(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                .firstOrNull { it in nrAll }
                ?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            val edAll = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
            if (CaptureRequest.EDGE_MODE_HIGH_QUALITY in edAll)
                b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
        } else {
            b.addTarget(reader!!.surface)
        }
        val scenes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) ?: intArrayOf()
        // Face priority only on fixed-focus cameras: a scene mode lets the HAL override the AF mode
        // (sceneModeOverrides, hidden from apps), and some HALs (Poco X3 NFC) force AF OFF in every
        // scene mode, which parked the lens at hyperfocal for the whole session.
        val hasAf = (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f
        val face = CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY in scenes && !hasAf
        if (face) {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
            b.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY)
        } else {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)

        // Photo's ring: hold 30 fps (exposure <= 33 ms). With [15, 30] the AE stretched frames to 67 ms in
        // dim rooms: the viewfinder fell to 15 fps and smeared when moved, and the ring frames were blurry
        // (2026-12-15 Pixel). Short frames, more of them merged, is how burst photography beats noise;
        // long exposures are Night's job.
        val fps =
            chars
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)!!
                .filter { it.upper == 30 }
                .let { r -> if (photoZsl) r.maxByOrNull { it.lower } else r.minByOrNull { it.lower } }
        if (fps != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)

        val step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)!!.toFloat()
        val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)!!
        val steps = (evTarget / step).roundToInt().coerceIn(range.lower, range.upper)
        evComp = steps * step
        evBase = (EV_START / step).roundToInt().coerceIn(range.lower, range.upper) * step
        // Photo frames come out of the ISP as they are: its own exposure and tone (no darker exposure with a
        // lifting curve, which is for the RAW path's highlights).
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, if (zsl) 0 else steps)

        val tmModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
        val curveOk = CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE in tmModes
        if (curveOk && !zsl) {
            val lift = 2f.pow(-evComp)
            val n = 32
            val pts = FloatArray(n * 2)
            for (i in 0 until n) {
                val x = i / (n - 1f)
                pts[i * 2] = x
                pts[i * 2 + 1] = srgb((x * lift).coerceAtMost(1f))
            }
            b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(pts, pts, pts))
        }
        Log.i(
            TAG,
            "front request zsl=$zsl ev=$evComp fps=$fps previewLift=${curveOk && !zsl} af=${CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afAll} facePriority=$face hasAf=$hasAf",
        )
        return b
    }

    private var vfCount = 0
    private var vfStart = 0L
    private val captureCallback =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                onResult?.let { cb ->
                    if (::chars.isInitialized && ::cameraId.isInitialized) cb(result, cameraId, chars)
                }
                result.get(CaptureResult.STATISTICS_FACES)?.let { faces = it }
                afState = result.get(CaptureResult.CONTROL_AF_STATE) ?: afState
                // viewfinder health, every ~5 s: frames per second and rolling-shutter skew (warp when moving)
                if (vfCount++ == 0 || ts < vfStart || ts - vfStart > 10_000_000_000L) {
                    vfStart = ts
                    vfCount = 1
                } // new session or a pause: restart the count
                if (ts - vfStart >= 5_000_000_000L) {
                    Log.i(
                        TAG,
                        "viewfinder ${"%.1f".format((vfCount - 1) * 1e9 / (ts - vfStart))} fps zsl=$photoZsl " +
                            "rotateCrop=${result.get(CaptureResult.SCALER_ROTATE_AND_CROP)} " +
                            "skew=${(result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0) / 1000}us " +
                            "exp=${(result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0) / 1000}us",
                    )
                    vfCount = 0
                }
                if (r.tag === NIGHT_TAG || r.tag === LADDER_TAG) {
                    if (r.tag === LADDER_TAG) ladderTs.add(ts)
                    nightTs.add(ts)
                    checkNightDone()
                }
                if (scanTrace > 0) {
                    val st = result.get(CaptureResult.CONTROL_AF_STATE)
                    if (st != scanLast) {
                        Log.i(
                            TAG,
                            "focus scan af=$st lens=${result.get(CaptureResult.LENS_STATE)} distance=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)}",
                        )
                        scanLast = st
                    }
                    scanTrace--
                }
                synchronized(results) { results[ts] = result }
            }
        }

    private fun onRaw(r: ImageReader) {
        val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return
        probe?.let { pr ->
            if (pr.raw == null && pr.ts != 0L && img.timestamp == pr.ts) {
                pr.raw = rawSamples(img)
                pr.check()
            }
        }
        cal?.let { c ->
            if (c.raw == null && c.ts != 0L && img.timestamp == c.ts) {
                c.raw = ColorCal.rawBlocks(img, chars)
                img.close()
                calCheck(c)
                return
            }
        }
        nightSink?.let { sink ->
            if (nightIsYuv) {
                img.close()
                return
            }
            if (sink.size < nightWant + 12) {
                val p = img.planes[0]
                val h = NativePipeline.copyRaw(p.buffer, p.rowStride, img.width, img.height)
                if (h != 0L) sink.add(img.timestamp to h)
            }
            img.close()
            checkNightDone()
            return
        }
        if (!collecting) {
            img.close()
            return
        }
        synchronized(ring) {
            ring.addLast(img)
            while (ring.size > ringSize) ring.removeFirst().close()
        }
    }

    private fun onYuv(r: ImageReader) {
        val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return
        probe?.let { pr ->
            if (pr.yuv == null && pr.ts != 0L && img.timestamp == pr.ts) {
                pr.yuv = lumaSamples(img)
                pr.check()
            }
        }
        cal?.let { c ->
            if (c.yuv == null && c.ts != 0L && img.timestamp == c.ts) {
                c.yuv = ColorCal.yuvBlocks(img)
                calCheck(c)
            }
        }
        val sink = nightSink
        if (sink == null && collecting && photoZsl) {
            synchronized(yuvRing) {
                yuvRing.addLast(img)
                while (yuvRing.size > PHOTO_MAX_FRAMES) yuvRing.removeFirst().close()
            }
            return
        }
        if (sink != null && nightIsYuv && sink.size < nightWant + 4) {
            lumaSamples(img)?.let { a ->
                if (a.isNotEmpty()) {
                    a.sort()
                    nightMedians.add(a[a.size / 2])
                }
            }
            val p = img.planes
            val h =
                NativePipeline.copyYuv(
                    p[0].buffer,
                    p[0].rowStride,
                    p[1].buffer,
                    p[2].buffer,
                    p[1].rowStride,
                    p[1].pixelStride,
                    img.width,
                    img.height,
                )
            if (h != 0L) sink.add(img.timestamp to h)
        }
        img.close()
        checkNightDone()
    }

    private fun rotationNow(): Int {
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (useBack) 90 else 270
        return if (useBack) (sensor + deviceRotation) % 360 else (sensor - deviceRotation + 360) % 360
    }

    private fun toBurst(images: List<Image>, ev: Float, what: String): Burst? {
        if (images.isEmpty()) return null
        val w = images[0].width
        val h = images[0].height
        val frames = images.mapNotNull { img ->
            val result = synchronized(results) { results[img.timestamp] } ?: return@mapNotNull null
            val plane = img.planes[0]
            val handle = NativePipeline.copyRaw(plane.buffer, plane.rowStride, w, h)
            if (handle == 0L) null else RawFrame(handle, result)
        }
        val rotation = rotationNow()
        Log.i(
            TAG,
            "$what frames=${images.size} matched=${frames.size} ${w}x$h rot=$rotation dev=$deviceRotation back=$useBack",
        )
        if (frames.isEmpty()) return null
        // The merge aligns every frame onto the last one: make that the sharpest of the newest few
        // (hand shake during each exposure from the gyroscope), so one shaken frame never sets the detail.
        val blur = blurOf(frames, focalPx(w))
        val cand = (frames.size - REF_CANDIDATES).coerceAtLeast(0) until frames.size
        val best = cand.minByOrNull { blur[it] } ?: frames.lastIndex
        val ordered = frames.filterIndexed { i, _ -> i != best } + frames[best]
        // Tone for the exposure the reference was really taken at (the ring follows the scene).
        val step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()
        val refEv =
            frames[best].result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)?.let { c -> step?.let { c * it } }
                ?: ev
        Log.i(
            TAG,
            "$what ref=#$best of ${frames.size} blur=${blur.joinToString(",") { "%.1f".format(it) }}px ev=%.2f"
                .format(refEv),
        )
        return Burst(ordered, w, h, chars, refEv, rotation, ispColour = ColorCal.ispMatrixFor(context, calId, chars))
    }

    /** Night frames as they arrive: copied to native memory at once, so the camera buffers never run out. */
    @Volatile private var nightSink: MutableList<Pair<Long, Long>>? = null
    /** Sensor timestamps of the results of our tagged night requests. */
    private val nightTs = Collections.synchronizedSet(HashSet<Long>())
    private val ladderTs = Collections.synchronizedSet(HashSet<Long>())

    private fun checkNightDone() {
        val sink = nightSink ?: return
        val ours = synchronized(sink) { sink.count { it.first in nightTs } }
        if (ours >= nightWant) nightDone?.countDown()
    }

    @Volatile private var nightWant = 0
    @Volatile private var nightDone: CountDownLatch? = null

    /** Recent gyroscope samples, newest last: timestamp (ns) and angular rate per axis (rad/s). */
    private class Gyro(val t: Long, val x: Float, val y: Float, val z: Float)

    private val gyroLog = ArrayDeque<Gyro>()

    /**
     * Is the phone on a support? Night Sight's camera stability detection (Liba et al. 2019, 2.3): the mean angular
     * speed over STABLE_WINDOW_NS before the press, leaving out the STABLE_PRESS_NS nearest to it (the press shakes
     * even a phone on a tripod, for a few hundred ms, as much as a hand).
     */
    private val stability: Float
        get() {
            val now = SystemClock.elapsedRealtimeNanos()
            val g =
                synchronized(gyroLog) { gyroLog.filter { it.t in (now - STABLE_WINDOW_NS)..(now - STABLE_PRESS_NS) } }
            if (g.size < 2) return 0f
            var sum = 0.0
            var tt = 0.0
            for (k in 0 until g.size - 1) {
                val dt = (g[k + 1].t - g[k].t) / 1e9
                sum += sqrt((g[k].x * g[k].x + g[k].y * g[k].y + g[k].z * g[k].z).toDouble()) * dt
                tt += dt
            }
            return if (tt > 0) (sum / tt).toFloat() else 0f
        }

    /**
     * Hand shake that blurs a frame (rad/s): over the same window, the angle turned in each SHAKE_BIN_NS bin (axes
     * integrated separately, so sensor noise and tremor back and forth cancel as they do in an exposure) over the bin
     * time; the 75th percentile.
     */
    private val shake: Float
        get() {
            val now = SystemClock.elapsedRealtimeNanos()
            val g =
                synchronized(gyroLog) { gyroLog.filter { it.t in (now - STABLE_WINDOW_NS)..(now - STABLE_PRESS_NS) } }
            if (g.size < 2) return 0f
            val rates = ArrayList<Float>()
            var i = 0
            while (i < g.size - 1) {
                val t0 = g[i].t
                var ax = 0.0
                var ay = 0.0
                var az = 0.0
                var j = i
                while (j < g.size - 1 && g[j].t - t0 < SHAKE_BIN_NS) {
                    val dt = (g[j + 1].t - g[j].t) / 1e9
                    ax += g[j].x * dt
                    ay += g[j].y * dt
                    az += g[j].z * dt
                    j++
                }
                val span = (g[j].t - t0) / 1e9
                if (span > 0) rates.add((sqrt(ax * ax + ay * ay + az * az) / span).toFloat())
                i = maxOf(j, i + 1)
            }
            rates.sort()
            return if (rates.isEmpty()) 0f else rates[(rates.size * 3) / 4]
        }

    /**
     * Test builds (debug, dev): the gyroscope around a night shot (3 s before the press to now) as CSV in the app's
     * external files (adb pull, no run-as needed), for tuning stability detection on real data.
     */
    private fun dumpGyro(pressAt: Long) {
        if (!BuildConfig.RAW_DUMP) return
        runCatching {
            val g = synchronized(gyroLog) { gyroLog.filter { it.t >= pressAt - 3_000_000_000L } }
            val f =
                File(context.getExternalFilesDir(null) ?: context.filesDir, "gyro_${System.currentTimeMillis()}.csv")
            f.bufferedWriter().use { w ->
                w.write("t_ms,x,y,z\n")
                for (e in g) w.write("%.2f,%.5f,%.5f,%.5f\n".format((e.t - pressAt) / 1e6, e.x, e.y, e.z))
            }
            Log.i(TAG, "gyro dump ${f.name} ${g.size} samples")
        }
    }

    private val sensors = context.getSystemService(SensorManager::class.java)
    private val gyro =
        object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val w = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
                synchronized(gyroLog) {
                    gyroLog.addLast(Gyro(e.timestamp, e.values[0], e.values[1], e.values[2]))
                    while (gyroLog.size > 2 && gyroLog.first().t < e.timestamp - GYRO_KEEP_NS) gyroLog.removeFirst()
                }
                settleCheck(e.timestamp, w)
            }

            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }

    /** One colour calibration frame (ColorCal): RAW patches, ISP patches and the result, matched by timestamp. */
    private class Cal(val at: Long, val auto: Boolean = false) {
        @Volatile var ts = 0L
        @Volatile var raw: ColorCal.RawBlocks? = null
        @Volatile var yuv: ColorCal.YuvBlocks? = null
        @Volatile var res: TotalCaptureResult? = null
    }

    @Volatile private var cal: Cal? = null
    private val calExec = Executors.newSingleThreadExecutor { r -> Thread(r, "colour-cal") }
    /** The running one-time colour calibration (null: none). */
    @Volatile private var calSession: ColorCal.Session? = null
    private var calStarted = 0L
    private var calStep: ((Int, String) -> Unit)? = null
    /** Guided calibration: the object being measured (0-based), good frames of it in a row, since when. */
    private var calObj = 0
    private var calGood = 0
    private var calObjAt = 0L
    private var calWhy: String? = null
    private var calDone: ((ColorCal.Outcome) -> Unit)? = null

    /**
     * One-time colour calibration (the owner points the camera at colourful things): a frame to RAW and ISP together
     * every CAL_EVERY_MS while the owner holds something red, green, then blue, one at a time.
     */
    fun calibrateColours(onStep: (Int, String) -> Unit, onDone: (ColorCal.Outcome) -> Unit) {
        handler.post {
            calSession = ColorCal.Session()
            calStarted = SystemClock.uptimeMillis()
            calObj = 0
            calGood = 0
            calObjAt = calStarted
            calWhy = null
            calStep = onStep
            calDone = onDone
            handler.removeCallbacks(calRun)
            handler.post(calRun)
        }
    }

    /** Enough seen (or time is up): fit and keep, then report. */
    private fun finishCal(sess: ColorCal.Session) {
        if (calSession !== sess) return
        calSession = null
        handler.removeCallbacks(calRun)
        val id = calId
        calExec.execute {
            val o = runCatching {
                ColorCal.finish(context, id, sess)
            }
                .getOrElse {
                    Log.w(TAG, "colour cal finish failed", it)
                    ColorCal.Outcome(false, "Colour calibration failed.")
                }
            handler.post {
                calDone?.invoke(o)
                calDone = null
                calStep = null
            }
        }
    }

    private fun calEnd(o: ColorCal.Outcome) {
        handler.removeCallbacks(calRun)
        calSession = null
        cal = null
        calDone?.invoke(o)
        calDone = null
        calStep = null
    }

    /** The open camera's DNG matrices are placeholders: its colour is fitted live from its ISP. */
    @Volatile private var placeholderColour = false

    /** Every AUTO_CAL_MS while a placeholder camera's viewfinder runs: one RAW + ISP pair for ColorCal.autoAdd. */
    private val autoCalRun =
        object : Runnable {
            override fun run() {
                handler.postDelayed(this, AUTO_CAL_MS)
                if (!placeholderColour) return
                val s = session ?: return
                val rd = reader ?: return
                val yr = yuvReader ?: return
                if (
                    !yuvInSession ||
                        calSession != null ||
                        !collecting ||
                        nightSink != null ||
                        focusFrozen != null ||
                        probe != null
                )
                    return
                cal?.let { if (SystemClock.uptimeMillis() - it.at < 1500) return }
                val c = Cal(SystemClock.uptimeMillis(), auto = true)
                cal = c
                runCatching {
                    val b = requestBuilder(s.device)
                    b.addTarget(rd.surface)
                    b.addTarget(yr.surface)
                    s.capture(
                        b.build(),
                        object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureStarted(
                                x: CameraCaptureSession,
                                r: CaptureRequest,
                                ts: Long,
                                n: Long,
                            ) {
                                c.ts = ts
                            }

                            override fun onCaptureCompleted(
                                x: CameraCaptureSession,
                                r: CaptureRequest,
                                res: TotalCaptureResult,
                            ) {
                                captureCallback.onCaptureCompleted(x, r, res)
                                c.res = res
                                calCheck(c)
                            }

                            override fun onCaptureFailed(
                                x: CameraCaptureSession,
                                r: CaptureRequest,
                                f: CaptureFailure,
                            ) {
                                if (cal === c) cal = null
                            }
                        },
                        handler,
                    )
                }
                    .onFailure {
                        cal = null
                        Log.w(TAG, "colour isp-fit capture failed: ${it.message}")
                    }
            }
        }

    private val calRun =
        object : Runnable {
            override fun run() {
                val sess = calSession ?: return
                val now = SystemClock.uptimeMillis()
                if (now - calStarted > CAL_MAX_MS) {
                    finishCal(sess)
                    return
                }
                // this object is taking long: say why (from the last frame), keep trying
                if (now - calObjAt > CAL_HINT_MS) {
                    calObjAt = now
                    calStep?.invoke(calObj, calWhy ?: "This one doesn't work: try another colourful thing.")
                }
                handler.postDelayed(this, CAL_EVERY_MS)
                val s = session ?: return
                val rd = reader ?: return
                cal?.let { if (SystemClock.uptimeMillis() - it.at < 1500) return }
                if (!photoZsl || !collecting || nightSink != null || focusFrozen != null || probe != null) return
                val c = Cal(SystemClock.uptimeMillis())
                cal = c
                runCatching {
                    val b = requestBuilder(s.device)
                    b.addTarget(rd.surface)
                    s.capture(
                        b.build(),
                        object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureStarted(
                                x: CameraCaptureSession,
                                r: CaptureRequest,
                                ts: Long,
                                n: Long,
                            ) {
                                c.ts = ts
                            }

                            override fun onCaptureCompleted(
                                x: CameraCaptureSession,
                                r: CaptureRequest,
                                res: TotalCaptureResult,
                            ) {
                                captureCallback.onCaptureCompleted(x, r, res)
                                c.res = res
                                calCheck(c)
                            }

                            override fun onCaptureFailed(
                                x: CameraCaptureSession,
                                r: CaptureRequest,
                                f: CaptureFailure,
                            ) {
                                if (cal === c) cal = null
                            }
                        },
                        handler,
                    )
                }
                    .onFailure {
                        cal = null
                        Log.w(TAG, "colour cal capture failed: ${it.message}")
                    }
            }
        }

    private fun calCheck(c: Cal) {
        val raw = c.raw ?: return
        val yuv = c.yuv ?: return
        val res = c.res ?: return
        if (cal === c) cal = null
        if (c.auto) {
            val id = calId
            val ch = chars
            calExec.execute {
                runCatching { ColorCal.autoAdd(context, id, ch, res, raw, yuv) }
                    .onFailure { Log.w(TAG, "colour isp-fit frame failed", it) }
            }
            return
        }
        val sess = calSession ?: return
        val ch = chars
        calExec.execute {
            val st = runCatching {
                ColorCal.add(sess, ch, res, raw, yuv)
            }
                .onFailure { Log.w(TAG, "colour cal frame failed", it) }
                .getOrNull()
            handler.post {
                if (calSession !== sess || st == null) return@post
                // a good frame of this object: enough patches of the colour asked for (red, green, blue in turn)
                val name = CAL_NAMES[calObj.coerceIn(0, CAL_NAMES.lastIndex)]
                val hit = CAL_TARGETS[calObj.coerceIn(0, CAL_TARGETS.lastIndex)].sumOf { st.hues[it] }
                calWhy =
                    when {
                        st.problem != null -> st.problem
                        hit < CAL_COLOURFUL ->
                            "Not ${name.uppercase()} enough: point at something clearly $name, in good light, filling more of the frame."
                        else -> null
                    }
                calGood = if (calWhy == null) calGood + 1 else 0
                if (calGood < CAL_HOLD) return@post
                // this object is done
                for (h in 0 until 12) if (st.hues[h] >= CAL_HUE_PATCHES) sess.hues[h] = true
                calObj++
                calGood = 0
                calObjAt = SystemClock.uptimeMillis()
                Log.i(TAG, "colour cal object $calObj of $CAL_OBJECTS done, hues ${sess.hueCount}/12")
                if (calObj >= CAL_OBJECTS) finishCal(sess)
                else
                    calStep?.invoke(
                        calObj,
                        "Got it ✓ Now point at something ${CAL_NAMES[calObj].uppercase()} and hold still.",
                    )
            }
        }
    }

    /** Mean RAW level of a frame (0..1 of the white level), the brightest 2% (lamps) left out. */
    private class Probe {
        val done = CountDownLatch(1)
        @Volatile var ts = 0L
        @Volatile var e = 0.0
        @Volatile var raw: FloatArray? = null
        @Volatile var yuv: FloatArray? = null

        fun check() {
            if (raw != null && yuv != null && e > 0.0) done.countDown()
        }
    }

    @Volatile private var probe: Probe? = null
    /** Median luma of each ISP night frame as it arrives: what the exposure really gave. */
    private val nightMedians = Collections.synchronizedList(ArrayList<Float>())
    private val prefs by lazy { context.getSharedPreferences("gpcam", Context.MODE_PRIVATE) }

    /**
     * Correction to the probe's aim, learned from every shot of this camera: the ISP treats a long low-ISO frame a
     * little differently from the short high-ISO probe (2026-12-15 Pixel: aimed at 135, came out 105), so each shot
     * compares aim and result and the next one aims that much off.
     */
    private fun toneFixKey() = "night_tone_fix_$cameraId"

    /** Light of every 16th 2x2 Bayer cell (0..1 of white, black removed): what the sensor got. */
    private fun rawSamples(img: Image): FloatArray? = runCatching {
        val p = img.planes[0]
        val buf = p.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val black =
            chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.getOffsetForIndex(0, 0)?.toFloat() ?: 64f
        val white = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val out = ArrayList<Float>(80_000)
        var y = 0
        while (y + 1 < img.height) {
            var x = 0
            while (x + 1 < img.width) {
                var sum = 0
                for (dy in 0..1) for (dx in 0..1) sum +=
                    buf.getShort((y + dy) * p.rowStride + (x + dx) * 2).toInt() and 0xFFFF
                out += ((sum / 4f - black) / (white - black)).coerceIn(0f, 1f)
                x += 16
            }
            y += 16
        }
        out.toFloatArray()
    }
        .getOrNull()

    /** Luma (0..255) of a grid of pixels of an ISP frame: what the photo shows of that light. */
    private fun lumaSamples(img: Image): FloatArray? = runCatching {
        val p = img.planes[0]
        val buf = p.buffer.duplicate()
        val st = maxOf(1, img.width / 290)
        val out = ArrayList<Float>(80_000)
        var y = 0
        while (y < img.height) {
            var x = 0
            while (x < img.width) {
                out += (buf.get(y * p.rowStride + x * p.pixelStride).toInt() and 0xFF).toFloat()
                x += st
            }
            y += st
        }
        out.toFloatArray()
    }
        .getOrNull()

    /**
     * Exposure for ISP night frames, measured rather than assumed: phones differ in lens, sensor and above all in the
     * tone curve their ISP puts on the light (2026-12-15: the same RAW level came out median 159 on the Poco, 103 on
     * the Pixel). One short frame at exposure [e0] goes to both the RAW and the ISP output; its RAW levels and the
     * ISP's luma, matched by rank, are this phone's tone curve for this scene. From it: the exposure whose photo has
     * its median at YUV_OUT_MEDIAN with no more than NIGHT_CLIP_SHARE of it at white. Null when the frame does not come
     * (caller keeps [e0]).
     */
    private fun probeExposure(s: CameraCaptureSession, e0: Double, frozen: Float?): Double? {
        val yr = yuvReader ?: return null
        val rd = reader ?: return null
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        val isoTop =
            minOf(isoRange.upper, chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: isoRange.upper)
        val t = (e0 / isoTop).toLong().coerceIn(expRange.lower, minOf(PROBE_MAX_NS, expRange.upper))
        val iso = (e0 / t).toInt().coerceIn(isoRange.lower, isoTop)
        val pr = Probe()
        probe = pr
        try {
            val b = s.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            // no preview target: frames at a fixed exposure made the viewfinder jump in brightness (owner 2026-12-15);
            // it holds the last frame
            b.addTarget(rd.surface)
            b.addTarget(yr.surface)
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, t)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            if (frozen != null) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, frozen)
            }
            s.capture(
                b.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(x: CameraCaptureSession, r: CaptureRequest, ts: Long, n: Long) {
                        pr.ts = ts
                    }

                    override fun onCaptureCompleted(
                        x: CameraCaptureSession,
                        r: CaptureRequest,
                        res: TotalCaptureResult,
                    ) {
                        pr.e =
                            (res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: t).toDouble() *
                                (res.get(CaptureResult.SENSOR_SENSITIVITY) ?: iso)
                        pr.check()
                    }

                    override fun onCaptureFailed(x: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                        pr.done.countDown()
                    }
                },
                handler,
            )
            if (!pr.done.await(t / 1_000_000L + PROBE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "night probe: no frame (raw=${pr.raw != null} yuv=${pr.yuv != null}), keeping the estimate")
                return null
            }
            val raw = pr.raw ?: return null
            val luma = pr.yuv ?: return null
            if (raw.size < 1000 || luma.size < 1000 || pr.e <= 0.0) return null
            raw.sort()
            luma.sort()
            // Tone curve by rank: the q-th brightest RAW level became the q-th brightest luma.
            val n = 129
            val rq = FloatArray(n) { raw[(raw.size - 1) * it / (n - 1)] }
            val yq = FloatArray(n) { luma[(luma.size - 1) * it / (n - 1)] }
            val top = n - 1
            val lo = (top - 8).coerceAtLeast(0)
            val slope =
                if (rq[top] > rq[lo] * 1.05f && yq[lo] > 1f && yq[top] > yq[lo])
                    (ln(yq[top] / yq[lo]) / ln(rq[top] / rq[lo])).coerceIn(0.3f, 1f)
                else 0.45f
            fun tone(v: Float): Float =
                when {
                    v <= rq[0] -> if (rq[0] > 1e-6f) yq[0] * v / rq[0] else yq[0]
                    v >= rq[top] -> if (yq[top] >= CLIP_LUMA) 255f else minOf(255f, yq[top] * (v / rq[top]).pow(slope))
                    else -> {
                        var i = 0
                        while (rq[i + 1] < v) i++
                        val d = rq[i + 1] - rq[i]
                        if (d < 1e-7f) yq[i + 1] else yq[i] + (yq[i + 1] - yq[i]) * (v - rq[i]) / d
                    }
                }
            val rMed = raw[raw.size / 2]
            fun clipShare(k: Float): Float {
                // share of the frame whose luma reaches white at k x the probe's light (tone rises with level)
                var lo2 = 0
                var hi2 = raw.size
                while (lo2 < hi2) {
                    val m = (lo2 + hi2) / 2
                    if (tone(raw[m] * k) >= CLIP_LUMA) hi2 = m else lo2 = m + 1
                }
                return (raw.size - lo2).toFloat() / raw.size
            }
            val aim = (YUV_OUT_MEDIAN * prefs.getFloat(toneFixKey(), 1f)).coerceIn(40f, 230f)
            fun ok(k: Float) = tone(rMed * k) <= aim && clipShare(k) <= NIGHT_CLIP_SHARE
            var a = ln(1f / 16f)
            var z = ln(16f)
            val k =
                when {
                    ok(16f) -> 16f
                    !ok(1f / 16f) -> 1f / 16f
                    else -> {
                        repeat(30) {
                            val m = (a + z) / 2
                            if (ok(kotlin.math.exp(m))) a = m else z = m
                        }
                        kotlin.math.exp(a)
                    }
                }
            Log.i(
                TAG,
                "night probe ${t / 1000}us@iso$iso: median %.0f, white %.1f%% -> x%.2f: median %.0f (aim %.0f), white %.1f%% (estimate was x%.2f of the probe)"
                    .format(
                        tone(rMed),
                        100 * clipShare(1f),
                        k,
                        tone(rMed * k),
                        aim,
                        100 * clipShare(k),
                        e0 / pr.e,
                    ),
            )
            return pr.e * k
        } catch (t2: Throwable) {
            Log.w(TAG, "night probe failed", t2)
            return null
        } finally {
            probe = null
        }
    }

    private fun rawLevel(img: Image): Float? = runCatching {
        val p = img.planes[0]
        val buf = p.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val black =
            chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.getOffsetForIndex(0, 0)?.toFloat() ?: 64f
        val white = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val v = ArrayList<Float>(70_000)
        var y = 0
        while (y < img.height) {
            var x = 0
            while (x < img.width) {
                val raw = buf.getShort(y * p.rowStride + x * 2).toInt() and 0xFFFF
                v += ((raw - black) / (white - black)).coerceIn(0f, 1f)
                x += 16
            }
            y += 16
        }
        v.sort()
        val keep = v.subList(0, (v.size * 0.98f).toInt().coerceAtLeast(1))
        keep.sum() / keep.size
    }
        .getOrNull()

    /**
     * Highlight level of a RAW frame (0..1 of white): every 16th 2x2 Bayer cell, its brightest channel (a channel clips
     * first), the HI_QUANTILE quantile over the frame.
     */
    private fun rawHighlight(img: Image, quantile: Float = HI_QUANTILE): Float? = runCatching {
        val p = img.planes[0]
        val buf = p.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val black =
            chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.getOffsetForIndex(0, 0)?.toFloat() ?: 64f
        val white = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val hist = IntArray(1024)
        var n = 0
        var y = 0
        while (y + 1 < img.height) {
            var x = 0
            while (x + 1 < img.width) {
                var m = 0
                for (dy in 0..1) for (dx in 0..1) m =
                    maxOf(m, buf.getShort((y + dy) * p.rowStride + (x + dx) * 2).toInt() and 0xFFFF)
                hist[(((m - black) / (white - black)).coerceIn(0f, 1f) * 1023).toInt()]++
                n++
                x += 16
            }
            y += 16
        }
        var c = 0
        var i = 0
        while (i < 1023) {
            c += hist[i]
            if (c >= n * quantile) break
            i++
        }
        i / 1023f
    }
        .getOrNull()

    /** Focal length in RAW pixels: turns hand shake (rad/s) into blur (pixels/s). */
    private fun focalPx(rawW: Int): Float {
        val f = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4f
        val phys = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 6f
        val pix = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)?.width ?: rawW
        val act = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.width() ?: pix
        return f / (phys * (act.toFloat() / pix) / rawW)
    }

    /**
     * Night, after Google's Night Sight (Liba et al. 2019; HDR+ with Bracketing, 2021): positive shutter lag, a fresh
     * burst taken after the press. Brightness is metered on the newest RAW frame (the preview's auto exposure runs out
     * of time and gain in the dark, so it can't tell how dark it is). Motion metering on the gyroscope picks the time
     * per frame: the longest that keeps hand-shake blur under NIGHT_BLUR_PX, up to 1/3 s held and 1 s braced or on a
     * tripod. The frame count fills NIGHT_TIME_NS (6..15 frames, within the memory budget) and gain is what is left to
     * reach the metered exposure. Focus and white balance stay where the preview had them. [onPlan] gets the burst
     * length in ms right before the frames are requested (the screen counts it down).
     */
    fun nightBurst(onPlan: (Long) -> Unit = {}): Burst? {
        val pressAt = SystemClock.elapsedRealtimeNanos()
        val s = session ?: return null
        val rd = reader ?: return null
        val frozen = runCatching { focusLock(s) }.onFailure { Log.w(TAG, "night focus failed", it) }.getOrNull()
        val last = synchronized(results) { results.maxByOrNull { it.key }?.value } ?: return null
        val exp = last.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
        val iso = last.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(10_000L, 200_000_000L)
        val maxDur = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: NIGHT_STILL_MAX_NS

        val level = synchronized(ring) { ring.lastOrNull()?.let { rawLevel(it) } }
        val prevE = exp.toDouble() * iso
        val yuv = yuvInSession && yuvReader != null
        // Light in the scene: the exposure the camera's AE needs, as seconds at ISO 100.
        val s100 = prevE / 100.0 / 1e9
        // How much light each frame gets is measured on the sensor itself (mean RAW level of the newest
        // preview frame), never derived from the AE's time x ISO: that number depends on the lens
        // (f-number, pixel size) and on how dark each phone's AE keeps its preview (2026-12-15: Pixel
        // 10 Pro f/1.68 metered 0.14 s@ISO100 and got no brightening, the photo came out nearly black;
        // the Poco f/1.89 metered 5.8 s for a similar room). ISP frames get a lower target than RAW:
        // the phone's own tone curve already lifts them (0.08 keeps the Poco where the owner liked it).
        val lightTarget = if (yuv) YUV_NIGHT_TARGET else NIGHT_TARGET
        val eLight =
            (if (level != null && level > 1e-4f) prevE * lightTarget / level else prevE * 4).coerceIn(prevE, prevE * 64)
        // Highlights decide how far night may brighten: the brightest NIGHT_CLIP_SHARE of the frame
        // may reach white, the rest keeps its tones (2026-12-15 Poco: a white table filled 10 % of
        // the photo at 255, it looked like daytime).
        val hiNow = synchronized(ring) { ring.lastOrNull()?.let { rawHighlight(it, 1f - NIGHT_CLIP_SHARE) } }
        // ISP frames reach white well before the RAW does (their tone curve), so they are held lower.
        val hiLimit = if (yuv) YUV_HI_LIMIT else NIGHT_HI_LIMIT
        val eCap = if (hiNow != null && hiNow > 1e-3f) prevE * hiLimit / hiNow else Double.MAX_VALUE
        val e0 = minOf(eLight, eCap).coerceAtLeast(prevE)
        // ISP frames: the estimate above is only the starting point; one probe frame measures what this
        // phone's ISP really makes of that light and corrects it (no per-phone numbers).
        val e = (if (yuv) probeExposure(s, e0, frozen) else null) ?: e0
        val brighten = e / prevE
        Log.i(
            TAG,
            "night light level=%s highlights=%s -> x%.2f (light x%.2f, highlight cap x%.2f)"
                .format(
                    level?.let { "%.4f".format(it) },
                    hiNow?.let { "%.3f".format(it) },
                    brighten,
                    eLight / prevE,
                    if (eCap == Double.MAX_VALUE) -1.0 else eCap / prevE,
                ),
        )

        // Exposure plan (HDR+ with bracketing / Night Sight): every frame is exposed to the same
        // brightness (e = time x gain), long frames at lower ISO carry the clean light, the short
        // motion-safe frames at the end give the sharp reference the long ones are merged onto
        // (blurred parts of a long frame differ from it and are rejected by the merge).
        val w = shake
        val still = stability
        val tripod = still < NIGHT_STILL_RAD_S
        // Long exposure (frames up to 16 s, about a minute) only when the user picked it; Night itself
        // stays within NIGHT_TIME_NS handheld (ISP frames: YUV_HAND_TIME_NS) / YUV_STILL_TIME_NS on a support.
        val astro = longExposure && tripod
        val maxT = minOf(expRange.upper, maxDur)
        val maxFrames =
            if (yuv)
                (NIGHT_BUDGET_BYTES / (yuvReader!!.width.toLong() * yuvReader!!.height * 3 / 2))
                    .toInt()
                    .coerceIn(4, YUV_MAX_FRAMES)
            else (NIGHT_BUDGET_BYTES / (rd.width.toLong() * rd.height * 2)).toInt().coerceIn(4, NIGHT_MAX_FRAMES)
        val atBaseIso = (e / isoRange.lower).toLong()
        val plan: List<Long> =
            if (astro) {
                val t = atBaseIso.coerceIn(minOf(ASTRO_MIN_FRAME_NS, maxT), minOf(ASTRO_FRAME_NS, maxT))
                List((ASTRO_TIME_NS / t).toInt().coerceIn(4, maxFrames)) { t }
            } else {
                val capLong = minOf(if (tripod) NIGHT_STILL_MAX_NS else NIGHT_HAND_MAX_NS, maxT)
                val tShort =
                    (if (tripod) capLong else (NIGHT_BLUR_PX / (w * focalPx(rd.width)) * 1e9).toLong()).coerceIn(
                        minOf(exp, capLong),
                        capLong,
                    )
                // ISP frames carry their blur into the merge (no per-pixel rejection of it as in RAW), so
                // each one must be nearly sharp on its own; the missing light comes from more frames.
                val tLongMotion =
                    if (tripod) capLong
                    else ((if (yuv) YUV_BLUR_PX else NIGHT_LONG_BLUR_PX) / (w * focalPx(rd.width)) * 1e9).toLong()
                val tLong = maxOf(tShort, minOf(capLong, atBaseIso, tLongMotion))
                val longAtMaxIso = e / tLong >= isoRange.upper
                if (yuv) {
                    // Whole shot within YUV_STILL_TIME_NS on a support, YUV_HAND_TIME_NS in the hand (owner's
                    // limits, 2026-12-15). On a support the frames run as long as that allows, aiming at
                    // YUV_STILL_ISO: one long frame at low ISO is cleaner from the ISP than a short one at
                    // high ISO (Poco: 5 x 1 s at ISO 1833 was too noisy). In the hand the frames stay as short
                    // as the shake needs. No frame goes above YUV_NIGHT_ISO_MAX (darker rather than noisier).
                    val total = if (tripod) YUV_STILL_TIME_NS else YUV_HAND_TIME_NS
                    val minN = minOf(if (tripod) YUV_STILL_MIN_FRAMES else YUV_MIN_FRAMES, maxFrames)
                    // Never longer than the light allows at the sensor's lowest ISO: the ISO cannot go
                    // under it, so a longer frame comes out brighter than planned (2026-12-15 Poco: needed
                    // ISO 20 at 1 s, got 1 s at ISO 100, 5x too bright, the screen burnt, a grey veil).
                    val tLong =
                        (if (tripod) maxOf(tLong, (e / YUV_STILL_ISO).toLong()) else tLong)
                            .coerceAtMost(minOf(total / minN, maxT, atBaseIso))
                            .coerceAtLeast(expRange.lower)
                    // Frames from the light: enough of them that the merge brings the noise down to what
                    // one frame at YUV_ISO_CLEAN would have (noise ~ sqrt(ISO x digital gain / frames)),
                    // within the time limit and the memory budget.
                    val isoF = (e / tLong).coerceIn(isoRange.lower.toDouble(), YUV_NIGHT_ISO_MAX)
                    val need = ceil(isoF / YUV_ISO_CLEAN).toInt()
                    val byTime = (total / tLong).toInt()
                    val nY = maxOf(need, minN).coerceAtMost(byTime).coerceIn(minN, maxFrames)
                    Log.i(
                        TAG,
                        "night auto light=${"%.2f".format(s100)}s@iso100 level=${level?.let { "%.4f".format(it) }} brighten=${"%.2f".format(brighten)}x " +
                            "frame=${tLong / 1000}us@iso${isoF.toInt()} need=$need byTime=$byTime -> $nY frames",
                    )
                    List(nY) { tLong }
                } else {
                    val nShort = if (tLong > tShort && !longAtMaxIso) minOf(NIGHT_SHORT_FRAMES, maxFrames - 2) else 0
                    val nLong =
                        ((NIGHT_TIME_NS - nShort * tShort) / tLong)
                            .toInt()
                            .coerceIn(minOf(NIGHT_MIN_FRAMES, maxFrames) - nShort, maxFrames - nShort)
                    List(nLong) { tLong } + List(nShort) { tShort }
                }
            }
        // ISP frames never go above YUV_NIGHT_ISO_MAX: in light too low for that, night comes out
        // darker rather than noisier.
        val eShot = if (yuv) minOf(e, YUV_NIGHT_ISO_MAX * plan.first()) else e
        fun gainFor(t: Long) = (eShot / t).toInt().coerceIn(isoRange.lower, isoRange.upper)
        // Black-level ladder: signal scales with exposure, the black level does not, so two frames
        // at 1/4 of the first long frame's time and the same ISO give the true black (any sensor).
        val tLad = (plan.first() / 4).coerceAtLeast(expRange.lower)
        val target = if (yuv) yuvReader!!.surface else rd.surface
        val ladder = if (!yuv && tLad * 10 < plan.first() * 6) List(2) { tLad } else emptyList()
        val ladderIso = gainFor(plan.first())
        val n = plan.size + ladder.size

        collecting = false
        synchronized(ring) {
            ring.forEach { it.close() }
            ring.clear()
        }
        val sink = Collections.synchronizedList(ArrayList<Pair<Long, Long>>())
        val done = CountDownLatch(1)
        nightTs.clear()
        ladderTs.clear()
        nightMedians.clear()
        nightIsYuv = yuv
        nightWant = n
        nightDone = done
        nightSink = sink
        try {
            val reqs = HashMap<Long, CaptureRequest>()
            val ladderReqs = HashMap<Long, CaptureRequest>()
            fun request(t: Long, isLadder: Boolean = false) =
                (if (isLadder) ladderReqs else reqs).getOrPut(t) {
                    val b = s.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    previewSurface?.let { b.addTarget(it) }
                    b.addTarget(target)
                    b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
                    b.set(CaptureRequest.SENSOR_SENSITIVITY, if (isLadder) ladderIso else gainFor(t))
                    b.set(CaptureRequest.SENSOR_FRAME_DURATION, t)
                    b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    if (frozen != null) {
                        // lens held where it was at the press: autofocus off, same distance on every frame
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, frozen)
                    }
                    b.set(
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                        CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON,
                    )
                    if (yuv) {
                        // The merge removes the noise across frames: the ISP only cleans lightly, so the
                        // texture it would smear away on its own stays (never fully off).
                        val nr =
                            chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                                ?: intArrayOf()
                        // MINIMAL first: with FAST the Poco lost its detail (2026-12-15 09:32); the grey veil seen
                        // with MINIMAL at 09:27 came from frames 5x overexposed (ISO floor), fixed in the plan.
                        val light =
                            listOf(
                                    CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
                                    CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                                )
                                .firstOrNull { it in nr }
                        if (light != null) b.set(CaptureRequest.NOISE_REDUCTION_MODE, light)
                    }
                    b.setTag(if (isLadder) LADDER_TAG else NIGHT_TAG)
                    b.build()
                }
            val totalMs = (plan.sumOf { it } + ladder.sumOf { it }) / 1_000_000L
            val groups =
                plan.groupBy { it }.entries.joinToString(" + ") { (t, l) -> "${l.size}x${t / 1000}us@iso${gainFor(t)}" }
            Log.i(TAG, "night source=${if (yuv) "ISP YUV ${yuvReader?.width}x${yuvReader?.height}" else "RAW"}")
            Log.i(
                TAG,
                "night plan mode=${if (astro) "astro" else if (tripod) "tripod" else "handheld"} level=${level?.let { "%.4f".format(it) }} " +
                    "stability=${"%.4f".format(still)}rad/s shake=${"%.4f".format(w)}rad/s focalPx=${focalPx(rd.width).toInt()} -> $groups = ${totalMs}ms (preview ${exp / 1000}us/$iso, max $maxFrames frames)",
            )
            onPlan(totalMs + NIGHT_LATENCY_MS)
            s.captureBurst(ladder.map { request(it, true) } + plan.map { request(it) }, captureCallback, handler)
            if (!done.await(totalMs + 4000L, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "night burst timed out with ${sink.size}/$n frames")
            }
            nightSink = null
            val got = synchronized(sink) { sink.toList() }
            val all = got.mapNotNull { (ts, handle) ->
                val r = synchronized(results) { results[ts] }
                if (r == null || ts !in nightTs) {
                    NativePipeline.freeRaw(handle)
                    null
                } else RawFrame(handle, r)
            }
            val ladderFrames = all.filter { (it.result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) in ladderTs }
            val frames = all - ladderFrames.toSet()
            Log.i(
                TAG,
                "night collected ${got.size} frames, ${frames.size} from the burst, ${got.size - frames.size} preview frames dropped",
            )
            val rotation = rotationNow()
            Log.i(
                TAG,
                "night frames=${got.size} matched=${frames.size} ${rd.width}x${rd.height} rot=$rotation back=$useBack",
            )
            if (frames.isEmpty()) {
                ladderFrames.forEach { NativePipeline.freeRaw(it.handle) }
                return null
            }
            val picked = pickSharp(frames, focalPx(rd.width))
            if (yuv) {
                val ref = picked.last().result
                val got =
                    (ref.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: plan.first()).toDouble() *
                        (ref.get(CaptureResult.SENSOR_SENSITIVITY) ?: gainFor(plan.first()))
                val gain = (eShot / got).toFloat().coerceIn(1f, 4f)
                Log.i(TAG, "night yuv gain=${"%.2f".format(gain)} (planned ${eShot.toLong()} got ${got.toLong()})")
                // Learn only when the frames got the exposure the probe asked for (no ISO or time limit in between).
                val med = synchronized(nightMedians) { nightMedians.sorted().getOrNull(nightMedians.size / 2) }
                if (med != null && med > 4f && eShot >= e * 0.98 && got >= eShot * 0.95) {
                    val old = prefs.getFloat(toneFixKey(), 1f)
                    val fix = (old * (YUV_OUT_MEDIAN / med).coerceIn(0.8f, 1.25f)).coerceIn(0.6f, 1.7f)
                    prefs.edit().putFloat(toneFixKey(), fix).apply()
                    Log.i(
                        TAG,
                        "night tone: frames came out median %.0f for aim %.0f -> correction %.2f -> %.2f"
                            .format(med, YUV_OUT_MEDIAN * old, old, fix),
                    )
                }
                return Burst(
                    picked,
                    yuvReader!!.width,
                    yuvReader!!.height,
                    chars,
                    evBase,
                    rotation,
                    yuv = true,
                    gain = gain,
                    colour = ColorCal.matrixFor(context, calId),
                )
            }
            return Burst(
                picked,
                rd.width,
                rd.height,
                chars,
                evBase,
                rotation,
                ladderFrames,
                ispColour = ColorCal.ispMatrixFor(context, calId, chars),
            )
        } finally {
            if (frozen != null) focusUnlock(s)
            dumpGyro(pressAt)
            nightIsYuv = false
            nightSink = null
            nightDone = null
            collecting = true
        }
    }

    /**
     * Photo on the back camera through the ISP, an HDR+-style burst (Hasinoff et al. 2016): PHOTO_FRAMES frames at the
     * exposure the camera's auto exposure chose for the scene (the preview runs under it by its exposure compensation,
     * given back here), the ISP cleaning lightly, then merged and denoised by the same YUV merge as Night. Each frame
     * keeps the AE's exposure time, so hand shake blurs it no more than a single shot would; the merge takes the noise
     * down. Null when the ISP stream is not in the session (the caller then takes the RAW frames).
     */
    fun photoBurst(): Burst? {
        val s = session ?: return null
        val yr = yuvReader ?: return null
        val rd = reader ?: return null
        if (!yuvInSession) return null
        if (photoZsl)
            zslBurst(yr, rd.width)?.let {
                return it
            }
        val last = synchronized(results) { results.maxByOrNull { it.key }?.value } ?: return null
        val exp = last.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
        val iso0 = last.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
        // Gain the ISP adds after the sensor (Pixel: its AE stops the sensor at ISO ~333 and makes up the
        // rest here, 2026-12-15); part of the light equivalent the noise follows.
        val boost = last.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
        val isoEff = iso0 * boost / 100f
        val comp = last.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
        // Frames: noise grows with the gain, the merge divides its variance by the frame count; from
        // PHOTO_FRAMES at ISO PHOTO_ISO_BASE and below up to PHOTO_MAX_FRAMES two stops above.
        val more = (log2(isoEff / PHOTO_ISO_BASE) / 2f).coerceIn(0f, 1f)
        val want = PHOTO_FRAMES + ((PHOTO_MAX_FRAMES - PHOTO_FRAMES) * more).roundToInt()
        val n = minOf(want, (NIGHT_BUDGET_BYTES / (yr.width.toLong() * yr.height * 3 / 2)).toInt()).coerceAtLeast(2)
        val frozen = runCatching { focusLock(s) }.getOrNull()
        collecting = false
        synchronized(ring) {
            ring.forEach { it.close() }
            ring.clear()
        }
        val sink = Collections.synchronizedList(ArrayList<Pair<Long, Long>>())
        val done = CountDownLatch(1)
        nightTs.clear()
        ladderTs.clear()
        nightMedians.clear()
        nightIsYuv = true
        nightWant = n
        nightDone = done
        nightSink = sink
        try {
            val b = s.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            // no preview target: frames at a fixed exposure made the viewfinder jump in brightness (owner 2026-12-15);
            // it holds the last frame
            b.addTarget(yr.surface)
            // The camera's own auto exposure, held where it stands (AE lock), as the viewfinder had it: no
            // probe frame and no switch to manual exposure, which cost ~1 s per shot (2026-12-15: shutter 2.3-2.5 s),
            // and the ISP applies its post-sensor gain itself. The darker-than-neutral viewfinder exposure
            // (exposure compensation) is brought up by the merge's levels.
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp)
            b.set(CaptureRequest.CONTROL_AE_LOCK, true)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            if (frozen != null) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, frozen)
            }
            // The ISP's own noise reduction smears low-contrast texture (2026-12-15 Pixel 10 Pro, NR FAST: the
            // wood grain gone next to a sharp bike) and the merge removes the noise anyway; Open Camera's NR
            // burst switches it OFF for the same reason. MINIMAL where offered (light, keeps texture), else OFF.
            val nr = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            listOf(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                .firstOrNull { it in nr }
                ?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            b.setTag(NIGHT_TAG)
            val req = b.build()
            Log.i(
                TAG,
                "photo burst ${n} frames, AE locked at ${exp / 1000}us iso$iso0 boost$boost (iso-equivalent ${isoEff.toInt()}) comp=$comp ${yr.width}x${yr.height}",
            )
            val tb = SystemClock.elapsedRealtime()
            s.captureBurst(List(n) { req }, captureCallback, handler)
            if (!done.await(n * exp / 1_000_000L + 3000L, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "photo burst timed out with ${sink.size}/$n frames")
            }
            nightSink = null
            val got = synchronized(sink) { sink.toList() }
            val frames = got.mapNotNull { (ts, handle) ->
                val r = synchronized(results) { results[ts] }
                if (r == null || ts !in nightTs) {
                    NativePipeline.freeRaw(handle)
                    null
                } else RawFrame(handle, r)
            }
            if (frames.isEmpty()) return null
            Log.i(TAG, "photo burst took ${SystemClock.elapsedRealtime() - tb} ms for ${frames.size} frames")
            frames.first().result.let { r0 ->
                Log.i(
                    TAG,
                    "photo frame ${(r0.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1000}us iso${r0.get(CaptureResult.SENSOR_SENSITIVITY)} boost${r0.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)} crop=${r0.get(CaptureResult.SCALER_CROP_REGION)} " +
                        "distortion=${r0.get(CaptureResult.DISTORTION_CORRECTION_MODE)} edge=${r0.get(CaptureResult.EDGE_MODE)} nr=${r0.get(CaptureResult.NOISE_REDUCTION_MODE)} " +
                        "active=${chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)}",
                )
            }
            val picked = pickSharp(frames, focalPx(rd.width))
            return Burst(
                picked,
                yr.width,
                yr.height,
                chars,
                evBase,
                rotationNow(),
                yuv = true,
                gain = 1f,
                colour = ColorCal.matrixFor(context, calId),
            )
        } finally {
            if (frozen != null) focusUnlock(s)
            nightIsYuv = false
            nightSink = null
            nightDone = null
            collecting = true
        }
    }

    /** The newest ring frames (more in dim light, as photoBurst counts them), copied out at once. */
    private fun zslBurst(yr: ImageReader, rawWidth: Int): Burst? {
        val t0 = SystemClock.elapsedRealtime()
        collecting = false
        // The frames stay in the ring (copied, not taken): a quick next press reuses the newest of them
        // instead of finding the ring nearly empty (2026-12-15: 2-4 frames on fast presses).
        val imgs = synchronized(yuvRing) { yuvRing.toList() }
        try {
            val last = imgs.lastOrNull()?.let { synchronized(results) { results[it.timestamp] } } ?: return null
            val isoEff =
                (last.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100) *
                    (last.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100f
            val more = (log2(isoEff / PHOTO_ISO_BASE) / 2f).coerceIn(0f, 1f)
            val n = PHOTO_FRAMES + ((PHOTO_MAX_FRAMES - PHOTO_FRAMES) * more).roundToInt()
            val frames =
                imgs.takeLast(n).mapNotNull { img ->
                    val r = synchronized(results) { results[img.timestamp] } ?: return@mapNotNull null
                    val p = img.planes
                    val h =
                        NativePipeline.copyYuv(
                            p[0].buffer,
                            p[0].rowStride,
                            p[1].buffer,
                            p[2].buffer,
                            p[1].rowStride,
                            p[1].pixelStride,
                            img.width,
                            img.height,
                        )
                    if (h == 0L) null else RawFrame(h, r)
                }
            Log.i(
                TAG,
                "photo zsl ${frames.size} of ${imgs.size} ring frames (want $n, iso-equivalent ${isoEff.toInt()}, " +
                    "${(last.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1000}us nr=${last.get(CaptureResult.NOISE_REDUCTION_MODE)} edge=${last.get(CaptureResult.EDGE_MODE)}) in ${SystemClock.elapsedRealtime() - t0} ms",
            )
            if (frames.size < 2) {
                frames.forEach { NativePipeline.freeRaw(it.handle) }
                return null
            }
            val picked = pickSharp(frames, focalPx(rawWidth), strict = true, zsl = true)
            return Burst(
                picked,
                yr.width,
                yr.height,
                chars,
                evBase,
                rotationNow(),
                yuv = true,
                gain = 1f,
                colour = ColorCal.matrixFor(context, calId),
            )
        } finally {
            collecting = true
        }
    }

    /** Hand-shake blur of each frame (RAW px): the angle turned during its exposure x focal length in pixels. */
    private fun blurOf(frames: List<RawFrame>, fpx: Float): List<Float> {
        val realtime =
            chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val toElapsed = if (realtime) 0L else SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        val log = synchronized(gyroLog) { gyroLog.toList() }
        return frames.map { f ->
            val start = (f.result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) + toElapsed
            val end = start + (f.result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L)
            // blur extent: the farthest the view turned from where the exposure started
            var ax = 0.0
            var ay = 0.0
            var az = 0.0
            var ang = 0.0
            for (i in 0 until log.size - 1) {
                val a = maxOf(log[i].t, start)
                val b = minOf(log[i + 1].t, end)
                if (b > a) {
                    val dt = (b - a) / 1e9
                    ax += log[i].x * dt
                    ay += log[i].y * dt
                    az += log[i].z * dt
                    ang = maxOf(ang, sqrt(ax * ax + ay * ay + az * az))
                }
            }
            (ang * fpx).toFloat()
        }
    }

    /** How far (px) the view turned between the middle of each frame's exposure and the reference's. */
    private fun shiftOf(frames: List<RawFrame>, ref: Int, fpx: Float): List<Float> {
        val realtime =
            chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val toElapsed = if (realtime) 0L else SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        val log = synchronized(gyroLog) { gyroLog.toList() }
        val mid = frames.map { f ->
            (f.result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) +
                toElapsed +
                (f.result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 2
        }
        return frames.indices.map { i ->
            val a0 = minOf(mid[i], mid[ref])
            val b0 = maxOf(mid[i], mid[ref])
            var ax = 0.0
            var ay = 0.0
            var az = 0.0
            for (k in 0 until log.size - 1) {
                val a = maxOf(log[k].t, a0)
                val b = minOf(log[k + 1].t, b0)
                if (b > a) {
                    val dt = (b - a) / 1e9
                    ax += log[k].x * dt
                    ay += log[k].y * dt
                    az += log[k].z * dt
                }
            }
            (sqrt(ax * ax + ay * ay + az * az) * fpx).toFloat()
        }
    }

    /**
     * Lucky imaging: the sharpest frame goes last (the merge reference), much blurrier ones are freed. Photo's ring
     * (zsl): also frames the view moved too far from (past what the merge's search reaches, where it can lock onto the
     * wrong place: 2026-12-15 Pixel, phone swung, doubled text), and no minimum count: a single sharp frame beats four
     * smeared ones.
     */
    private fun pickSharp(
        frames: List<RawFrame>,
        fpx: Float,
        strict: Boolean = false,
        zsl: Boolean = false,
    ): List<RawFrame> {
        val realtime =
            chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val log = synchronized(gyroLog) { gyroLog.toList() }
        val blur = blurOf(frames, fpx)
        val ref = blur.indices.minByOrNull { blur[it] } ?: frames.lastIndex
        val limit = if (strict) maxOf(YUV_DROP_BLUR_PX, 1.5f * blur[ref]) else maxOf(NIGHT_DROP_BLUR_PX, 2f * blur[ref])
        val shift = if (zsl) shiftOf(frames, ref, fpx) else List(frames.size) { 0f }
        val keep =
            if (zsl) frames.indices.filter { it == ref || (blur[it] <= limit && shift[it] <= PHOTO_MAX_SHIFT_PX) }
            else
                frames.indices
                    .filter { it == ref || blur[it] <= limit }
                    .let { k ->
                        if (k.size >= minOf(4, frames.size)) k
                        else frames.indices.sortedBy { blur[it] }.take(minOf(4, frames.size))
                    }
        frames.indices.filter { it !in keep }.forEach { NativePipeline.freeRaw(frames[it].handle) }
        Log.i(
            TAG,
            "night frames " +
                frames.indices.joinToString(" ") { i ->
                    val r = frames[i].result
                    "#$i[${(r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0) / 1000}us iso${r.get(CaptureResult.SENSOR_SENSITIVITY)} " +
                        "focus=${r.get(CaptureResult.LENS_FOCUS_DISTANCE)} lens=${r.get(CaptureResult.LENS_STATE)} af=${r.get(CaptureResult.CONTROL_AF_STATE)} blur=${"%.1f".format(blur[i])}px${if (zsl) " shift=${"%.0f".format(shift[i])}px" else ""}${if (i !in keep) " DROP" else ""}]"
                } +
                " ref=#$ref kept=${keep.size}/${frames.size} gyro=${log.size} realtime=$realtime",
        )
        return keep.filter { it != ref }.map { frames[it] } + frames[ref]
    }

    /** Takes the ring (oldest first), copies it to heap arrays and frees the camera buffers at once. */
    fun grab(): Burst? {
        collecting = false
        val images = synchronized(ring) { ring.toList().also { ring.clear() } }
        try {
            return toBurst(images, evComp, "grab")
        } finally {
            images.forEach { it.close() }
            collecting = true
        }
    }

    fun close() {
        handler.post {
            waitingFor = null
            orientation.disable()
            handler.removeCallbacks(longCheck)
            handler.removeCallbacks(exposureCheck)
            handler.removeCallbacks(calRun)
            handler.removeCallbacks(autoCalRun)
            cal = null
            if (calSession != null) calEnd(ColorCal.Outcome(false, "Colour calibration stopped: the camera closed."))
            if (longAvail) {
                longAvail = false
                onLongAvail?.invoke(false)
            }
            sensors?.unregisterListener(gyro)
            runCatching { session?.close() }
            device?.let { closingDevices += it }
            runCatching { device?.close() }
            deferSince = 0L
            handler.removeCallbacks(deferTimeout)
            synchronized(ring) {
                ring.forEach { it.close() }
                ring.clear()
            }
            synchronized(yuvRing) {
                yuvRing.forEach { it.close() }
                yuvRing.clear()
            }
            runCatching { reader?.close() }
            runCatching { yuvReader?.close() }
            yuvReader = null
            yuvInSession = false
            runCatching { previewSurface?.release() }
            session = null
            device = null
            reader = null
            previewSurface = null
            synchronized(results) { results.clear() }
            Log.i(TAG, "front closed")
        }
    }

    /** The app went to the background: Android revokes the camera, so give it back cleanly. */
    fun pause() = close()

    /** Back in the foreground: reopen on the same viewfinder surface if it still exists. */
    fun resume() {
        val st = texture ?: return
        if (st.isReleased) return
        close()
        open(st)
    }

    fun release() {
        runCatching { manager.unregisterAvailabilityCallback(availability) }
        close()
        thread.quitSafely()
    }

    private fun srgb(x: Float): Float =
        if (x <= 0.0031308f) x * 12.92f else 1.055f * x.toDouble().pow(1 / 2.4).toFloat() - 0.055f
}
