package app.gpcam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult

/** Portrait subject rectangle (normalized, sensor orientation). kind: 0 centre, 1 face, 2 tap. */
class Subject(val rect: FloatArray, val kind: Int)

/** Viewfinder tap in sensor-oriented normalized coordinates. */
class Tap(val x: Float, val y: Float, val at: Long = System.currentTimeMillis())

object Depth {
    /** Tap (last 15 s) beats the largest detected face, which beats the centre. */
    fun subject(result: TotalCaptureResult?, chars: CameraCharacteristics?, tap: Tap?): Subject {
        if (tap != null && System.currentTimeMillis() - tap.at < 15_000) {
            val r = 0.035f
            return Subject(floatArrayOf(tap.x - r, tap.y - r, tap.x + r, tap.y + r), 2)
        }
        val faces = result?.get(CaptureResult.STATISTICS_FACES)
        if (!faces.isNullOrEmpty()) {
            val crop =
                result.get(CaptureResult.SCALER_CROP_REGION)
                    ?: chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (crop != null && crop.width() > 0) {
                val f = faces.maxBy { it.bounds.width() * it.bounds.height() }.bounds
                val ix = f.width() * 0.2f
                val iy = f.height() * 0.2f
                return Subject(
                    floatArrayOf(
                        (f.left + ix - crop.left) / crop.width(),
                        (f.top + iy - crop.top) / crop.height(),
                        (f.right - ix - crop.left) / crop.width(),
                        (f.bottom - iy - crop.top) / crop.height(),
                    ),
                    1,
                )
            }
        }
        return Subject(floatArrayOf(0.4f, 0.4f, 0.6f, 0.6f), 0)
    }

    /**
     * Viewfinder tap (upright, as displayed) to sensor-oriented normalized coordinates, for any sensor orientation the
     * camera reports. The front preview is mirrored, so it is unmirrored first.
     */
    fun tapToSensor(u0: Float, v: Float, sensorOrientation: Int, front: Boolean): Tap {
        val u = if (front) 1f - u0 else u0
        return when (((sensorOrientation % 360) + 360) % 360) {
            90 -> Tap(v, 1f - u)
            180 -> Tap(1f - u, 1f - v)
            270 -> Tap(1f - v, u)
            else -> Tap(u, v)
        }
    }
}
