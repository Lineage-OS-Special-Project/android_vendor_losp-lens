package app.gpcam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import android.util.Log
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * One-time colour calibration of the camera's ISP against its own sensor (owner 2026-12-15). The owner points the
 * camera at something red, green and blue, one at a time; each frame goes to both the RAW and the ISP output. The RAW,
 * through the sensor's factory calibration (the DNG colour matrices), gives the true colour of every patch; the ISP
 * frame what the photo shows. A 3x3 matrix taking the ISP's colours to the true ones is fitted (the ISP's tone curve
 * and local tone mapping measured and taken out), and from it only one number is used: how much more colourful than the
 * truth this ISP renders (Pixel 10 Pro 1.56x, Poco X3 1.28x). Cameras short of the look the owner calls right get the
 * gap closed in part, as vibrance in the merge. Hue and white balance stay the camera's own: a hue matrix fitted under
 * a home's mixed lights made greens greener, and fixed white balance gains were wrong in every other room.
 */
object ColorCal {
    private const val TAG = "GPCam"
    private const val GX = 32
    private const val GY = 24
    /** Pull toward no correction (identity), in units of one average patch: weak data changes little. */
    private const val PRIOR = 25.0
    /**
     * Colourfulness wanted, in times the sensor's true colours (the Pixel 10 Pro ISP's, which the owner calls right).
     */
    private const val LOOK = 1.55f
    /** Share of the gap to LOOK that is closed (as vibrance, in the merge). */
    private const val VIBRANCE_SHARE = 0.4f
    /** Largest change any matrix element may make. */
    private const val MAX_DEV = 0.5f

    /** RAW of one calibration frame: per patch mean R, G, B (DN, black still in) and the brightest DN. */
    class RawBlocks(val rgb: FloatArray, val peak: FloatArray, val cv: FloatArray)

    /** ISP frame: per patch mean linear R, G, B (sRGB decoded) and the brightest luma. */
    class YuvBlocks(val rgb: FloatArray, val peak: FloatArray, val cv: FloatArray)

    private val dec =
        FloatArray(256) { v ->
            (v / 255f).let { if (it <= 0.04045f) it / 12.92f else ((it + 0.055f) / 1.055f).pow(2.4f) }
        }

    fun rawBlocks(img: Image, chars: CameraCharacteristics): RawBlocks? = runCatching {
        val p = img.planes[0]
        val buf = p.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val (rx, ry) =
            when (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
                CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> 1 to 0
                CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> 0 to 1
                CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> 1 to 1
                CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> 0 to 0
                else -> return@runCatching null
            }
        val bw = (img.width / GX) and 1.inv()
        val bh = (img.height / GY) and 1.inv()
        val rgb = FloatArray(GX * GY * 3)
        val peak = FloatArray(GX * GY)
        val cv = FloatArray(GX * GY)
        fun at(x: Int, y: Int) = (buf.getShort(y * p.rowStride + x * 2).toInt() and 0xFFFF).toFloat()
        for (by in 0 until GY) for (bx in 0 until GX) {
            var sr = 0.0
            var sg = 0.0
            var sb = 0.0
            var sgg = 0.0
            var n = 0
            var pk = 0f
            var y = by * bh
            while (y + 1 < (by + 1) * bh) {
                var x = bx * bw
                while (x + 1 < (bx + 1) * bw) {
                    val r = at(x + rx, y + ry)
                    val b = at(x + 1 - rx, y + 1 - ry)
                    val g = (at(x + 1 - rx, y + ry) + at(x + rx, y + 1 - ry)) / 2f
                    sr += r
                    sg += g
                    sb += b
                    sgg += g.toDouble() * g
                    n++
                    pk = max(pk, max(r, max(g, b)))
                    x += 8
                }
                y += 8
            }
            val i = by * GX + bx
            if (n == 0) continue
            rgb[i * 3] = (sr / n).toFloat()
            rgb[i * 3 + 1] = (sg / n).toFloat()
            rgb[i * 3 + 2] = (sb / n).toFloat()
            peak[i] = pk
            val m = sg / n
            cv[i] = (sqrt(max(0.0, sgg / n - m * m)) / max(m, 1.0)).toFloat()
        }
        RawBlocks(rgb, peak, cv)
    }
        .onFailure { Log.w(TAG, "colour cal raw blocks failed: ${it.message}") }
        .getOrNull()

