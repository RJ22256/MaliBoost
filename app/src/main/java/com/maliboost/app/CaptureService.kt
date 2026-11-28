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
import android.view.WindowManager
import android.widget.Toast
import kotlin.math.max

class CaptureService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var engine: FrameGenEngine? = null
    private var preset = Preset.BALANCED
    private var dpi = 420

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAll(); return START_NOT_STICKY }
        if (intent?.action != ACTION_START || projection != null) return START_NOT_STICKY

        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val overlay = OverlayService.instance
        if (overlay == null) {
            Toast.makeText(this, "Turn on the MaliBoost overlay in Accessibility first", Toast.LENGTH_LONG).show()
            stopAll(); return START_NOT_STICKY
        }

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data = intent.getParcelableExtra(EXTRA_DATA, Intent::class.java) ?: run { stopAll(); return START_NOT_STICKY }
        preset = Preset.entries[intent.getIntExtra(EXTRA_PRESET, Preset.BALANCED.ordinal)]
        val maxFps = intent.getIntExtra(EXTRA_MAX_FPS, 0)
        val showFps = intent.getBooleanExtra(EXTRA_SHOW_FPS, true)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(code, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = stopAll()
            override fun onCapturedContentResize(width: Int, height: Int) {
                val (w, h) = scaled(width, height)
                display?.resize(w, h, dpi)
                engine?.resizeCapture(w, h)
            }
            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                OverlayService.instance?.setVisible(isVisible)
            }
        }, main)

        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        dpi = resources.displayMetrics.densityDpi
        val (w, h) = scaled(bounds.width(), bounds.height())

        val eng = FrameGenEngine(preset, maxFps) { s, o -> OverlayService.instance?.updateFps(s, o) }
        engine = eng
        val input = eng.start(w, h)
        display = proj.createVirtualDisplay(
            "MaliBoost", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, input, null, main
        )
        overlay.showOverlay(showFps) { holder, ow, oh ->
            eng.setOutput(holder?.surface, ow, oh)
        }
        isRunning = true
        return START_NOT_STICKY
    }

    private fun scaled(w: Int, h: Int): Pair<Int, Int> {
        fun even(v: Float) = max(16, (v.toInt() / 2) * 2)
        return even(w * preset.captureScale) to even(h * preset.captureScale)
    }

    private fun stopAll() {
        isRunning = false
        OverlayService.instance?.hideOverlay()
        display?.release(); display = null
        engine?.release(); engine = null
        projection?.stop(); projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { stopAll(); super.onDestroy() }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Frame generation", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("MaliBoost running")
            .setContentText("Tap Stop to end frame generation")
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_START = "com.maliboost.START"
        const val ACTION_STOP = "com.maliboost.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_PRESET = "preset"
        const val EXTRA_MAX_FPS = "maxFps"
        const val EXTRA_SHOW_FPS = "showFps"
        private const val CHANNEL = "fg"
        @Volatile var isRunning = false
    }
}
