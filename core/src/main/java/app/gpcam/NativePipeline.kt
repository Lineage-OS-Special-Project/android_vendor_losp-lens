package app.gpcam

import android.graphics.Bitmap
import android.graphics.Gainmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.util.Log
import android.util.Size
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

private const val TAG = "GPCam"

/**
 * Collects the per-frame metadata the native merge needs (black/white level, exposure, noise, white balance, colour
 * matrix, lens shading), runs gpcam.cpp, then encodes the result as an Ultra HDR JPEG (SDR image + single-channel gain
 * map).
 */
object NativePipeline {
    private const val RMAX = 4f
    private const val GM_STEP = 4

    init {
        System.loadLibrary("gpcam")
    }

    external fun copyRaw(buf: ByteBuffer, rowStride: Int, w: Int, h: Int): Long

    external fun freeRaw(handle: Long)

    external fun copyYuv(
        y: ByteBuffer,
        yRow: Int,
        u: ByteBuffer,
        v: ByteBuffer,
        uvRow: Int,
        uvPix: Int,
        w: Int,
        h: Int,
    ): Long

    private external fun mergeYuv(
        frames: LongArray,
        w: Int,
        h: Int,
        ref: Int,
        gain: Float,
        colour: FloatArray?,
        pixels: IntArray,
    ): String

    private external fun yuvPreview(frame: Long, w: Int, h: Int, step: Int, pixels: IntArray)

    /**
     * Postview (as Pixel Camera shows one): the burst's reference frame as it came from the ISP, every step-th pixel,
     * in a few tens of ms, to save and show at once while the merge runs.
     */
    fun preview(b: Burst, step: Int = 2): Bitmap? {
        if (!b.yuv || b.frames.isEmpty()) return null
        val ow = b.width / step
        val oh = b.height / step
        val px = IntArray(ow * oh)
        yuvPreview(b.frames.last().handle, b.width, b.height, step, px)
        return Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
    }

    /** Night from the ISP's frames: align + merge only, the phone's own processing stays as it is. */
    private fun runYuv(b: Burst): Bitmap {
        val px = IntArray(b.width * b.height)
        val stats =
            mergeYuv(
                LongArray(b.frames.size) { b.frames[it].handle },
                b.width,
                b.height,
                b.frames.lastIndex,
                b.gain,
                b.colour,
                px,
            )
        Log.i(TAG, stats)
        val bmp = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return bmp
    }

    private external fun rawBuffer(handle: Long, w: Int, h: Int): ByteBuffer

    private external fun estimateBlack(
        longFrame: Long,
        shortFrame: Long,
        w: Int,
        h: Int,
        ratio: Float,
        white: Float,
    ): FloatArray

    /**
     * True black level per CFA position from the ladder frames: a long and a short frame at the same ISO see the same
     * black and signal in proportion to exposure, so black = (short - r*long)/(1-r) (median over 32x32 px blocks). The
     * HAL's reported black can be off by 1-2 DN, which decides the colour of a dim photo (2026-12-13 Poco: reported
     * 65/63/64/65, the two greens proved it wrong).
     */
    private fun ladderBlack(b: Burst, reported: FloatArray, white: Float): FloatArray? {
        if (b.ladder.isEmpty()) return null
        val iso = b.ladder[0].result.get(CaptureResult.SENSOR_SENSITIVITY)
        val est =
            b.ladder.mapNotNull { lad ->
                val ts = lad.result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                val long =
                    b.frames
                        .filter { it.result.get(CaptureResult.SENSOR_SENSITIVITY) == iso }
                        .minByOrNull { abs((it.result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) - ts) }
                        ?: return@mapNotNull null
                val ratio = expOf(lad.result) / expOf(long.result)
                if (ratio >= 0.8f) return@mapNotNull null
                estimateBlack(long.handle, lad.handle, b.width, b.height, ratio, white).also {
                    Log.i(
                        TAG,
                        "black ladder ratio=%.3f est=%s blocks=%d reported=%s"
                            .format(
                                ratio,
                                it.copyOfRange(0, 4).joinToString { v -> "%.2f".format(v) },
                                it[4].toInt(),
                                reported.joinToString(),
                            ),
                    )
                }
            }
        if (est.isEmpty() || est.any { it[4] < 200f }) return null
        val black = FloatArray(4) { p -> est.map { it[p] }.average().toFloat() }
        if (black.indices.any { abs(black[it] - reported[it]) > 8f }) {
            Log.w(TAG, "black ladder rejected (too far from reported)")
            return null
        }
        return black
    }