    fun yuvBlocks(img: Image): YuvBlocks? = runCatching {
        val py = img.planes[0]
        val pu = img.planes[1]
        val pv = img.planes[2]
        val yb = py.buffer.duplicate()
        val ub = pu.buffer.duplicate()
        val vb = pv.buffer.duplicate()
        val bw = img.width / GX
        val bh = img.height / GY
        val rgb = FloatArray(GX * GY * 3)
        val peak = FloatArray(GX * GY)
        val cv = FloatArray(GX * GY)
        for (by in 0 until GY) for (bx in 0 until GX) {
            var sr = 0.0
            var sg = 0.0
            var sb = 0.0
            var sll = 0.0
            var sl = 0.0
            var n = 0
            var pk = 0f
            var y = by * bh + 2
            while (y < (by + 1) * bh) {
                var x = bx * bw + 2
                while (x < (bx + 1) * bw) {
                    val yy = (yb.get(y * py.rowStride + x).toInt() and 0xFF).toFloat()
                    val ci = (y / 2) * pu.rowStride + (x / 2) * pu.pixelStride
                    val u = (ub.get(ci).toInt() and 0xFF) - 128f
                    val v = (vb.get((y / 2) * pv.rowStride + (x / 2) * pv.pixelStride).toInt() and 0xFF) - 128f
                    val r = dec[(yy + 1.402f * v).toInt().coerceIn(0, 255)]
                    val g = dec[(yy - 0.344136f * u - 0.714136f * v).toInt().coerceIn(0, 255)]
                    val b = dec[(yy + 1.772f * u).toInt().coerceIn(0, 255)]
                    sr += r
                    sg += g
                    sb += b
                    val l = 0.2126 * r + 0.7152 * g + 0.0722 * b
                    sl += l
                    sll += l * l
                    n++
                    pk = max(pk, yy)
                    x += 8
                }
                y += 8
            }
            val i = by * GX + bx
            if (n == 0) continue
            rgb[i * 3] = (sr / n).toFloat()
            rgb[i * 3 + 1] = (sg / n).toFloat()
            rgb[i * 3 + 2] = (sb / n).toFloat()
            peak[i] = pk
            val m = sl / n
            cv[i] = (sqrt(max(0.0, sll / n - m * m)) / max(m, 1e-4)).toFloat()
        }
        YuvBlocks(rgb, peak, cv)
    }
        .onFailure { Log.w(TAG, "colour cal yuv blocks failed: ${it.message}") }
        .getOrNull()

    /** Per camera: the fitted matrix (null: none trusted), loaded once. */
    private val current = HashMap<String, FloatArray?>()

    private fun stored(context: Context, camera: String): FloatArray? =
        synchronized(current) {
            current.getOrPut(camera) {
                prefs(context)
                    .getString("cm_$camera", null)
                    ?.split(',')
                    ?.mapNotNull { it.toFloatOrNull() }
                    ?.takeIf { it.size == 9 }
                    ?.toFloatArray()
            }
        }

    /**
     * What the merge applies for this camera: 13 floats, a colour matrix (identity), white balance gains (1, 1, 1) and
     * the vibrance gain; null when nothing is to be done.
     */
    fun matrixFor(context: Context, camera: String): FloatArray? {
        // the full gap to the look was too much on screen (owner 2026-12-15, Poco x1.32: "vibrance too
        // strong"); 40 % of it (Poco x1.13) is what he chose
        val sat =
            stored(context, camera)?.let { 1f + ((LOOK * chromaGain(it)).coerceIn(1f, 1.4f) - 1f) * VIBRANCE_SHARE }
                ?: return null
        if (sat < 1.005f) return null
        Log.i(
            TAG,
            "colour apply camera $camera: colour x%.2f (vibrance), hue and white balance the camera's".format(sat),
        )
        return ID + floatArrayOf(1f, 1f, 1f, sat)
    }

    /** How much a colour matrix scales colour (chroma, the part off the grey axis), RMS over all hues. */
    private fun chromaGain(m: FloatArray): Float {
        val u =
            arrayOf(floatArrayOf(0.70710677f, -0.70710677f, 0f), floatArrayOf(0.40824829f, 0.40824829f, -0.81649658f))
        var s = 0f
        for (i in 0 until 2) for (j in 0 until 2) {
            var b = 0f
            for (r in 0 until 3) b += u[i][r] * (m[r * 3] * u[j][0] + m[r * 3 + 1] * u[j][1] + m[r * 3 + 2] * u[j][2])
            s += b * b
        }
        return sqrt(s / 2f)
    }

