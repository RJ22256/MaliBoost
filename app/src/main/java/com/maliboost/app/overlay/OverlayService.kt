package com.maliboost.app.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.maliboost.app.Backend
import com.maliboost.app.CaptureService
import com.maliboost.app.FgConfig
import com.maliboost.app.Latency
import com.maliboost.app.Preset
import com.maliboost.app.R
import com.maliboost.app.RootBoost
import com.maliboost.app.Shell
import com.maliboost.app.RunStatus
import com.maliboost.app.Settings
import com.maliboost.app.lsfg.Lsfg
import com.maliboost.app.overlay.Ui.dp
import com.maliboost.app.overlay.Ui.label
import com.maliboost.app.overlay.Ui.pillButton
import com.maliboost.app.overlay.Ui.sectionTitle
import com.maliboost.app.overlay.Ui.segmented
import com.maliboost.app.overlay.Ui.toggleRow
import kotlin.math.abs
import kotlin.math.min

/**
 * Owns every window MaliBoost draws over games:
 *  - the output window (opaque, touch-through) showing real + generated frames
 *  - the floating bubble and the in-game settings panel
 *
 * It's an accessibility service only because accessibility overlays are
 * "trusted": touches pass through an opaque one to the game below (Android
 * 12+ blocks that for normal overlays). It never reads screen content.
 */
class OverlayService : AccessibilityService() {

    fun interface SurfaceListener {
        fun onSurface(holder: SurfaceHolder?, w: Int, h: Int)
    }

    private val wm by lazy { getSystemService(WindowManager::class.java) }

    private var output: FrameLayout? = null
    private var surfaceView: SurfaceView? = null
    private var fpsChip: TextView? = null
    private var bubble: View? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var panel: View? = null
    private var panelFps: TextView? = null
    private var contentW = 0
    private var contentH = 0
    private var outputWanted = false
    private var contentVisible = true