    /** Debug builds: every night burst's frames are written here as DNG for offline analysis. */
    @Volatile var dumpDir: File? = null

    private fun dumpDng(b: Burst) {
        val dir = dumpDir ?: return
        if (b.frames.size < 4) return
        runCatching {
            dir.mkdirs()
            dir.listFiles()?.forEach { it.delete() }
            val stamp = System.currentTimeMillis()
            val pick = listOf(0, b.frames.size / 2, b.frames.lastIndex).distinct()
            val items = pick.map { "f$it" to b.frames[it] } + b.ladder.take(1).map { "L0" to it }
            for ((name, f) in items) {
                FileOutputStream(File(dir, "night_${stamp}_$name.dng")).use { out ->
                    DngCreator(b.chars, f.result).use { d ->
                        d.writeByteBuffer(out, Size(b.width, b.height), rawBuffer(f.handle, b.width, b.height), 0)
                    }
                }
            }
            Log.i(TAG, "dumped DNG frames $pick to $dir")
        }
            .onFailure { Log.w(TAG, "DNG dump failed", it) }
    }

    external fun applyProfile(bmp: Bitmap, profile: Int)

    external fun portrait(
        bmp: Bitmap,
        gain: Bitmap?,
        mask: FloatArray?,
        mw: Int,
        mh: Int,
        depth: FloatArray,
        dw: Int,
        dh: Int,
        subject: FloatArray,
        subjectKind: Int,
        strength: Float,
    ): String

    private external fun process(
        frames: LongArray,
        w: Int,
        h: Int,
        ref: Int,
        norm: FloatArray,
        noise: FloatArray,
        gains: FloatArray,
        ccm: FloatArray,
        shade: FloatArray,
        sCols: Int,
        sRows: Int,
        rx: Int,
        ry: Int,
        exposure: Float,
        blurPx: Float,
        ev100: Float,
        pixels: IntArray,
        gm: ByteArray,
        gmStep: Int,
        rmax: Float,
    ): String

    /**
     * Auto white balance on the RAW: 16x16 px blocks, black subtracted, clipped and near-black blocks left out. Returns
     * shades-of-grey (p=4) and dominant-neutral (the brightness-weighted centre of the most common chroma) estimates as
     * [R gain, B gain, R gain, B gain], green = 1.
     */
    private fun awbFromRaw(handle: Long, w: Int, h: Int, black: FloatArray, rx: Int, ry: Int): FloatArray? {
        val buf = rawBuffer(handle, w, h).order(ByteOrder.nativeOrder()).asShortBuffer()
        val k = 8
        val bw = w / 2 / k
        val bh = h / 2 / k
        val rs = DoubleArray(bw * bh)
        val gs = DoubleArray(bw * bh)
        val bs = DoubleArray(bw * bh)
        val maxv = DoubleArray(bw * bh)
        for (y in 0 until bh * k * 2) {
            val by = y / (2 * k)
            for (x in 0 until bw * k * 2) {
                val p = ((y and 1) shl 1) or (x and 1)
                val v = (buf.get(y * w + x).toInt() and 0xffff) - black[p]
                val i = by * bw + x / (2 * k)
                val isR = (x and 1) == rx && (y and 1) == ry
                val isB = (x and 1) != rx && (y and 1) != ry
                when {
                    isR -> rs[i] += v
                    isB -> bs[i] += v
                    else -> gs[i] += v * 0.5
                }
                if (v > maxv[i]) maxv[i] = v.toDouble()
            }
        }
        val n = (k * k).toDouble()
        val lr = ArrayList<Double>()
        val lb = ArrayList<Double>()
        val wg = ArrayList<Double>()
        var sr = 0.0
        var sg = 0.0
        var sb = 0.0
        val clip = 0.9 * (1023 - black[0])
        for (i in 0 until bw * bh) {
            val r = rs[i] / n
            val g = gs[i] / n
            val bb = bs[i] / n
            if (g < 8 || r < 1 || bb < 1 || maxv[i] > clip) continue
            sr += r.pow(4)
            sg += g.pow(4)
            sb += bb.pow(4)
            lr.add(ln(g / r))
            lb.add(ln(g / bb))
            wg.add(g)
        }
        if (lr.size < 200) return null
        val sogR = (sg / sr).pow(0.25).toFloat()
        val sogB = (sg / sb).pow(0.25).toFloat()
        var er = lr.sorted()[lr.size / 2]
        var eb = lb.sorted()[lb.size / 2]
        repeat(5) {
            val d = DoubleArray(lr.size) { hypot(lr[it] - er, lb[it] - eb) }
            val cut = d.sorted()[(d.size * 0.3).toInt()]
            var a = 0.0
            var c = 0.0
            var ws = 0.0
            for (j in d.indices) if (d[j] < cut) {
                a += lr[j] * wg[j]
                c += lb[j] * wg[j]
                ws += wg[j]
            }
            if (ws > 0) {
                er = a / ws
                eb = c / ws
            }
        }
        return floatArrayOf(sogR, sogB, exp(er).toFloat(), exp(eb).toFloat())
    }

