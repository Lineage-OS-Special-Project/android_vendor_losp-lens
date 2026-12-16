package app.gpcam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.TotalCaptureResult

/** One RAW frame copied into native memory; free it with Burst.free(). */
class RawFrame(val handle: Long, val result: TotalCaptureResult)

class Burst(
    val frames: List<RawFrame>,
    val width: Int,
    val height: Int,
    val chars: CameraCharacteristics,
    val evComp: Float,
    val rotation: Int,
    /** Short frames at the long frames' ISO, used only to measure the true black level (then freed). */
    val ladder: List<RawFrame> = emptyList(),
    /** Frames are the ISP's YUV_420_888 output (merged as they are), not RAW. */
    val yuv: Boolean = false,
    /** YUV night: brightness still missing from the frames (planned / actual exposure), applied after the merge. */
    val gain: Float = 1f,
    /** ISP frames: colour matrix (linear sRGB, row-major) from ColorCal, applied in the merge; null = none. */
    val colour: FloatArray? = null,
    /**
     * RAW frames of a camera whose DNG colour matrices are placeholders: camera colour (through those matrices) -> the
     * colour the phone's own ISP renders, fitted live by ColorCal; null = none.
     */
    val ispColour: FloatArray? = null,
) {
    fun free() = (frames + ladder).forEach { NativePipeline.freeRaw(it.handle) }
}