    /** The one-time calibration of this camera was done (kept across restarts). */
    fun isDone(context: Context, camera: String): Boolean = prefs(context).getBoolean("done_$camera", false)

    /** Forget this camera's calibration (Settings: calibrate again). */
    fun reset(context: Context, camera: String) {
        prefs(context).edit().remove("done_$camera").remove("cm_$camera").apply()
        synchronized(current) { current.remove(camera) }
    }

    private fun prefs(c: Context) = c.getSharedPreferences("gpcam_colour", Context.MODE_PRIVATE)

    /** Patches gathered over one calibration: ISP colour and true colour, both per unit of ISP luminance. */
    class Session {
        val acc = DoubleArray(18)
        val pairs = ArrayList<Pair<DoubleArray, DoubleArray>>()
        /** The same patches the other way round: camera colour (input) -> ISP colour (target). */
        val rev = DoubleArray(18)
        var frames = 0
        /** Hue sectors (of 12) seen with real colour: the calibration wants variety, not one colour. */
        val hues = BooleanArray(12)
        val hueCount
            get() = hues.count { it }
    }

    class Outcome(val applied: Boolean, val text: String)

    /** What one calibration frame gave: usable patches, colourful ones per hue sector, or why none. */
    class FrameStat(val patches: Int, val colourful: Int, val hues: IntArray, val problem: String?)

    private fun bad(why: String) = FrameStat(0, 0, IntArray(12), why)

    private fun solve(acc: DoubleArray): FloatArray {
        val m = FloatArray(9)
        for (c in 0 until 3) {
            val o = c * 6
            val n = acc[o + 5]
            // ridge toward identity: the prior row is (1,0,0), (0,1,0) or (0,0,1)
            val pr = if (c == 0) 1.0 else 0.0
            val pg = if (c == 1) 1.0 else 0.0
            val lam = PRIOR * (acc[o] + acc[o + 2]) / (2 * max(n, 1.0))
            val a11 = acc[o] + lam
            val a12 = acc[o + 1]
            val a22 = acc[o + 2] + lam
            val b1 = acc[o + 3] + lam * pr
            val b2 = acc[o + 4] + lam * pg
            val det = a11 * a22 - a12 * a12
            var mr = pr
            var mg = pg
            if (abs(det) > 1e-12) {
                mr = (b1 * a22 - b2 * a12) / det
                mg = (a11 * b2 - a12 * b1) / det
            }
            val row = floatArrayOf(mr.toFloat(), mg.toFloat(), (1 - mr - mg).toFloat())
            for (k in 0 until 3) {
                val id = if (k == c) 1f else 0f
                m[c * 3 + k] = id + (row[k] - id).coerceIn(-MAX_DEV, MAX_DEV)
            }
        }
        return m
    }

