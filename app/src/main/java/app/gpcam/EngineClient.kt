package app.gpcam

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val TAG = "GPCam"

/**
 * Connection to LOSP Lens Engine (the separate app with the AI models). Without it the camera still works; features
 * that need it are hidden unless the phone's own processing covers them.
 */
object EngineClient {
    private const val SERVICE = "app.losp.lens.engine.EngineService"
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    @Volatile private var engine: ILensEngine? = null
    @Volatile private var bound = false

    fun installed(ctx: Context): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(BuildConfig.ENGINE_PACKAGE, 0)
        true
    }
        .getOrDefault(false)

    private val conn =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                engine = ILensEngine.Stub.asInterface(binder)
                Log.i(TAG, "engine connected v${runCatching { engine?.version() }.getOrNull()}")
                lock.withLock { changed.signalAll() }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                engine = null
                Log.w(TAG, "engine disconnected")
            }

            override fun onBindingDied(name: ComponentName) {
                engine = null
                bound = false
                lock.withLock { changed.signalAll() }
            }
        }

    @Synchronized
    fun connect(ctx: Context) {
        if (bound) return
        bound =
            runCatching {
                    ctx.applicationContext.bindService(
                        Intent().setClassName(BuildConfig.ENGINE_PACKAGE, SERVICE),
                        conn,
                        Context.BIND_AUTO_CREATE,
                    )
                }
                .onFailure { Log.w(TAG, "engine bind failed", it) }
                .getOrDefault(false)
        Log.i(TAG, "engine bind ${BuildConfig.ENGINE_PACKAGE} -> $bound")
    }

    /** The engine, waiting up to [timeoutMs] for it to connect. Never call on the main thread. */
    fun await(ctx: Context, timeoutMs: Long = 4000L): ILensEngine? {
        engine?.let {
            return it
        }
        connect(ctx)
        val end = SystemClock.elapsedRealtime() + timeoutMs
        lock.withLock {
            while (engine == null && bound) {
                val left = end - SystemClock.elapsedRealtime()
                if (left <= 0) break
                changed.await(left, TimeUnit.MILLISECONDS)
            }
        }
        return engine
    }
}
