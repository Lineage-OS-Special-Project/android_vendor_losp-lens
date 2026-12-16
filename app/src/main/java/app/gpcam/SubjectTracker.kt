package app.gpcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import java.util.concurrent.Executors
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The subject autofocus follows, in viewfinder coordinates (0..1 as shown on screen). */
data class TrackBox(val box: RectF, val kind: String, val focused: Boolean)

/**
 * Automatic subject tracking, as mirrored cameras do it with no tap: a detector finds faces (from the camera itself),
 * people, animals, vehicles and other objects on the viewfinder about ten times a second, the main subject is picked
 * (kind, then size and nearness to the centre), and kept: a new candidate takes over only when clearly stronger, a face
 * hands over to the body it belongs to and back, and a subject out of sight longer than LOST_MS is let go. Focus and
 * metering follow it (FrontZsl).
 */
class SubjectTracker(private val context: Context, private val front: FrontZsl) {
    private class Cand(val box: RectF, val kind: String, val conf: Float, val label: String)

    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "subject") }
    private var detector: ObjectDetector? = null
    private var detectorFailed = false
    @Volatile private var busy = false
    private var running = false
    private var frame: Bitmap? = null

    private var cur: Cand? = null
    /** Counts subject changes: focus is scanned again for a new subject, not for the same one moving. */
    private var gen = 0
    private var curSeen = 0L
    private var detectMs = 0L
    private var detectN = 0
    private var statsAt = 0L

    private val _box = MutableStateFlow<TrackBox?>(null)
    val box: StateFlow<TrackBox?> = _box

    fun start() {
        if (running) return
        running = true
        main.post(tick)
    }

    fun stop() {
        running = false
        main.removeCallbacks(tick)
        release()
        // the detector (its GPU delegate) and its thread end with the camera screen, not with the process
        exec.execute {
            detector?.close()
            detector = null
        }
        exec.shutdown()
    }

    private fun release() {
        if (cur != null) Log.i(TAG, "track released")
        cur = null
        _box.value = null
        front.setTrack(null, "", gen)
    }

    private val tick =
        object : Runnable {
            override fun run() {
                if (!running) return
                main.postDelayed(this, PERIOD_MS)
                if (busy || front.shooting()) return // a shot is being grabbed: leave the camera and cores to it
                val v = front.view
                if (v == null || !v.isAvailable || v.width == 0 || !front.trackable()) {
                    if (cur != null) release()
                    return
                }
                val w = DETECT_W
                val h = DETECT_W * v.height / v.width
                val bmp =
                    frame?.takeIf { it.width == w && it.height == h }
                        ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { frame = it }
                v.getBitmap(bmp)
                val rot = front.deviceRotationNow()
                val faces = front.facesInView()
                busy = true
                exec.execute {
                    try {
                        val t0 = SystemClock.uptimeMillis()
                        val cands = faces.map { Cand(it, "face", 0.9f, "face") } + detect(bmp, rot)
                        detectMs += SystemClock.uptimeMillis() - t0
                        detectN++
                        main.post { if (running) choose(cands) }
                    } catch (e: Throwable) {
                        Log.w(TAG, "subject detection failed: ${e.message}")
                    } finally {
                        busy = false
                    }
                }
            }
        }

    /** Objects on the viewfinder bitmap, turned upright first (the phone may be held sideways). */
    private fun detect(bmp: Bitmap, rot: Int): List<Cand> {
        // GPU first: on the CPU it took 200-580 ms a frame on the Pixel 10 Pro (2026-12-15), fighting the
        // photo merges for the cores; the CPU stays as the fallback
        fun make(d: Delegate) =
            ObjectDetector.createFromOptions(
                context,
                ObjectDetector.ObjectDetectorOptions.builder()
                    .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(d).build())
                    .setRunningMode(RunningMode.IMAGE)
                    .setMaxResults(8)
                    .setScoreThreshold(MIN_SCORE)
                    .build(),
            )
        val det =
            detector
                ?: if (detectorFailed) null
                else
                    (runCatching { make(Delegate.GPU).also { Log.i(TAG, "subject detector on GPU") } }
                        .recoverCatching { e ->
                            Log.w(TAG, "subject detector GPU failed (${e.message}), CPU")
                            make(Delegate.CPU)
                        }
                        .onFailure {
                            detectorFailed = true
                            Log.w(TAG, "subject detector unavailable (faces only): ${it.message}")
                        }
                        .getOrNull()
                        .also { detector = it })
        det ?: return emptyList()
        val img =
            if (rot == 0) bmp
            else
                Bitmap.createBitmap(
                    bmp,
                    0,
                    0,
                    bmp.width,
                    bmp.height,
                    Matrix().apply { postRotate(rot.toFloat()) },
                    false,
                )
        val res = det.detect(BitmapImageBuilder(img).build())
        val out =
            res.detections().mapNotNull { d ->
                val c = d.categories().firstOrNull() ?: return@mapNotNull null
                val kind = kindOf(c.categoryName()) ?: return@mapNotNull null
                val b = d.boundingBox()
                val r =
                    unrotate(
                        RectF(b.left / img.width, b.top / img.height, b.right / img.width, b.bottom / img.height),
                        rot,
                    )
                val area = r.width() * r.height()
                // a thing filling most of the frame is the scene, not a subject (a laptop under the phone);
                // people and animals close up are still subjects
                if (area < MIN_AREA || (kind == "object" && area > MAX_OBJECT_AREA)) null
                else Cand(r, kind, c.score(), c.categoryName())
            }
        if (img !== bmp) img.recycle()
        return out
    }

    /** A box found on the image turned by rot degrees (clockwise), back in viewfinder coordinates. */
    private fun unrotate(r: RectF, rot: Int): RectF {
        fun p(a: Float, b: Float): Pair<Float, Float> =
            when (rot) {
                90 -> b to 1f - a
                180 -> 1f - a to 1f - b
                270 -> 1f - b to a
                else -> a to b
            }
        val (x1, y1) = p(r.left, r.top)
        val (x2, y2) = p(r.right, r.bottom)
        return RectF(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2))
    }

    private fun score(c: Cand): Float {
        val prio =
            when (c.kind) {
                "face" -> 3f
                "animal" -> 2.2f
                "person" -> 2f
                "vehicle" -> 1.4f
                else -> 1f
            }
        val dx = c.box.centerX() - 0.5f
        val dy = c.box.centerY() - 0.5f
        val centre = exp(-(dx * dx + dy * dy) / (2f * 0.3f * 0.3f))
        return prio * c.conf * sqrt(c.box.width() * c.box.height()) * centre
    }

    /** Same subject one detection later: overlapping, or close for its size (a face inside its body counts). */
    private fun related(a: Cand, b: Cand): Boolean {
        if (iou(a.box, b.box) > 0.2f) return true
        if (a.kind == "face" && b.kind == "person" && b.box.contains(a.box.centerX(), a.box.centerY())) return true
        if (a.kind == "person" && b.kind == "face" && a.box.contains(b.box.centerX(), b.box.centerY())) return true
        val d =
            sqrt(
                (a.box.centerX() - b.box.centerX()).let { it * it } +
                    (a.box.centerY() - b.box.centerY()).let { it * it }
            )
        return a.kind == b.kind &&
            d < 0.5f * max(max(a.box.width(), a.box.height()), max(b.box.width(), b.box.height()))
    }

    private fun iou(a: RectF, b: RectF): Float {
        val i = RectF()
        if (!i.setIntersect(a, b)) return 0f
        val ia = i.width() * i.height()
        return ia / (a.width() * a.height() + b.width() * b.height() - ia)
    }

    private fun choose(cands: List<Cand>) {
        val now = SystemClock.uptimeMillis()
        if (now - statsAt > 5000 && detectN > 0) {
            Log.i(TAG, "track detect ${detectMs / detectN} ms avg over $detectN, ${cands.size} candidates")
            detectMs = 0
            detectN = 0
            statsAt = now
        }
        if (front.tapActive()) { // the user's tap rules until the phone is moved
            if (cur != null) {
                cur = null
                _box.value = null
            }
            return
        }
        val prev = cur
        val best = cands.maxByOrNull { score(it) }
        val match = prev?.let { p -> cands.filter { related(p, it) }.maxByOrNull { score(it) } }
        val next: Cand? =
            when {
                prev == null -> best
                match != null &&
                    best != null &&
                    best !== match &&
                    !related(prev, best) &&
                    score(best) > SWITCH * score(match) -> best
                match != null -> match
                now - curSeen < LOST_MS -> prev
                else -> best
            }
        if (next == null) {
            if (prev != null) release()
            return
        }
        val same = prev != null && next !== prev && related(prev, next) && prev.kind == next.kind
        val box =
            if (same)
                RectF(
                    prev.box.left + (next.box.left - prev.box.left) * SMOOTH,
                    prev.box.top + (next.box.top - prev.box.top) * SMOOTH,
                    prev.box.right + (next.box.right - prev.box.right) * SMOOTH,
                    prev.box.bottom + (next.box.bottom - prev.box.bottom) * SMOOTH,
                )
            else RectF(next.box)
        if (next !== prev) curSeen = now
        if (prev == null || (!same && next !== prev && !related(prev, next))) gen++
        if (prev == null || (!same && next !== prev))
            Log.i(
                TAG,
                "track subject ${next.label} %.2f box=%.2f,%.2f,%.2f,%.2f"
                    .format(next.conf, box.left, box.top, box.right, box.bottom),
            )
        cur = Cand(box, next.kind, next.conf, next.label)
        front.setTrack(box, next.kind, gen)
        _box.value = TrackBox(box, next.label, front.afFocused())
    }

    companion object {
        private const val TAG = "GPCam"
        /** MediaPipe EfficientDet-Lite0 (COCO, Apache-2.0), fetched by scripts/fetch-models.sh. */
        private const val MODEL = "efficientdet_lite0.tflite"
        private const val PERIOD_MS = 100L
        private const val DETECT_W = 240
        private const val MIN_SCORE = 0.4f
        /** Smallest subject (share of the frame): smaller things are background. */
        private const val MIN_AREA = 0.004f
        /** Largest plain object (share of the frame) still taken as a subject. */
        private const val MAX_OBJECT_AREA = 0.6f
        /** A different subject must score this much higher to take over. */
        private const val SWITCH = 1.6f
        /** Out of sight longer than this, the subject is let go. */
        private const val LOST_MS = 600L
        /** Share of the new position taken each update (the rest is the old one: steadier box). */
        private const val SMOOTH = 0.6f

        private val ANIMALS =
            setOf("bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "teddy bear")
        private val VEHICLES = setOf("bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat")
        /** Scenery more than subject: never picked by themselves. */
        private val BACKGROUND =
            setOf(
                "dining table",
                "bed",
                "couch",
                "chair",
                "bench",
                "tv",
                "refrigerator",
                "oven",
                "sink",
                "toilet",
                "potted plant",
                "traffic light",
                "fire hydrant",
                "stop sign",
                "parking meter",
            )

        private fun kindOf(label: String): String? =
            when (label) {
                "person" -> "person"
                in ANIMALS -> "animal"
                in VEHICLES -> "vehicle"
                in BACKGROUND -> null
                else -> "object"
            }
    }
}
