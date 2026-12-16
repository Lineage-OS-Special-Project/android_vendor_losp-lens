package app.losp.lens.engine

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import app.gpcam.ILensEngine
import app.gpcam.Portrait
import app.gpcam.Subject
import app.gpcam.Tap

private const val TAG = "LospLensEngine"

/** Bound by the camera app (signature permission); every call runs on a binder thread. */
class EngineService : Service() {
    private val binder =
        object : ILensEngine.Stub() {
            override fun version() = 1

            override fun warm() = Portrait.warm(applicationContext)

            override fun portrait(
                bmp: Bitmap,
                rotation: Int,
                subjectRect: FloatArray,
                subjectKind: Int,
                tap: FloatArray?,
                strength: Float,
            ): Bundle {
                val gm = bmp.gainmap
                val b =
                    if (bmp.isMutable) bmp
                    else bmp.copy(Bitmap.Config.ARGB_8888, true).also { if (gm != null) it.gainmap = gm }
                val t = tap?.takeIf { it.size >= 2 }?.let { Tap(it[0], it[1]) }
                val info =
                    Portrait.apply(applicationContext, b, rotation, Subject(subjectRect, subjectKind), t, strength)
                Log.i(TAG, "portrait ${b.width}x${b.height} gainmap=${b.gainmap != null} $info")
                return Bundle().apply {
                    putParcelable("bitmap", b)
                    putString("info", info)
                }
            }
        }

    override fun onBind(intent: Intent): IBinder = binder
}
