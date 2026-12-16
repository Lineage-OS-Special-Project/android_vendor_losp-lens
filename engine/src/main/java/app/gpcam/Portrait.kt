package app.gpcam

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.exp

private const val TAG = "GPCam"

/**
 * Portrait mode. Two on-device models only decide WHERE to blur; neither ever writes a pixel:
 * - subject matte: MediaPipe selfie multiclass segmenter for people incl. hair and clothes (Apache-2.0), or MobileSAM
 *   (Apache-2.0) prompted with the tap or focus point for any other subject;
 * - relative depth: Depth Anything V2 Small (Apache-2.0), so the background blur grows with distance and things at the
 *   subject's distance stay sharp. The native lens blur then rewrites only background pixels; subject pixels keep the
 *   camera's exact bytes. Everything runs offline (GPCam has no INTERNET permission).
 */
object Portrait {
    private const val DEPTH_LONG = 392
    private const val SEG_LONG = 512
    private val ort: OrtEnvironment by lazy { OrtEnvironment.getEnvironment() }
    @Volatile private var depthSession: OrtSession? = null
    @Volatile private var people: ImageSegmenter? = null
    @Volatile private var samEncoder: OrtSession? = null
    @Volatile private var samDecoder: OrtSession? = null
    private const val SAM_LONG = 1024
    private val pool = Executors.newFixedThreadPool(2)

    /**
     * The people segmenter runs on the CPU delegate: on this MediaPipe build its GPU path fails to start. ORT sessions
     * get 4 threads each since depth and MobileSAM run side by side.
     */
    @Synchronized
    fun warm(context: Context) {
        val t0 = System.currentTimeMillis()
        if (depthSession == null) {
            val bytes = context.assets.open("depth_anything_v2_small.onnx").use { it.readBytes() }
            depthSession = ort.createSession(bytes, ortOptions())
        }
        if (samEncoder == null)
            samEncoder =
                ort.createSession(context.assets.open("mobile_sam_encoder.onnx").use { it.readBytes() }, ortOptions())
        if (samDecoder == null)
            samDecoder =
                ort.createSession(context.assets.open("mobile_sam_decoder.onnx").use { it.readBytes() }, ortOptions())
        if (people == null) {
            people = segmenter(context, Delegate.CPU)
        }
        Log.i(
            TAG,
            "portrait models ready ${System.currentTimeMillis() - t0}ms depth=${depthSession != null} people=${people != null} sam=${samDecoder != null}",
        )
    }