    /**
     * Camera RGB (white balanced) -> linear sRGB from the sensor's DNG calibration (DNG spec 1.7, "Mapping Camera Color
     * Space to CIE XYZ Space"): colour temperature from the neutral, forward matrix and calibration transform
     * interpolated by inverse temperature, then XYZ(D50) -> sRGB. Needed because some HALs (Poco X3 NFC) report an
     * identity COLOR_CORRECTION_TRANSFORM for RAW.
     */
    /**
     * True when the sensor's DNG calibration is a stand-in, not a measurement: the forward matrix is the sRGB ->
     * XYZ(D50) matrix itself, i.e. "camera colour = sRGB" (Poco X3 NFC front S5K3T2, 2026-12-15). Developing through it
     * leaves the sensor's native, washed-out colours.
     */
    fun dngIsPlaceholder(c: CameraCharacteristics): Boolean {
        val srgbToXyzD50 =
            doubleArrayOf(
                0.4360747,
                0.3850649,
                0.1430804,
                0.2225045,
                0.7168786,
                0.0606169,
                0.0139322,
                0.0971045,
                0.7141733,
            )
        val fms =
            listOf(CameraCharacteristics.SENSOR_FORWARD_MATRIX1, CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
                .mapNotNull { k -> c.get(k)?.let { t -> DoubleArray(9) { t.getElement(it % 3, it / 3).toDouble() } } }
        if (fms.isEmpty()) return false
        return fms.all { fm -> (0 until 9).all { abs(fm[it] - srgbToXyzD50[it]) < 0.03 } }
    }

    fun dngCcm(c: CameraCharacteristics, gains: FloatArray, log: Boolean = true): FloatArray? {
        fun m(t: ColorSpaceTransform?) = t?.let { x -> DoubleArray(9) { x.getElement(it % 3, it / 3).toDouble() } }
        val fm1 = m(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)) ?: return null
        val fm2 = m(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)) ?: fm1
        val cm1 = m(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)) ?: return null
        val cm2 = m(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)) ?: cm1
        val id = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        val cc1 = m(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)) ?: id
        val cc2 = m(c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)) ?: cc1
        val t1 = illuminantK(c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1))
        val t2 = illuminantK(c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: -1)
        fun mul(a: DoubleArray, b: DoubleArray) =
            DoubleArray(9) { i -> (0 until 3).sumOf { k -> a[i / 3 * 3 + k] * b[k * 3 + i % 3] } }
        fun mulv(a: DoubleArray, v: DoubleArray) =
            DoubleArray(3) { r -> (0 until 3).sumOf { k -> a[r * 3 + k] * v[k] } }
        fun inv(a: DoubleArray): DoubleArray {
            val d =
                a[0] * (a[4] * a[8] - a[5] * a[7]) - a[1] * (a[3] * a[8] - a[5] * a[6]) +
                    a[2] * (a[3] * a[7] - a[4] * a[6])
            return doubleArrayOf(
                (a[4] * a[8] - a[5] * a[7]) / d,
                (a[2] * a[7] - a[1] * a[8]) / d,
                (a[1] * a[5] - a[2] * a[4]) / d,
                (a[5] * a[6] - a[3] * a[8]) / d,
                (a[0] * a[8] - a[2] * a[6]) / d,
                (a[2] * a[3] - a[0] * a[5]) / d,
                (a[3] * a[7] - a[4] * a[6]) / d,
                (a[1] * a[6] - a[0] * a[7]) / d,
                (a[0] * a[4] - a[1] * a[3]) / d,
            )
        }
        fun lerp(a: DoubleArray, b: DoubleArray, cct: Double): DoubleArray {
            val wt =
                if (t1 == null || t2 == null || t1 == t2) 1.0
                else ((1 / cct - 1 / t2) / (1 / t1 - 1 / t2)).coerceIn(0.0, 1.0)
            return DoubleArray(9) { wt * a[it] + (1 - wt) * b[it] }
        }
        val gG = (gains[1] + gains[2]) / 2.0
        val n = doubleArrayOf(gG / gains[0], 1.0, gG / gains[3])
        var cct = 5000.0
        repeat(8) {
            val xyz = mulv(inv(mul(lerp(cc1, cc2, cct), lerp(cm1, cm2, cct))), n)
            val s = xyz.sum()
            val k = (xyz[0] / s - 0.3320) / (0.1858 - xyz[1] / s)
            cct = (449 * k * k * k + 3525 * k * k + 6823.3 * k + 5520.33).coerceIn(2000.0, 12000.0)
        }
        val fm = lerp(fm1, fm2, cct)
        val cc = lerp(cc1, cc2, cct)
        val ccInv = inv(cc)
        val refN = mulv(ccInv, n)
        val d = doubleArrayOf(1 / refN[0], 0.0, 0.0, 0.0, 1 / refN[1], 0.0, 0.0, 0.0, 1 / refN[2])
        val diagN = doubleArrayOf(n[0], 0.0, 0.0, 0.0, n[1], 0.0, 0.0, 0.0, n[2])
        val xyzD50ToSrgb =
            doubleArrayOf(
                3.1338561,
                -1.6168667,
                -0.4906146,
                -0.9787684,
                1.9161415,
                0.0334540,
                0.0719453,
                -0.2289914,
                1.4052427,
            )
        val out = mul(xyzD50ToSrgb, mul(fm, mul(d, mul(ccInv, diagN))))
        if (log) Log.i(TAG, "dng ccm cct=${cct.toInt()}K illum=$t1/$t2 ccm=${out.joinToString { "%.3f".format(it) }}")
        return FloatArray(9) { out[it].toFloat() }
    }

    /** EXIF LightSource code -> colour temperature (K). */
    private fun illuminantK(code: Int?): Double? =
        when (code) {
            1,
            4,
            9 -> 5500.0
            2,
            14 -> 4150.0
            3,
            17,
            24 -> 2856.0
            10 -> 6500.0
            11 -> 7500.0
            12 -> 6430.0
            13 -> 5000.0
            15 -> 3450.0
            18 -> 4874.0
            19 -> 6774.0
            20 -> 5503.0
            21 -> 6504.0
            22 -> 7504.0
            23 -> 5003.0
            else -> null
        }

    private fun expOf(r: TotalCaptureResult): Float =
        (r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 1L).toFloat() * (r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100)

    fun run(b: Burst): Bitmap {
        if (b.yuv) return runYuv(b)
        val t0 = System.currentTimeMillis()
        val w = b.width
        val h = b.height
        val c = b.chars
        val ref = b.frames.lastIndex
        val r = b.frames[ref].result
        val refExp = expOf(r)

        val norm = FloatArray(b.frames.size * 8)
        val pattern = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val refDyn = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val refWhite =
            (r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                    ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
                    ?: 1023)
                .toFloat()
        val reportedBlack =
            FloatArray(4) { p ->
                refDyn?.getOrNull(p) ?: (pattern?.getOffsetForIndex(p and 1, p shr 1)?.toFloat() ?: 64f)
            }
        val measuredBlack = runCatching {
            ladderBlack(b, reportedBlack, refWhite)
        }
            .onFailure { Log.w(TAG, "black ladder failed", it) }
            .getOrNull()
        dumpDng(b)
        b.ladder.forEach { freeRaw(it.handle) }
        b.frames.forEachIndexed { f, fr ->
            val dyn = fr.result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
            val white =
                (fr.result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                        ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
                        ?: 1023)
                    .toFloat()
            val k = refExp / expOf(fr.result)
            for (p in 0 until 4) {
                val black =
                    measuredBlack?.get(p)
                        ?: dyn?.getOrNull(p)
                        ?: (pattern?.getOffsetForIndex(p and 1, p shr 1)?.toFloat() ?: 64f)
                norm[f * 8 + p] = black
                norm[f * 8 + 4 + p] = k / (white - black)
            }
        }
        val np = r.get(CaptureResult.SENSOR_NOISE_PROFILE)
        val noise =
            FloatArray(8) { i ->
                if (i < 4) (np?.getOrNull(i)?.first ?: 1e-4).toFloat()
                else (np?.getOrNull(i - 4)?.second ?: 1e-6).toFloat()
            }
        val g = r.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val gains0 =
            if (g != null) floatArrayOf(g.red, g.greenEven, g.greenOdd, g.blue) else floatArrayOf(2f, 1f, 1f, 1.6f)
        val t = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val ccmHal = FloatArray(9) { i -> t?.getElement(i % 3, i / 3)?.toFloat() ?: if (i % 4 == 0) 1f else 0f }
        val lsm = r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val sCols = lsm?.columnCount ?: 1
        val sRows = lsm?.rowCount ?: 1
        val shade =
            FloatArray(4 * sCols * sRows) { i ->
                val ch = i / (sCols * sRows)
                val j = i % (sCols * sRows)
                lsm?.getGainFactor(ch, j % sCols, j / sCols) ?: 1f
            }
        val (rx, ry) =
            when (c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> 1 to 0
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> 0 to 1
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> 1 to 1
                else -> 0 to 0
            }
        // White balance measured on the photo itself (the HAL's AWB drifts in dim light: 2026-12-13
        // Poco shot, white radiator needed B=2.63, HAL gave 2.43), then the DNG colour maths.
        val awb = awbFromRaw(b.frames[ref].handle, w, h, norm.copyOfRange(ref * 8, ref * 8 + 4), rx, ry)
        val gainsWb =
            if (awb == null) gains0
            else {
                val (sogR, sogB, domR, domB) = awb
                val agree = abs(ln(sogR / domR)) < 0.05 && abs(ln(sogB / domB)) < 0.05
                val gR = if (agree) domR else sqrt(gains0[0] * sogR)
                val gB = if (agree) domB else sqrt(gains0[3] * sogB)
                Log.i(
                    TAG,
                    "awb raw sog=%.3f,%.3f neutral=%.3f,%.3f hal=%.3f,%.3f agree=%s -> %.3f,%.3f"
                        .format(sogR, sogB, domR, domB, gains0[0], gains0[3], agree, gR, gB),
                )
                floatArrayOf(gR, 1f, 1f, gB)
            }
        val ccmDng = dngCcm(c, gainsWb) ?: ccmHal
        val ccm =
            b.ispColour?.let { m ->
                FloatArray(9) { i ->
                        (0 until 3).sumOf { k -> (m[i / 3 * 3 + k] * ccmDng[k * 3 + i % 3]).toDouble() }.toFloat()
                    }
                    .also {
                        Log.i(
                            TAG,
                            "colour: ISP-fitted matrix applied, ccm=${it.joinToString { v -> "%.3f".format(v) }}",
                        )
                    }
            }
                ?: ccmDng.also {
                    Log.i(
                        TAG,
                        "colour: DNG matrix only (${if (dngIsPlaceholder(c)) "placeholder, no ISP fit" else "real calibration"})",
                    )
                }
        val exposure = 2f.pow(-b.evComp)
        // The lens: f-number and pixel pitch give the diffraction spot (Airy radius, green light) the
        // sharpening is sized to; with shutter and ISO they give the scene's EV100 for the tone key.
        val fNum =
            r.get(CaptureResult.LENS_APERTURE)
                ?: c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
                ?: 1.8f
        val pitchUm = (c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 6f) * 1000f / w
        val blurPx = 1.22f * 0.55f * fNum / pitchUm
        val tSec = (r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 33_000_000L) / 1e9
        val iso = (r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100).toDouble()
        val ev100 = (ln(fNum * fNum / tSec * 100.0 / iso) / ln(2.0)).toFloat()
        // full white balance: partial adaptation applied on camera-RGB gains left a green cast (2026-12-13 shots)
        val dAdapt = 1f
        val gG = (gainsWb[1] + gainsWb[2]) / 2f
        val gains = FloatArray(4) { i -> if (i == 1 || i == 2) gainsWb[i] else gG * (gainsWb[i] / gG).pow(dAdapt) }
        Log.i(
            TAG,
            "awb D=${"%.2f".format(dAdapt)} gains=${gains0.joinToString { "%.2f".format(it) }} -> ${gains.joinToString { "%.2f".format(it) }}",
        )
        Log.i(
            TAG,
            "diag black=${norm.copyOfRange(0, 4).joinToString()} scale=${norm.copyOfRange(4, 8).joinToString { "%.6f".format(it) }} dynBlack=${r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.joinToString()} dynWhite=${r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)} " +
                "noiseS=${noise.copyOfRange(0, 4).joinToString { "%.3g".format(it) }} noiseO=${noise.copyOfRange(4, 8).joinToString { "%.3g".format(it) }} ccm=${ccm.joinToString { "%.3f".format(it) }} cfaChar=${c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)} awbMode=${r.get(CaptureResult.CONTROL_AWB_MODE)} ccMode=${r.get(CaptureResult.COLOR_CORRECTION_MODE)}",
        )
        Log.i(
            TAG,
            "lens f/$fNum pitch=${"%.2f".format(pitchUm)}um airy=${"%.2f".format(blurPx)}px ev100=${"%.2f".format(ev100)}",
        )
        Log.i(
            TAG,
            "focus afState=${r.get(CaptureResult.CONTROL_AF_STATE)} distance=${r.get(CaptureResult.LENS_FOCUS_DISTANCE)} faces=${r.get(CaptureResult.STATISTICS_FACES)?.size}",
        )
        Log.i(
            TAG,
            "pipeline frames=${b.frames.size} ref=$ref ${w}x$h cfa=$rx,$ry exposure=x$exposure shading=${sCols}x$sRows " +
                b.frames.joinToString(" ", "exp/iso=") {
                    "${(it.result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0) / 1000}us/${it.result.get(CaptureResult.SENSOR_SENSITIVITY)}"
                },
        )

        val gmW = (w + GM_STEP - 1) / GM_STEP
        val gmH = (h + GM_STEP - 1) / GM_STEP
        val pixels = IntArray(w * h)
        val gm = ByteArray(gmW * gmH)
        process(
            LongArray(b.frames.size) { b.frames[it].handle },
            w,
            h,
            ref,
            norm,
            noise,
            gains,
            ccm,
            shade,
            sCols,
            sRows,
            rx,
            ry,
            exposure,
            blurPx,
            ev100,
            pixels,
            gm,
            GM_STEP,
            RMAX,
        )
        val t1 = System.currentTimeMillis()

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        val gmBmp = Bitmap.createBitmap(gmW, gmH, Bitmap.Config.ALPHA_8)
        val stride = gmBmp.rowBytes
        val packed = ByteArray(stride * gmH)
        for (y in 0 until gmH) System.arraycopy(gm, y * gmW, packed, y * stride, gmW)
        gmBmp.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
        bmp.gainmap =
            Gainmap(gmBmp).apply {
                setRatioMin(1f, 1f, 1f)
                setRatioMax(RMAX, RMAX, RMAX)
                setGamma(1f, 1f, 1f)
                setEpsilonSdr(0f, 0f, 0f)
                setEpsilonHdr(0f, 0f, 0f)
                setMinDisplayRatioForHdrTransition(1f)
                setDisplayRatioForFullHdr(RMAX)
            }
        Log.i(TAG, "pipeline native=${t1 - t0}ms bitmap=${System.currentTimeMillis() - t1}ms")
        return bmp
    }
}