    override fun onServiceConnected() { instance = this }
    /** Foreground app while frame gen runs (used by the game-mode tweak). */
    @Volatile var gamePackage: String? = null
        private set

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg == "com.android.systemui" || pkg.contains("launcher")) return
        if (pkg != gamePackage) {
            gamePackage = pkg
            if (CaptureService.isRunning) RootBoost.apply(this, Settings.config.value, pkg)
        }
    }
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        hideAll()
        instance = null
        return super.onUnbind(intent)
    }

    // ------------------------------------------------------------ output window

    /** [bufW]×[bufH] is the capture size; the hardware scaler stretches it to the
     *  screen for free, so we never render at full panel resolution. */
    fun showOutput(bufW: Int, bufH: Int, listener: SurfaceListener) {
        removeOutput()
        contentW = bufW; contentH = bufH
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val sv = SurfaceView(this)
        sv.holder.setFixedSize(bufW, bufH)
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
                // Vote for the panel's top refresh rate. Without this, Android
                // may drop the screen to the game's 30 Hz and leave no vsyncs
                // for the generated frames.
                runCatching {
                    h.surface.setFrameRate(
                        RootBoost.maxRefresh(this@OverlayService).toFloat(),
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                        Surface.CHANGE_FRAME_RATE_ALWAYS,
                    )
                }
                listener.onSurface(h, w, ht)
            }
            override fun surfaceDestroyed(h: SurfaceHolder) = listener.onSurface(null, 0, 0)
        })
        frame.addView(sv, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitSurface() }

        fpsChip = label("", 11f, Ui.ACCENT, bold = true).apply {
            background = Ui.rounded(0xB30B1020.toInt(), dp(8).toFloat())
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = if (Settings.config.value.showFps) View.VISIBLE else View.GONE
        }
        frame.addView(fpsChip, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            topMargin = dp(10); leftMargin = dp(10)
        })

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT   // SurfaceView needs a translucent host to punch through
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            topRefreshModeId()?.let { preferredDisplayModeId = it }
        }
        wm.addView(frame, lp)
        output = frame
        surfaceView = sv
        outputWanted = true
        applyOutputVisibility()
        // keep bubble/panel above the output window
        bubble?.let { b -> bubbleLp?.let { wm.removeView(b); wm.addView(b, it) } }
    }

    private fun topRefreshModeId(): Int? {
        val d = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val cur = d.mode
        return d.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .maxByOrNull { it.refreshRate }?.modeId
    }

    private fun fitSurface() {
        val f = output ?: return
        val sv = surfaceView ?: return
        if (contentW == 0 || f.width == 0) return
        val s = min(f.width.toFloat() / contentW, f.height.toFloat() / contentH)
        val w = (contentW * s).toInt(); val h = (contentH * s).toInt()
        val lp = sv.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.height != h) {
            lp.width = w; lp.height = h
            sv.layoutParams = lp
        }
    }

    /** Hidden while the game isn't on screen or frame gen is toggled off. */
    fun setContentVisible(visible: Boolean) { contentVisible = visible; applyOutputVisibility() }

    fun applyOutputVisibility() {
        output?.visibility =
            if (outputWanted && contentVisible && Settings.config.value.enabled) View.VISIBLE else View.GONE
        bubble?.visibility = if (contentVisible || panel != null) View.VISIBLE else View.GONE
    }

    fun removeOutputWindow() = removeOutput()

    private fun removeOutput() {
        output?.let { runCatching { wm.removeView(it) } }
        output = null; surfaceView = null; fpsChip = null
        outputWanted = false
    }

    fun updateStatus(s: RunStatus) {
        val text = if (s.running) "%s  %.0f → %.0f fps · %.0f Hz".format(s.backend.label, s.srcFps, s.outFps, s.displayHz) else ""
        fpsChip?.text = text
        fpsChip?.visibility = if (Settings.config.value.showFps && s.running) View.VISIBLE else View.GONE
        panelFps?.text = if (s.running)
            "Game %.0f fps  →  %.0f fps   ·   %.1f ms".format(s.srcFps, s.outFps, s.workMs)
        else "Not running"
    }

    // ------------------------------------------------------------ bubble

    fun showBubble(show: Boolean) {
        if (!show) {
            bubble?.let { runCatching { wm.removeView(it) } }
            bubble = null
            return
        }
        if (bubble != null) return
        val size = dp(48)
        val v = ImageView(this).apply {
            setImageResource(R.drawable.ic_bolt)
            background = Ui.rounded(0xE60B1020.toInt(), size / 2f, Ui.ACCENT, dp(2))
            setPadding(dp(11), dp(11), dp(11), dp(11))
            elevation = dp(6).toFloat()
            alpha = 0.9f
            contentDescription = "MaliBoost menu"
        }
        val lp = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8); y = resources.displayMetrics.heightPixels / 3
        }
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var dragging = false
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; dragging = false
                    v.alpha = 1f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (dragging || abs(dx) > slop || abs(dy) > slop) {
                        dragging = true
                        lp.x = (startX + dx).toInt(); lp.y = (startY + dy).toInt()
                        wm.updateViewLayout(v, lp)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 0.9f
                    if (dragging) {   // snap to the nearest edge
                        val w = resources.displayMetrics.widthPixels
                        lp.x = if (lp.x + size / 2 < w / 2) dp(8) else w - size - dp(8)
                        wm.updateViewLayout(v, lp)
                    } else togglePanel()
                }
            }
            true
        }
        wm.addView(v, lp)
        bubble = v
        bubbleLp = lp
        applyOutputVisibility()
    }

    // ------------------------------------------------------------ in-game panel

    private fun togglePanel() { if (panel == null) openPanel() else closePanel() }

    fun closePanel() {
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null; panelFps = null
    }

    private fun openPanel() {
        closePanel()
        val content = buildPanel(Settings.config.value)
        val scroll = ScrollView(this).apply {
            addView(content)
            background = Ui.rounded(Ui.BG, dp(24).toFloat(), Ui.STROKE, dp(1))
            elevation = dp(12).toFloat()
            isVerticalScrollBarEnabled = false
        }
        val dm = resources.displayMetrics
        val landscape = dm.widthPixels > dm.heightPixels
        val lp = WindowManager.LayoutParams(
            min(dp(380), dm.widthPixels - dp(24)),
            if (landscape) dm.heightPixels - dp(32) else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            windowAnimations = android.R.style.Animation_Dialog
        }
        scroll.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) { closePanel(); true } else false
        }
        wm.addView(scroll, lp)
        panel = scroll
        updateStatus(com.maliboost.app.Status.state.value)
    }

    /** Rebuilds the panel in place after a setting changes. */
    private fun refreshPanel() {
        val p = panel as? ScrollView ?: return
        val y = p.scrollY
        p.removeAllViews()
        p.addView(buildPanel(Settings.config.value))
        p.post { p.scrollTo(0, y) }
        updateStatus(com.maliboost.app.Status.state.value)
    }

    private fun set(change: (FgConfig) -> FgConfig) {
        Settings.update(this, change)
        applyOutputVisibility()
        refreshPanel()
    }

    private fun buildPanel(c: FgConfig): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }

        // header
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_bolt)
            background = Ui.gradient(dp(10).toFloat())
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setColorFilter(Color.BLACK)
        }, LinearLayout.LayoutParams(dp(32), dp(32)))
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        titles.addView(label("MaliBoost", 18f, Ui.TEXT, bold = true))
        panelFps = label("", 12f, Ui.ACCENT)
        titles.addView(panelFps)
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(label("✕", 18f, Ui.MUTED).apply {
            setPadding(dp(10), dp(4), dp(4), dp(4))
            setOnClickListener { closePanel() }
        })
        col.addView(header)

        col.addView(toggleRow("Frame generation", if (c.enabled) "On" else "Off — game shown directly", c.enabled) { on ->
            set { it.copy(enabled = on) }
        })

        col.addView(sectionTitle("Multiplier"))
        val mults = listOf(2, 3, 4, 0)
        col.addView(segmented(listOf("2×", "3×", "4×", "Max"), mults.indexOf(c.multiplier).coerceAtLeast(0)) { i ->
            set { it.copy(multiplier = mults[i]) }
        })

        col.addView(sectionTitle("Engine"))
        val lsfgReady = Lsfg.available && Lsfg.isImported(this)
        col.addView(segmented(
            listOf("MaliBoost", "Lossless"), c.backend.ordinal, listOf(true, lsfgReady)
        ) { i -> set { it.copy(backend = Backend.entries[i]) } })
        if (!lsfgReady) col.addView(label(
            if (!Lsfg.available) "Lossless Scaling engine isn't included in this build."
            else "Import Lossless.dll in the MaliBoost app to unlock.", 11f, Ui.MUTED
        ).apply { setPadding(dp(4), dp(6), 0, 0) })

        col.addView(sectionTitle("Quality"))
        val presets = listOf<Preset?>(null) + Preset.entries
        col.addView(segmented(listOf("Auto", "Perf", "Bal", "High", "Ultra"), presets.indexOf(c.preset)) { i ->
            set { it.copy(preset = presets[i]) }
        })

        if (c.backend == Backend.LSFG) {
            col.addView(sectionTitle("Flow scale"))
            val scales = listOf(0.25f, 0.5f, 0.75f, 1f)
            col.addView(segmented(listOf("25%", "50%", "75%", "100%"), scales.indexOf(c.flowScale).coerceAtLeast(0)) { i ->
                set { it.copy(flowScale = scales[i]) }
            })
            col.addView(toggleRow("Performance mode", "Lighter LSFG model", c.lsfgPerformance) { on ->
                set { it.copy(lsfgPerformance = on) }
            })
        }

        col.addView(sectionTitle("Latency"))
        col.addView(segmented(Latency.entries.map { it.label.substringBefore(" ") }, c.latency.ordinal) { i ->
            set { it.copy(latency = Latency.entries[i]) }
        })

        col.addView(sectionTitle("Display"))
        col.addView(toggleRow("FPS counter", null, c.showFps) { on -> set { it.copy(showFps = on) } })

        if (Shell.available) {
            col.addView(sectionTitle("Boosts · ${Shell.mode.label}"))
            col.addView(toggleRow("Lock max refresh rate", "Keep the screen at ${RootBoost.maxRefresh(this)} Hz", c.rootMaxRefresh) { on ->
                set { it.copy(rootMaxRefresh = on) }
            })
            col.addView(toggleRow("Remove Android FPS throttling", gamePackage ?: "Game Mode limits for this game", c.gameUnthrottle) { on ->
                set { it.copy(gameUnthrottle = on) }
            })
            if (Shell.canTuneGpu) col.addView(toggleRow("GPU max clock", "More headroom, more heat", c.rootGpuBoost) { on ->
                set { it.copy(rootGpuBoost = on) }
            })
        }

        val buttons = LinearLayout(this).apply { setPadding(0, dp(16), 0, 0) }
        buttons.addView(pillButton("Hide menu", false) { closePanel() }, LinearLayout.LayoutParams(0, -2, 1f))
        buttons.addView(View(this), LinearLayout.LayoutParams(dp(10), 1))
        buttons.addView(pillButton("Stop", true) {
            closePanel()
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        col.addView(buttons)
        return col
    }

    fun hideAll() {
        closePanel()
        showBubble(false)
        removeOutput()
    }

    companion object {
        @Volatile var instance: OverlayService? = null
    }
}
