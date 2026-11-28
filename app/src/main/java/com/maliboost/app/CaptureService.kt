package com.maliboost.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.widget.Toast
import com.maliboost.app.engine.FrameGenEngine
import com.maliboost.app.lsfg.Lsfg
import com.maliboost.app.overlay.OverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import kotlin.math.max

class CaptureService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var engine: FrameGenEngine? = null
    private var engineKey: List<Any>? = null
    private var contentW = 0
    private var contentH = 0
    private var dpi = 420
    private var refreshHz = 60f
    private var resizeJob: Job? = null
    @Volatile private var generation = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAll(); return START_NOT_STICKY }
        if (intent?.action != ACTION_START || projection != null) return START_NOT_STICKY

        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        Settings.init(this)
        Gpu.ensure()

        val overlay = OverlayService.instance
        if (overlay == null) {
            Toast.makeText(this, "Turn on the MaliBoost overlay in Accessibility first", Toast.LENGTH_LONG).show()
            stopAll(); return START_NOT_STICKY
        }
        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data = intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            ?: run { stopAll(); return START_NOT_STICKY }

        val proj = getSystemService(MediaProjectionManager::class.java).getMediaProjection(code, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = stopAll()
            override fun onCapturedContentResize(width: Int, height: Int) {
                if (width == contentW && height == contentH) return
                contentW = width; contentH = height
                resizeJob?.cancel()
                resizeJob = scope.launch { delay(150); rebuild() }   // rotations fire several resizes
            }
            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                OverlayService.instance?.setContentVisible(isVisible)
            }
        }, main)

        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        contentW = bounds.width(); contentH = bounds.height()
        dpi = resources.displayMetrics.densityDpi
        refreshHz = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate ?: 60f

        rebuild()
        scope.launch { Settings.config.collect { applyLive(it) } }
        return START_NOT_STICKY
    }

    /** Settings that don't need a new pipeline are pushed straight into the engine. */
    private fun applyLive(c: FgConfig) {
        if (projection == null) return
        if (c.pipelineKey() != engineKey) { rebuild(); return }
        if (engine == null) return      // a rebuild is in flight
        RootBoost.apply(this, c, OverlayService.instance?.gamePackage)
        engine?.apply {
            multiplier = c.multiplier
            latency = c.latency
            active = c.enabled
        }
        OverlayService.instance?.apply {
            applyOutputVisibility()
            showBubble(c.showBubble)
        }
    }

    private fun captureSize(preset: Preset): Pair<Int, Int> {
        fun even(v: Float) = max(16, (v.toInt() / 2) * 2)
        return even(contentW * preset.captureScale) to even(contentH * preset.captureScale)
    }

    /**
     * (Re)builds the pipeline. Runs on [lifecycle], never on the main thread:
     * tearing down GL threads can take a moment and must never freeze the UI
     * (that froze v0.2-dev builds into "app isn't responding").
     */
    private fun rebuild() {
        if (projection == null) return
        val overlay = OverlayService.instance ?: return stopAll()
        var c = Settings.config.value
        if (c.backend == Backend.LSFG && !(Lsfg.available && Lsfg.isImported(this))) {
            Settings.update(this) { it.copy(backend = Backend.MALIBOOST) }
            c = Settings.config.value
        }
        val gen = ++generation
        val old = engine
        engine = null
        engineKey = c.pipelineKey()
        display?.surface = null
        overlay.removeOutputWindow()     // surface goes away before the old presenter is released

        val preset = c.effectivePreset()
        val (w, h) = captureSize(preset)
        val shaderDir = Lsfg.shaderDir(this).absolutePath
        lifecycle.execute {
            old?.let { runCatching { it.release() } }
            if (gen != generation) return@execute
            val eng = FrameGenEngine(
                capW = w, capH = h, preset = preset, backend = c.backend,
                lsfgMultiplier = c.lsfgMultiplier(), lsfgFlowScale = c.flowScale,
                lsfgPerformance = c.lsfgPerformance, lsfgShaderDir = shaderDir,
                refreshHz = refreshHz, listener = engineListener,
            )
            val surface = try {
                eng.start()
            } catch (t: Throwable) {
                Log.e(TAG, "Engine start failed", t)
                CrashLog.record(t, fatal = false, where = "engine start (${c.backend.label})")
                runCatching { eng.release() }
                main.post {
                    if (c.backend == Backend.LSFG) {
                        toast("Lossless engine couldn't start on this GPU: ${t.message}. Using MaliBoost.")
                        Settings.update(this) { it.copy(backend = Backend.MALIBOOST) }   // triggers rebuild
                    } else {
                        toast("Frame generation couldn't start: ${t.message}")
                        stopAll()
                    }
                }
                return@execute
            }
            main.post { attach(gen, eng, surface, w, h, c) }
        }
    }

    private fun attach(gen: Int, eng: FrameGenEngine, surface: android.view.Surface, w: Int, h: Int, c: FgConfig) {
        val proj = projection
        val overlay = OverlayService.instance
        if (gen != generation || proj == null || overlay == null) {
            lifecycle.execute { runCatching { eng.release() } }
            return
        }
        eng.multiplier = c.multiplier
        eng.latency = c.latency
        eng.active = c.enabled
        engine = eng
        val vd = display
        if (vd == null) {
            display = proj.createVirtualDisplay(
                "MaliBoost", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, main
            )
        } else {
            vd.resize(w, h, dpi)
            vd.surface = surface
        }
        overlay.showOutput(w, h) { holder, ow, oh -> eng.setOutput(holder?.surface, ow, oh) }
        overlay.showBubble(c.showBubble)
        Status.state.value = RunStatus(running = true, backend = c.backend, capture = "${w}×$h")
        overlay.updateStatus(Status.state.value)
        RootBoost.apply(this, c, overlay.gamePackage)
        isRunning = true
    }

    private val engineListener = object : FrameGenEngine.Listener {
        override fun onStats(srcFps: Float, outFps: Float, workMs: Float, displayHz: Float) = main.post {
            val s = Status.state.value.copy(srcFps = srcFps, outFps = outFps, workMs = workMs, displayHz = displayHz)
            Status.state.value = s
            OverlayService.instance?.updateStatus(s)
        }.let { }

        override fun onError(message: String) = main.post {
            Log.e(TAG, "Engine error: $message")
            if (engine?.backend == Backend.LSFG) {
                toast("Lossless engine error: $message. Switched to MaliBoost.")
                Settings.update(this@CaptureService) { it.copy(backend = Backend.MALIBOOST) }
            }
        }.let { }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun stopAll() {
        isRunning = false
        RootBoost.restore()
        scope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        OverlayService.instance?.hideAll()
        generation++
        display?.release(); display = null
        engine?.let { e -> lifecycle.execute { runCatching { e.release() } } }
        engine = null
        engineKey = null
        projection?.stop(); projection = null
        Status.state.value = RunStatus()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (projection != null) stopAll()
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Frame generation", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CaptureService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentTitle("MaliBoost is running")
            .setContentText("Tap the ⚡ bubble in-game for settings")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "MaliBoost"
        const val ACTION_START = "com.maliboost.START"
        const val ACTION_STOP = "com.maliboost.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "fg"
        @Volatile var isRunning = false

        /** Process-wide so it outlives any one service instance (never shut down). */
        private val lifecycle = Executors.newSingleThreadExecutor { r -> Thread(r, "MB-lifecycle") }
    }
}
