package com.maliboost.app

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit

/**
 * Privileged shell: Shizuku (ADB-level, no root needed) or su.
 * Shizuku started with root runs as uid 0 and can do everything su can.
 */
object Shell {
    enum class Mode(val label: String) { NONE("None"), SHIZUKU("Shizuku"), SHIZUKU_ROOT("Shizuku (root)"), ROOT("Root") }

    @Volatile var mode: Mode = Mode.NONE
        private set

    /** Shell (uid 2000) can change system settings and game modes; sysfs GPU clocks need uid 0. */
    val canTuneGpu get() = mode == Mode.ROOT || mode == Mode.SHIZUKU_ROOT
    val available get() = mode != Mode.NONE

    fun shizukuRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun shizukuGranted(): Boolean =
        shizukuRunning() && runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    fun requestShizuku(requestCode: Int = 7) {
        if (shizukuRunning() && !shizukuGranted()) Shizuku.requestPermission(requestCode)
    }

    /** Prefers Shizuku when it's already granted (no prompt). [trySu] may show the su prompt. Blocking. */
    fun detect(trySu: Boolean): Mode {
        mode = when {
            shizukuGranted() -> if (runCatching { Shizuku.getUid() }.getOrDefault(2000) == 0) Mode.SHIZUKU_ROOT else Mode.SHIZUKU
            trySu && runCatching { su("id").contains("uid=0") }.getOrDefault(false) -> Mode.ROOT
            else -> Mode.NONE
        }
        return mode
    }

    fun exec(cmd: String): String = when (mode) {
        Mode.SHIZUKU, Mode.SHIZUKU_ROOT -> shizuku(cmd)
        Mode.ROOT -> su(cmd)
        Mode.NONE -> ""
    }

    private fun su(cmd: String): String = run(ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start())

    private fun shizuku(cmd: String): String {
        // Shizuku 13 keeps newProcess non-public; it's still the simplest way
        // to run a one-off shell command without a bound UserService.
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
        )
        m.isAccessible = true
        val p = m.invoke(null, arrayOf("sh", "-c", "$cmd 2>&1"), null, null) as Process
        return run(p)
    }

    private fun run(p: Process): String {
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroy()
        return out
    }
}
