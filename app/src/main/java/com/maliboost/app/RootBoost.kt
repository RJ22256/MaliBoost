package com.maliboost.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Optional root tweaks. Root can't lift a cap that's coded into a game.
 * What it can do is make sure the *system* never limits MaliBoost: keep the
 * panel at its top refresh rate, and keep the Mali GPU at full clock.
 * Everything is restored when frame generation stops.
 */
object RootBoost {
    private const val TAG = "MaliBoostRoot"
    private val io = Executors.newSingleThreadExecutor()

    @Volatile var hasRoot: Boolean? = null   // null = not checked yet
        private set

    private var refreshApplied = false
    private var savedMin: String? = null
    private var savedPeak: String? = null
    private val savedGovernors = mutableMapOf<String, String>()
    private var mtkOppFixed = false

    /** Blocking: asks su once (this is what triggers Magisk/KernelSU's prompt). */
    fun check(): Boolean {
        hasRoot?.let { return it }
        val ok = runCatching { sh("id").contains("uid=0") }.getOrDefault(false)
        hasRoot = ok
        return ok
    }

    fun apply(ctx: Context, c: FgConfig) {
        val maxHz = maxRefresh(ctx)
        io.execute {
            if (!(c.rootMaxRefresh || c.rootGpuBoost || refreshApplied || savedGovernors.isNotEmpty() || mtkOppFixed)) return@execute
            if (!check()) return@execute
            if (c.rootMaxRefresh && !refreshApplied) {
                savedMin = sh("settings get system min_refresh_rate").trim()
                savedPeak = sh("settings get system peak_refresh_rate").trim()
                sh("settings put system min_refresh_rate $maxHz; settings put system peak_refresh_rate $maxHz")
                refreshApplied = true
                Log.i(TAG, "Display locked to $maxHz Hz")
            } else if (!c.rootMaxRefresh && refreshApplied) restoreRefresh()

            if (c.rootGpuBoost && savedGovernors.isEmpty() && !mtkOppFixed) boostGpu()
            else if (!c.rootGpuBoost) restoreGpu()
        }
    }

    fun restore() = io.execute {
        if (hasRoot != true) return@execute
        restoreRefresh()
        restoreGpu()
    }

    private fun boostGpu() {
        // Generic devfreq node for Mali (Exynos, Tensor, many MediaTek kernels).
        File("/sys/class/devfreq").listFiles()?.forEach { dir ->
            val name = dir.name.lowercase()
            if ("mali" in name || "gpu" in name || name.endsWith(".g3d")) {
                val gov = sh("cat ${dir.absolutePath}/governor").trim()
                if (gov.isNotEmpty() && !gov.contains("No such")) {
                    savedGovernors[dir.absolutePath] = gov
                    sh("echo performance > ${dir.absolutePath}/governor")
                }
            }
        }
        // MediaTek gpufreq v2 (Dimensity): pin the top operating point.
        if (sh("[ -e /proc/gpufreqv2/fix_target_opp_index ] && echo y").trim() == "y") {
            sh("echo 0 > /proc/gpufreqv2/fix_target_opp_index")
            mtkOppFixed = true
        }
        Log.i(TAG, "GPU boost: ${savedGovernors.keys} mtk=$mtkOppFixed")
    }

    private fun restoreGpu() {
        savedGovernors.forEach { (path, gov) -> sh("echo $gov > $path/governor") }
        savedGovernors.clear()
        if (mtkOppFixed) { sh("echo -1 > /proc/gpufreqv2/fix_target_opp_index"); mtkOppFixed = false }
    }

    private fun restoreRefresh() {
        if (!refreshApplied) return
        fun restoreKey(key: String, v: String?) =
            if (v.isNullOrEmpty() || v == "null") sh("settings delete system $key") else sh("settings put system $key $v")
        restoreKey("min_refresh_rate", savedMin)
        restoreKey("peak_refresh_rate", savedPeak)
        refreshApplied = false
    }

    fun maxRefresh(ctx: Context): Int {
        val d = ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return 60
        val cur = d.mode
        return d.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .maxOfOrNull { it.refreshRate }?.toInt() ?: 60
    }

    private fun sh(cmd: String): String {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroy()
        return out
    }
}
