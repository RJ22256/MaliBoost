package com.maliboost.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import java.io.File
import java.util.concurrent.Executors

/**
 * Optional system tweaks through [Shell] (Shizuku or root). None of this can
 * lift a cap that's coded into a game. It stops *Android* from limiting
 * things: the panel refresh rate, game-mode FPS throttling and (root only)
 * GPU clocks. Everything is restored when frame generation stops.
 */
object RootBoost {
    private const val TAG = "MaliBoostBoost"
    private val pool = Executors.newSingleThreadExecutor()
    /** Shell work never crashes the app; failures land in the error log. */
    private object io {
        fun execute(block: () -> Unit) = pool.execute {
            try { block() } catch (t: Throwable) {
                Log.e(TAG, "Boost failed", t)
                CrashLog.record(t, fatal = false, where = "system boosts (${Shell.mode.label})")
            }
        }
    }

    private var refreshApplied = false
    private var savedMin: String? = null
    private var savedPeak: String? = null
    private val savedGovernors = mutableMapOf<String, String>()
    private var mtkOppFixed = false
    private var unthrottledPkg: String? = null

    private fun anythingActive() = refreshApplied || savedGovernors.isNotEmpty() || mtkOppFixed || unthrottledPkg != null

    fun apply(ctx: Context, c: FgConfig, gamePkg: String?) {
        val maxHz = maxRefresh(ctx)
        io.execute {
            val wanted = c.rootMaxRefresh || c.rootGpuBoost || c.gameUnthrottle
            if (!wanted && !anythingActive()) return@execute
            if (!Shell.available && Shell.detect(trySu = wanted) == Shell.Mode.NONE) return@execute

            if (c.rootMaxRefresh && !refreshApplied) {
                savedMin = Shell.exec("settings get system min_refresh_rate").trim()
                savedPeak = Shell.exec("settings get system peak_refresh_rate").trim()
                Shell.exec("settings put system min_refresh_rate $maxHz; settings put system peak_refresh_rate $maxHz")
                refreshApplied = true
                Log.i(TAG, "Display locked to $maxHz Hz via ${Shell.mode}")
            } else if (!c.rootMaxRefresh) restoreRefresh()

            if (c.gameUnthrottle && gamePkg != null && unthrottledPkg != gamePkg) {
                restoreGame()
                // Clears Android Game Mode FPS/downscale interventions and asks
                // for the performance profile (games opt in to honour it).
                Shell.exec("cmd game reset $gamePkg; cmd game mode performance $gamePkg")
                unthrottledPkg = gamePkg
                Log.i(TAG, "Game mode interventions cleared for $gamePkg")
            } else if (!c.gameUnthrottle) restoreGame()

            if (c.rootGpuBoost && Shell.canTuneGpu && savedGovernors.isEmpty() && !mtkOppFixed) boostGpu()
            else if (!c.rootGpuBoost) restoreGpu()
        }
    }

    fun restore() = io.execute {
        if (!Shell.available) return@execute
        restoreRefresh()
        restoreGame()
        restoreGpu()
    }

    private fun boostGpu() {
        File("/sys/class/devfreq").listFiles()?.forEach { dir ->
            val name = dir.name.lowercase()
            if ("mali" in name || "gpu" in name || name.endsWith(".g3d")) {
                val gov = Shell.exec("cat ${dir.absolutePath}/governor").trim()
                if (gov.isNotEmpty() && " " !in gov) {
                    savedGovernors[dir.absolutePath] = gov
                    Shell.exec("echo performance > ${dir.absolutePath}/governor")
                }
            }
        }
        if (Shell.exec("[ -e /proc/gpufreqv2/fix_target_opp_index ] && echo y").trim() == "y") {
            Shell.exec("echo 0 > /proc/gpufreqv2/fix_target_opp_index")
            mtkOppFixed = true
        }
        Log.i(TAG, "GPU boost: ${savedGovernors.keys} mtk=$mtkOppFixed")
    }

    private fun restoreGpu() {
        savedGovernors.forEach { (path, gov) -> Shell.exec("echo $gov > $path/governor") }
        savedGovernors.clear()
        if (mtkOppFixed) { Shell.exec("echo -1 > /proc/gpufreqv2/fix_target_opp_index"); mtkOppFixed = false }
    }

    private fun restoreGame() {
        unthrottledPkg?.let { Shell.exec("cmd game mode standard $it") }
        unthrottledPkg = null
    }

    private fun restoreRefresh() {
        if (!refreshApplied) return
        fun restoreKey(key: String, v: String?) =
            if (v.isNullOrEmpty() || v == "null") Shell.exec("settings delete system $key")
            else Shell.exec("settings put system $key $v")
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
}