    private fun ortOptions() =
        OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }

    private fun segmenter(context: Context, d: Delegate): ImageSegmenter? = runCatching {
        ImageSegmenter.createFromOptions(
            context,
            ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(
                    BaseOptions.builder().setModelAssetPath("selfie_multiclass_256x256.tflite").setDelegate(d).build()
                )
                .setRunningMode(RunningMode.IMAGE)
                .setOutputConfidenceMasks(true)
                .setOutputCategoryMask(false)
                .build(),
        )
    }
        .onFailure { Log.w(TAG, "people segmenter $d failed: ${it.message}") }
        .getOrNull()

    /** The photo turned upright and scaled so its long side is [long] (sizes rounded to [multiple]). */
    private fun upright(bmp: Bitmap, rot: Int, long: Int, multiple: Int): Bitmap {
        val upW0 = if (rot % 180 == 0) bmp.width else bmp.height
        val upH0 = if (rot % 180 == 0) bmp.height else bmp.width
        val scale = long.toFloat() / maxOf(upW0, upH0)
        val inW = maxOf(multiple, Math.round(upW0 * scale / multiple) * multiple)
        val inH = maxOf(multiple, Math.round(upH0 * scale / multiple) * multiple)
        val sw = if (rot % 180 == 0) inW else inH
        val sh = if (rot % 180 == 0) inH else inW
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, true)
        if (rot == 0) return small
        return Bitmap.createBitmap(small, 0, 0, sw, sh, Matrix().apply { postRotate(rot.toFloat()) }, true).also {
            small.recycle()
        }
    }

    /** An upright uw x uh map back to the photo's sensor orientation; returns (map, w, h). */
    private fun toSensor(up: FloatArray, uw: Int, uh: Int, rot: Int): Triple<FloatArray, Int, Int> {
        val sw = if (rot % 180 == 0) uw else uh
        val sh = if (rot % 180 == 0) uh else uw
        val out = FloatArray(sw * sh)
        for (y in 0 until sh) for (x in 0 until sw) {
            val (u, v) =
                when (rot) {
                    90 -> (sh - 1 - y) to x
                    180 -> (sw - 1 - x) to (sh - 1 - y)
                    270 -> y to (sw - 1 - x)
                    else -> x to y
                }
            out[y * sw + x] = up[v * uw + u]
        }
        return Triple(out, sw, sh)
    }

    /** Sensor-normalized point to upright-normalized (same rotation as [toSensor], inverted). */
    private fun toUpright(x: Float, y: Float, rot: Int): Pair<Float, Float> =
        when (rot) {
            90 -> (1f - y) to x
            180 -> (1f - x) to (1f - y)
            270 -> y to (1f - x)
            else -> x to y
        }

    /** A confidence mask resampled (bilinear) to w x h: segmenters may answer at their own size. */
    private fun maskOf(img: MPImage, w: Int, h: Int): FloatArray {
        val fb = ByteBufferExtractor.extract(img).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val mw = img.width
        val mh = img.height
        val m = FloatArray(fb.remaining()).also { fb.get(it) }
        if (m.size != mw * mh) error("mask ${mw}x$mh has ${m.size} values")
        if (mw == w && mh == h) return m
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val fy = ((y + 0.5f) * mh / h - 0.5f).coerceIn(0f, mh - 1f)
            val y0 = fy.toInt()
            val y1 = minOf(y0 + 1, mh - 1)
            val ay = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5f) * mw / w - 0.5f).coerceIn(0f, mw - 1f)
                val x0 = fx.toInt()
                val x1 = minOf(x0 + 1, mw - 1)
                val ax = fx - x0
                out[y * w + x] =
                    (m[y0 * mw + x0] * (1 - ax) + m[y0 * mw + x1] * ax) * (1 - ay) +
                        (m[y1 * mw + x0] * (1 - ax) + m[y1 * mw + x1] * ax) * ay
            }
        }
        return out
    }

    private fun depthOf(up: Bitmap): FloatArray {
        val s = depthSession!!
        val w = up.width
        val h = up.height
        val px = IntArray(w * h)
        up.getPixels(px, 0, w, 0, 0, w, h)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val plane = w * h
        val input = FloatBuffer.allocate(3 * plane)
        for (i in 0 until plane) {
            val p = px[i]
            input.put(i, (((p shr 16) and 0xFF) / 255f - mean[0]) / std[0])
            input.put(plane + i, (((p shr 8) and 0xFF) / 255f - mean[1]) / std[1])
            input.put(2 * plane + i, ((p and 0xFF) / 255f - mean[2]) / std[2])
        }
        return OnnxTensor.createTensor(ort, input, longArrayOf(1, 3, h.toLong(), w.toLong())).use { tensor ->
            s.run(mapOf(s.inputNames.first() to tensor)).use { out ->
                val fb = (out[0] as OnnxTensor).floatBuffer
                FloatArray(fb.remaining()).also { fb.get(it) }
            }
        }
    }

    private class Matte(val map: FloatArray, val w: Int, val h: Int, val source: String, val area: Float)

    /**
     * Subject choice, coordinates upright-normalized: a tap on a person gives that person; a tap elsewhere gives the
     * object there; otherwise people; otherwise the object at the focus point (face or centre). Depth alone only if
     * every segmentation fails.
     */
    private fun matte(up: Bitmap, samIn: Bitmap, tap: Pair<Float, Float>?, focus: Pair<Float, Float>): Matte? {
        val img = BitmapImageBuilder(up).build()
        val w = up.width
        val h = up.height
        fun area(m: FloatArray) = m.count { it > 0.5f }.toFloat() / m.size
        val person = people?.let { seg ->
            runCatching {
                val masks = seg.segment(img).confidenceMasks().get()
                val bg = maskOf(masks[0], w, h)
                FloatArray(bg.size) { 1f - bg[it] }
            }
                .onFailure { Log.e(TAG, "people segmentation failed", it) }
                .getOrNull()
        }
        if (tap != null) {
            val (tx, ty) = tap
            val onPerson =
                person != null &&
                    person[(ty * (h - 1)).toInt().coerceIn(0, h - 1) * w + (tx * (w - 1)).toInt().coerceIn(0, w - 1)] >
                        0.5f
            if (onPerson) return Matte(person, w, h, "person(tap)", area(person))
            objectAt(samIn, tx, ty, w, h)?.let {
                return Matte(it, w, h, "tapped-object", area(it))
            }
        }
        if (person != null && area(person) > 0.015f) return Matte(person, w, h, "person", area(person))
        objectAt(samIn, focus.first, focus.second, w, h)?.let {
            return Matte(it, w, h, "object-at-focus", area(it))
        }
        return null
    }

    /**
     * MobileSAM: the object under the point as a soft w x h matte. Of SAM's three multimask answers (part, larger part,
     * whole object) the one with the best predicted IoU wins; a mask that misses the point, is tiny, or covers most of
     * the frame is rejected.
     */
    private fun objectAt(samIn: Bitmap, x: Float, y: Float, w: Int, h: Int): FloatArray? = runCatching {
        val enc = samEncoder ?: return null
        val dec = samDecoder ?: return null
        val sw = samIn.width
        val sh = samIn.height
        val px = IntArray(sw * sh)
        samIn.getPixels(px, 0, sw, 0, 0, sw, sh)
        val hwc = FloatBuffer.allocate(sw * sh * 3)
        for (i in px.indices) {
            val p = px[i]
            hwc.put(i * 3, ((p shr 16) and 0xFF).toFloat())
            hwc.put(i * 3 + 1, ((p shr 8) and 0xFF).toFloat())
            hwc.put(i * 3 + 2, (p and 0xFF).toFloat())
        }
        val t0 = System.currentTimeMillis()
        val emb =
            OnnxTensor.createTensor(ort, hwc, longArrayOf(sh.toLong(), sw.toLong(), 3)).use { t ->
                enc.run(mapOf("input_image" to t)).use { out ->
                    val fb = (out[0] as OnnxTensor).floatBuffer
                    FloatArray(fb.remaining()).also { fb.get(it) }
                }
            }
        val t1 = System.currentTimeMillis()
        val cx = x.coerceIn(0f, 1f)
        val cy = y.coerceIn(0f, 1f)
        val inputs =
            mapOf(
                "image_embeddings" to OnnxTensor.createTensor(ort, FloatBuffer.wrap(emb), longArrayOf(1, 256, 64, 64)),
                "point_coords" to
                    OnnxTensor.createTensor(
                        ort,
                        FloatBuffer.wrap(floatArrayOf(cx * sw, cy * sh, 0f, 0f)),
                        longArrayOf(1, 2, 2),
                    ),
                "point_labels" to
                    OnnxTensor.createTensor(ort, FloatBuffer.wrap(floatArrayOf(1f, -1f)), longArrayOf(1, 2)),
                "mask_input" to
                    OnnxTensor.createTensor(ort, FloatBuffer.allocate(256 * 256), longArrayOf(1, 1, 256, 256)),
                "has_mask_input" to OnnxTensor.createTensor(ort, FloatBuffer.wrap(floatArrayOf(0f)), longArrayOf(1)),
                "orig_im_size" to
                    OnnxTensor.createTensor(
                        ort,
                        FloatBuffer.wrap(floatArrayOf(h.toFloat(), w.toFloat())),
                        longArrayOf(2),
                    ),
            )
        try {
            dec.run(inputs).use { out ->
                val masks = (out[0] as OnnxTensor).floatBuffer
                val ious = (out[1] as OnnxTensor).floatBuffer
                val n = ious.remaining()
                val plane = w * h
                val at = (cy * (h - 1)).toInt() * w + (cx * (w - 1)).toInt()
                val iou = FloatArray(n) { ious.get(it) }
                val area =
                    FloatArray(n) { k ->
                        var c = 0
                        for (i in 0 until plane) if (masks.get(k * plane + i) > 0f) c++
                        c.toFloat() / plane
                    }
                val ok = (1 until n).filter { k -> masks.get(k * plane + at) > 0f && area[k] in 0.005f..0.7f }
                // SAM's IoU guesses for a part and for the whole object are often equal: within
                // 0.05 of the best guess the larger mask (the whole object) wins.
                val top = ok.maxOfOrNull { iou[it] } ?: 0f
                val best = ok.filter { iou[it] >= top - 0.05f }.maxByOrNull { area[it] }
                Log.i(
                    TAG,
                    "sam point=${"%.2f".format(cx)},${"%.2f".format(cy)} encode=${t1 - t0}ms decode=${System.currentTimeMillis() - t1}ms " +
                        "masks=${(0 until n).joinToString { "%.2f/%.1f%%".format(iou[it], area[it] * 100) }} pick=${best ?: "none"}",
                )
                best?.let { k -> FloatArray(plane) { i -> 1f / (1f + exp(-masks.get(k * plane + i))) } }
            }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }
        .onFailure { Log.e(TAG, "sam failed", it) }
        .getOrNull()

    fun apply(context: Context, bmp: Bitmap, rotation: Int, subject: Subject, tap: Tap?, strength: Float = 1f): String {
        val t0 = System.currentTimeMillis()
        warm(context)
        val rot = ((rotation % 360) + 360) % 360
        val tapUp = tap?.takeIf { System.currentTimeMillis() - it.at < 15_000 }?.let { toUpright(it.x, it.y, rot) }
        val depthIn = upright(bmp, rot, DEPTH_LONG, 14)
        val segIn = upright(bmp, rot, SEG_LONG, 2)
        val samIn = upright(bmp, rot, SAM_LONG, 1)
        val focusUp = toUpright((subject.rect[0] + subject.rect[2]) / 2, (subject.rect[1] + subject.rect[3]) / 2, rot)
        val t1 = System.currentTimeMillis()
        val depthJob: Future<FloatArray> = pool.submit<FloatArray> { depthOf(depthIn) }
        val m = matte(segIn, samIn, tapUp, focusUp)
        val t2 = System.currentTimeMillis()
        val depthUp = depthJob.get()
        val t3 = System.currentTimeMillis()
        val (depth, dw, dh) = toSensor(depthUp, depthIn.width, depthIn.height, rot)
        val mask = m?.let { toSensor(it.map, it.w, it.h, rot) }
        depthIn.recycle()
        segIn.recycle()
        samIn.recycle()
        val gain = if (bmp.hasGainmap()) bmp.gainmap?.gainmapContents else null
        val info =
            NativePipeline.portrait(
                bmp,
                gain,
                mask?.first,
                mask?.second ?: 0,
                mask?.third ?: 0,
                depth,
                dw,
                dh,
                subject.rect,
                subject.kind,
                strength,
            )
        if (gain != null) bmp.gainmap = bmp.gainmap
        Log.i(
            TAG,
            "portrait rot=$rot matte=${m?.source ?: "none"}(${"%.1f".format((m?.area ?: 0f) * 100)}%) tap=${tapUp != null} " +
                "prep=${t1 - t0}ms segment=${t2 - t1}ms depthWait=${t3 - t2}ms total=${System.currentTimeMillis() - t0}ms | $info",
        )
        return info
    }
}
