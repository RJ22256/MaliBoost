package com.maliboost.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var gpuText: TextView
    private lateinit var statusText: TextView
    private lateinit var presetSpinner: Spinner
    private lateinit var fpsSpinner: Spinner
    private lateinit var showFps: CheckBox
    private var gpu: GpuInfo? = null

    private val fpsCaps = listOf(0 to "Display max", 60 to "60 fps", 90 to "90 fps", 120 to "120 fps")
    private val presetLabels = listOf("Auto (detect Mali)") + Preset.entries.map { it.label }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad) }

        col.addView(TextView(this).apply { text = "MaliBoost"; textSize = 26f; typeface = Typeface.DEFAULT_BOLD })
        gpuText = TextView(this).apply { text = "Detecting GPU…"; setPadding(0, pad / 2, 0, pad) }
        col.addView(gpuText)

        col.addView(label("Quality preset"))
        presetSpinner = Spinner(this).apply { adapter = makeAdapter(presetLabels) }
        col.addView(presetSpinner)

        col.addView(label("Output frame-rate cap"))
        fpsSpinner = Spinner(this).apply { adapter = makeAdapter(fpsCaps.map { it.second }) }
        col.addView(fpsSpinner)

        showFps = CheckBox(this).apply { text = "Show FPS counter"; isChecked = true }
        col.addView(showFps)

        col.addView(Button(this).apply {
            text = "1. Turn on overlay (Accessibility)"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        col.addView(Button(this).apply {
            text = "2. Start — then pick \"A single app\" and choose your game"
            setOnClickListener { requestCapture() }
        })
        col.addView(Button(this).apply {
            text = "Stop"
            setOnClickListener { startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP)) }
        })

        statusText = TextView(this).apply { setPadding(0, pad, 0, pad) }
        col.addView(statusText)

        col.addView(TextView(this).apply {
            textSize = 12f
            alpha = 0.7f
            text = "Tips\n" +
                "• Works best when the game runs at a steady 30–60 fps; cap the game itself so the GPU has headroom.\n" +
                "• Adds about one game frame of input lag, like any frame interpolation.\n" +
                "• Always choose \"A single app\" in the capture prompt — sharing the entire screen would capture the overlay itself.\n" +
                "• Games that block screen recording show up black."
        })

        presetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = refreshStatus()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        setContentView(ScrollView(this).apply { addView(col) })
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)

        thread {
            val info = runCatching { GpuInfo.query() }.getOrNull()
            runOnUiThread {
                gpu = info
                gpuText.text = if (info == null) "Couldn't query the GPU." else buildString {
                    append("${info.renderer}\n${info.version}\n")
                    append(if (info.isMali) "Mali ${info.architecture} — auto preset: ${info.autoPreset().label}"
                           else "Not a Mali GPU: it should still work, but the presets are tuned for Mali.")
                    if (!info.hasHalfFloatTargets) append("\n⚠ No half-float render targets: frame gen can't run on this GPU.")
                }
                refreshStatus()
            }
        }
    }

    override fun onResume() { super.onResume(); refreshStatus() }

    private fun selectedPreset(): Preset =
        if (presetSpinner.selectedItemPosition == 0) gpu?.autoPreset() ?: Preset.BALANCED
        else Preset.entries[presetSpinner.selectedItemPosition - 1]

    private fun refreshStatus() {
        if (!::statusText.isInitialized) return
        val overlayOn = OverlayService.instance != null
        statusText.text = "Overlay service: ${if (overlayOn) "on ✓" else "off — tap step 1"}\n" +
            "Frame gen: ${if (CaptureService.isRunning) "running" else "stopped"}\n" +
            "Preset in use: ${selectedPreset().label}"
    }

    private fun requestCapture() {
        if (OverlayService.instance == null) {
            statusText.text = "Turn on the overlay in Accessibility settings first (step 1)."
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice()), REQ_CAPTURE)
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE || resultCode != RESULT_OK || data == null) return
        val i = Intent(this, CaptureService::class.java)
            .setAction(CaptureService.ACTION_START)
            .putExtra(CaptureService.EXTRA_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_DATA, data)
            .putExtra(CaptureService.EXTRA_PRESET, selectedPreset().ordinal)
            .putExtra(CaptureService.EXTRA_MAX_FPS, fpsCaps[fpsSpinner.selectedItemPosition].first)
            .putExtra(CaptureService.EXTRA_SHOW_FPS, showFps.isChecked)
        startForegroundService(i)
    }

    private fun label(s: String) = TextView(this).apply { text = s; setPadding(0, 24, 0, 0); typeface = Typeface.DEFAULT_BOLD }
    private fun makeAdapter(items: List<String>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)

    companion object { private const val REQ_CAPTURE = 1 }
}