    /**
     * One calibration frame: RAW and ISP patches of the same moment and the frame's result, added to the session.
     * Returns the usable patches (0: the frame was unusable).
     */
    fun add(
        session: Session,
        chars: CameraCharacteristics,
        res: CaptureResult,
        raw: RawBlocks,
        yuv: YuvBlocks,
    ): FrameStat {
        val g = res.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: return bad("Hold on…")
        val gains = floatArrayOf(g.red, g.greenEven, g.greenOdd, g.blue)
        val ccm = NativePipeline.dngCcm(chars, gains, log = false) ?: return bad("This camera can't be calibrated.")
        val white =
            (res.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                    ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
                    ?: 1023)
                .toFloat()
        val dyn = res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val pat = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val black =
            (0 until 4)
                .map { i -> dyn?.getOrNull(i) ?: pat?.getOffsetForIndex(i and 1, i shr 1)?.toFloat() ?: 64f }
                .average()
                .toFloat()
        val lsm = res.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val gG = (gains[1] + gains[2]) / 2f
        class P(val i: Int, val s: DoubleArray, val p: DoubleArray, val ls: Double, val lp: Double)
        val pts = ArrayList<P>()
        for (by in 0 until GY) for (bx in 0 until GX) {
            val i = by * GX + bx
            if (raw.peak[i] > black + 0.9f * (white - black) || yuv.peak[i] > 245f) continue // clipped
            if (raw.cv[i] > 0.15f || yuv.cv[i] > 0.15f) continue // detail: RAW and ISP patches may not line up
            // lens shading as the ISP corrected it (gain map over the whole frame)
            var sh = floatArrayOf(1f, 1f, 1f)
            if (lsm != null) {
                val cx = ((bx + 0.5f) / GX * (lsm.columnCount - 1)).toInt().coerceIn(0, lsm.columnCount - 1)
                val cy = ((by + 0.5f) / GY * (lsm.rowCount - 1)).toInt().coerceIn(0, lsm.rowCount - 1)
                sh =
                    floatArrayOf(
                        lsm.getGainFactor(0, cx, cy),
                        (lsm.getGainFactor(1, cx, cy) + lsm.getGainFactor(2, cx, cy)) / 2f,
                        lsm.getGainFactor(3, cx, cy),
                    )
            }
            val cam =
                DoubleArray(3) { k ->
                    ((raw.rgb[i * 3 + k] - black) / (white - black)).toDouble() *
                        sh[k] *
                        (if (k == 0) gains[0] else if (k == 1) gG else gains[3]) / gG
                }
            if (cam.any { it <= 1e-4 }) continue
            val s = DoubleArray(3) { r -> (0 until 3).sumOf { k -> ccm[r * 3 + k] * cam[k] } }
            val p = DoubleArray(3) { yuv.rgb[i * 3 + it].toDouble() }
            val ls = 0.2126 * s[0] + 0.7152 * s[1] + 0.0722 * s[2]
            val lp = 0.2126 * p[0] + 0.7152 * p[1] + 0.0722 * p[2]
            if (ls <= 1e-4 || lp <= 2e-3 || s.any { it <= 0.0 }) continue
            pts += P(i, s, p, ls, lp)
        }
        if (pts.size < 40) {
            Log.i(TAG, "colour cal frame: ${pts.size} usable patches, skipped")
            return bad("Not enough plain colour: get closer so it fills more of the frame, avoid shine, hold still.")
        }
        // the ISP's global tone curve on these patches: log Lp = a + k log Ls
        val xs = pts.map { ln(it.ls) }
        val ys = pts.map { ln(it.lp) }
        val mx = xs.average()
        val my = ys.average()
        val sxx = xs.sumOf { (it - mx) * (it - mx) }
        val sxy = xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) }
        val syy = ys.sumOf { (it - my) * (it - my) }
        val corr = if (sxx > 0 && syy > 0) sxy / sqrt(sxx * syy) else 0.0
        if (corr < 0.85) {
            Log.i(TAG, "colour cal frame: RAW and ISP do not line up (corr %.2f), skipped".format(corr))
            return bad("Hold the phone still for a moment.")
        }
        val fh = IntArray(12)
        var colourful = 0
        val k = (if (sxx > 1e-9) sxy / sxx else 1.0).coerceIn(0.3, 1.5)
        val a = my - k * mx
        // ...and its local tone mapping: how much brighter than the curve each part of the frame came
        // out, taken from the neighbourhood (median of 5x5 patches) so it follows regions, not colours
        val local = HashMap<Int, Double>()
        for (pt in pts) local[pt.i] = pt.lp / (exp(a) * pt.ls.pow(k))
        for (pt in pts) {
            val bx = pt.i % GX
            val by = pt.i / GX
            val nb = ArrayList<Double>()
            for (dy in -2..2) for (dx in -2..2) local[(by + dy) * GX + (bx + dx)]
                ?.takeIf { bx + dx in 0 until GX && by + dy in 0 until GY }
                ?.let { nb += it }
            nb.sort()
            val gl = nb[nb.size / 2]
            val tl = exp(a) * pt.ls.pow(k) * gl
            val t = DoubleArray(3) { pt.s[it] * tl / pt.ls / pt.lp }
            val p = DoubleArray(3) { pt.p[it] / pt.lp }
            val chroma = p.max() - p.min()
            if (chroma > 0.15) {
                val hue = Math.toDegrees(atan2(sqrt(3.0) * (p[1] - p[2]), 2 * p[0] - p[1] - p[2]))
                fh[(((hue + 360) % 360) / 30).toInt().coerceIn(0, 11)]++
                colourful++
            }
            val w = 1.0 + 6.0 * chroma
            val x1 = p[0] - p[2]
            val x2 = p[1] - p[2]
            for (c in 0 until 3) {
                val o = c * 6
                val yv = t[c] - p[2]
                session.acc[o] += w * x1 * x1
                session.acc[o + 1] += w * x1 * x2
                session.acc[o + 2] += w * x2 * x2
                session.acc[o + 3] += w * x1 * yv
                session.acc[o + 4] += w * x2 * yv
                session.acc[o + 5] += w
            }
            val r1 = t[0] - t[2]
            val r2 = t[1] - t[2]
            for (c in 0 until 3) {
                val o = c * 6
                val yv = p[c] - t[2]
                session.rev[o] += w * r1 * r1
                session.rev[o + 1] += w * r1 * r2
                session.rev[o + 2] += w * r2 * r2
                session.rev[o + 3] += w * r1 * yv
                session.rev[o + 4] += w * r2 * yv
                session.rev[o + 5] += w
            }
            if (session.pairs.size < 8000) session.pairs += p to t
        }
        session.frames++
        Log.i(
            TAG,
            "colour cal frame ${session.frames}: ${pts.size} patches, $colourful colourful, tone k=%.2f corr=%.3f, hues [%s]"
                .format(k, corr, fh.joinToString(",")),
        )
        return FrameStat(pts.size, colourful, fh, null)
    }

    /** End of the calibration: fit, decide, keep (across restarts). */
    fun finish(context: Context, camera: String, session: Session): Outcome {
        if (session.frames < 3) return Outcome(false, "Not enough usable frames. Try again in good light.")
        val m = solve(session.acc)
        val before = sqrt(errOf(session.pairs, ID) / max(session.pairs.size * 3.0, 1.0))
        val after = sqrt(errOf(session.pairs, m) / max(session.pairs.size * 3.0, 1.0))
        val atLimit = (0 until 9).any { abs(m[it] - ID[it]) >= MAX_DEV - 1e-3f }
        // needed: the ISP is clearly off; trusted: the matrix explains most of it
        val needed = before > 0.035
        val trusted = after <= 0.67 * before && !atLimit
        val apply = needed && trusted
        // (earlier versions also kept white balance keys: m_, wb_, wbt_; dropped here)
        val ed =
            prefs(context)
                .edit()
                .putBoolean("done_$camera", true)
                .remove("m_$camera")
                .remove("wb_$camera")
                .remove("wbt_$camera")
        if (apply) ed.putString("cm_$camera", m.joinToString(",")) else ed.remove("cm_$camera")
        ed.commit()
        synchronized(current) { current.remove(camera) }
        Log.i(
            TAG,
            "colour cal $camera ${if (apply) "APPLIED" else "not applied"} (needed=$needed trusted=$trusted): ${session.frames} frames, ${session.pairs.size} patches, hues ${session.hueCount}/12, error %.4f -> %.4f, matrix [%s]"
                .format(
                    before,
                    after,
                    m.joinToString(",") { "%.3f".format(it) },
                ),
        )
        return when {
            apply -> Outcome(true, "Colours calibrated.")
            else -> Outcome(false, "Colours checked: no reliable measurement, colours left as they are.")
        }
    }

    private val ID = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    /**
     * Cameras whose DNG matrices are placeholders (NativePipeline.dngIsPlaceholder) get their colour from the phone's
     * own ISP instead: while the viewfinder runs, a RAW and an ISP frame of the same moment are compared every few
     * seconds (same patches, tone curve and local tone mapping taken out as in the guided calibration) and a 3x3 matrix
     * camera colour -> ISP colour is fitted, white kept white. The sums are kept per camera across launches and slowly
     * forget, so the fit grows with every scene. Until enough is seen, a plain saturation matrix stands in (a sensor's
     * native colour is always flatter than any rendered look).
     */
    private const val AUTO_DECAY = 0.995
    private const val AUTO_MIN_FRAMES = 6
    /** Prior strength: this many average patches, and never less than patches of chroma 0.1. */
    private const val AUTO_PRIOR = 25.0
    private const val AUTO_MAX_DEV = 1.0f
    private const val FALLBACK_SAT = 1.35f

    private fun satMatrix(s: Float): FloatArray {
        val l = floatArrayOf(0.2126f, 0.7152f, 0.0722f)
        return FloatArray(9) { i -> (if (i / 3 == i % 3) s else 0f) + (1f - s) * l[i % 3] }
    }

    private fun autoLoad(context: Context, camera: String): Pair<DoubleArray, Int> {
        val p = prefs(context)
        val acc =
            p.getString("auto_$camera", null)
                ?.split(',')
                ?.mapNotNull { it.toDoubleOrNull() }
                ?.takeIf { it.size == 18 }
                ?.toDoubleArray() ?: DoubleArray(18)
        return acc to p.getInt("autoN_$camera", 0)
    }

    /** One live RAW + ISP pair of a placeholder camera: added to its running fit. */
    fun autoAdd(
        context: Context,
        camera: String,
        chars: CameraCharacteristics,
        res: CaptureResult,
        raw: RawBlocks,
        yuv: YuvBlocks,
    ) {
        val s = Session()
        val st = add(s, chars, res, raw, yuv)
        if (st.problem != null || s.frames == 0) {
            Log.i(TAG, "colour isp-fit $camera: frame skipped (${st.problem})")
            return
        }
        val (acc, n) = autoLoad(context, camera)
        for (i in 0 until 18) acc[i] = acc[i] * AUTO_DECAY + s.rev[i]
        prefs(context).edit().putString("auto_$camera", acc.joinToString(",")).putInt("autoN_$camera", n + 1).apply()
        if ((n + 1) % 5 == 0 || n + 1 == AUTO_MIN_FRAMES) {
            val m = solveRev(acc)
            Log.i(
                TAG,
                "colour isp-fit $camera: ${n + 1} frames, colourful ${st.colourful}, chroma x%.2f, matrix [%s]"
                    .format(
                        chromaGain(m),
                        m.joinToString(",") { "%.3f".format(it) },
                    ),
            )
        }
    }

    private fun solveRev(acc: DoubleArray): FloatArray {
        val prior = satMatrix(FALLBACK_SAT)
        val m = FloatArray(9)
        for (c in 0 until 3) {
            val o = c * 6
            val n = max(acc[o + 5], 1.0)
            val pr = prior[c * 3].toDouble()
            val pg = prior[c * 3 + 1].toDouble()
            val lam = AUTO_PRIOR * max((acc[o] + acc[o + 2]) / (2 * n), 0.01)
            val a11 = acc[o] + lam
            val a12 = acc[o + 1]
            val a22 = acc[o + 2] + lam
            val b1 = acc[o + 3] + lam * pr
            val b2 = acc[o + 4] + lam * pg
            val det = a11 * a22 - a12 * a12
            var mr = pr
            var mg = pg
            if (abs(det) > 1e-12) {
                mr = (b1 * a22 - b2 * a12) / det
                mg = (a11 * b2 - a12 * b1) / det
            }
            val row = floatArrayOf(mr.toFloat(), mg.toFloat(), (1 - mr - mg).toFloat())
            for (k in 0 until 3) m[c * 3 + k] =
                prior[c * 3 + k] + (row[k] - prior[c * 3 + k]).coerceIn(-AUTO_MAX_DEV, AUTO_MAX_DEV)
        }
        return m
    }

    /** The colour matrix for a RAW develop of this camera (null: its DNG calibration is real). */
    fun ispMatrixFor(context: Context, camera: String, chars: CameraCharacteristics): FloatArray? {
        if (!NativePipeline.dngIsPlaceholder(chars)) return null
        val (acc, n) = autoLoad(context, camera)
        if (n < AUTO_MIN_FRAMES) {
            Log.i(TAG, "colour isp-fit $camera: only $n frames yet, generic saturation x$FALLBACK_SAT")
            return satMatrix(FALLBACK_SAT)
        }
        val m = solveRev(acc)
        val g = chromaGain(m)
        if (g !in 0.9f..2.6f) {
            Log.w(TAG, "colour isp-fit $camera: fit out of range (chroma x%.2f), generic saturation instead".format(g))
            return satMatrix(FALLBACK_SAT)
        }
        Log.i(
            TAG,
            "colour isp-fit $camera: $n frames, chroma x%.2f, matrix [%s]"
                .format(g, m.joinToString(",") { "%.3f".format(it) }),
        )
        return m
    }

    private fun errOf(sample: List<Pair<DoubleArray, DoubleArray>>, m: FloatArray): Double {
        var e = 0.0
        for ((p, t) in sample) for (c in 0 until 3) {
            val q = m[c * 3] * p[0] + m[c * 3 + 1] * p[1] + m[c * 3 + 2] * p[2]
            e += (t[c] - q) * (t[c] - q)
        }
        return e
    }
}
