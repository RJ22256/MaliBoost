package com.maliboost.app

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Hosts the full-screen output window. It is an accessibility service only
 * so the overlay counts as "trusted": touches go through to the game even
 * though the overlay is fully opaque. It never reads screen content.
 */
class OverlayService : AccessibilityService() {

    fun interface SurfaceListener {
        fun onSurface(holder: SurfaceHolder?, w: Int, h: Int)
    }

    private var root: FrameLayout? = null
    private var fpsView: TextView? = null

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        hideOverlay()
        instance = null
        return super.onUnbind(intent)
    }

    fun showOverlay(showFps: Boolean, listener: SurfaceListener) {
        hideOverlay()
        val wm = getSystemService(WindowManager::class.java)
        val frame = FrameLayout(this)
        val sv = SurfaceView(this)
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) = listener.onSurface(h, w, ht)
            override fun surfaceDestroyed(h: SurfaceHolder) = listener.onSurface(null, 0, 0)
        })
        frame.addView(sv, FrameLayout.LayoutParams(-1, -1))

        if (showFps) {
            fpsView = TextView(this).apply {
                setTextColor(Color.GREEN)
                setBackgroundColor(0x99000000.toInt())
                textSize = 11f
                setPadding(12, 6, 12, 6)
            }
            frame.addView(fpsView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                topMargin = 80; leftMargin = 24
            })
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }
        wm.addView(frame, lp)
        root = frame
    }

    /** Hide while the captured game isn't on screen, so we never cover the launcher. */
    fun setVisible(visible: Boolean) {
        root?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun updateFps(src: Float, out: Float) {
        fpsView?.text = "game %.0f fps → %.0f fps".format(src, out)
    }

    fun hideOverlay() {
        root?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) } }
        root = null
        fpsView = null
    }

    companion object {
        @Volatile var instance: OverlayService? = null
    }
}
