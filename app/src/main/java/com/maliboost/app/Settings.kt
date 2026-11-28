package com.maliboost.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class Backend(val label: String) {
    MALIBOOST("MaliBoost"),
    LSFG("Lossless Scaling"),
}

enum class Latency(val label: String, val delayFactor: Double) {
    SMOOTH("Smooth", 1.0),
    BALANCED("Balanced", 0.85),
    LOW("Low latency", 0.65),
}

data class FgConfig(
    val enabled: Boolean = true,
    /** 2/3/4×, or 0 = fill the display refresh rate. */
    val multiplier: Int = 2,
    /** null = auto-detect from GPU. */
    val preset: Preset? = null,
    val backend: Backend = Backend.MALIBOOST,
    val flowScale: Float = 0.75f,
    val lsfgPerformance: Boolean = true,
    val latency: Latency = Latency.BALANCED,
    val showFps: Boolean = true,
    val showBubble: Boolean = true,
    /** Root: pin the display at its highest refresh rate while running. */
    val rootMaxRefresh: Boolean = false,
    /** Root: lock the Mali GPU at its top clock while running. */
    val rootGpuBoost: Boolean = false,
    /** Shizuku/root: clear Android Game Mode FPS throttling for the game. */
    val gameUnthrottle: Boolean = false,
) {
    fun effectivePreset(): Preset = preset ?: Gpu.info?.autoPreset() ?: Preset.BALANCED

    /** LSFG bakes its frame count into the context, so 0 (= fill) maps to 2×. */
    fun lsfgMultiplier(): Int = if (multiplier == 0) 2 else multiplier

    /** Anything in here needs the pipeline rebuilt; the rest is applied live. */
    fun pipelineKey(): List<Any> = listOf(
        effectivePreset(), backend,
        if (backend == Backend.LSFG) listOf(lsfgMultiplier(), flowScale, lsfgPerformance) else 0,
    )
}

object Settings {
    private const val PREFS = "maliboost"
    private val state = MutableStateFlow(FgConfig())
    val config: StateFlow<FgConfig> = state
    private var loaded = false

    fun init(ctx: Context) {
        if (loaded) return
        loaded = true
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        state.value = FgConfig(
            enabled = p.getBoolean("enabled", true),
            multiplier = p.getInt("multiplier", 2),
            preset = p.getString("preset", null)?.let { n -> Preset.entries.firstOrNull { it.name == n } },
            backend = Backend.entries.firstOrNull { it.name == p.getString("backend", null) } ?: Backend.MALIBOOST,
            flowScale = p.getFloat("flowScale", 0.75f),
            lsfgPerformance = p.getBoolean("lsfgPerformance", true),
            latency = Latency.entries.firstOrNull { it.name == p.getString("latency", null) } ?: Latency.BALANCED,
            showFps = p.getBoolean("showFps", true),
            showBubble = p.getBoolean("showBubble", true),
            rootMaxRefresh = p.getBoolean("rootMaxRefresh", false),
            rootGpuBoost = p.getBoolean("rootGpuBoost", false),
            gameUnthrottle = p.getBoolean("gameUnthrottle", false),
        )
    }

    fun update(ctx: Context, change: (FgConfig) -> FgConfig) {
        init(ctx)
        val c = change(state.value)
        state.value = c
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", c.enabled)
            .putInt("multiplier", c.multiplier)
            .putString("preset", c.preset?.name)
            .putString("backend", c.backend.name)
            .putFloat("flowScale", c.flowScale)
            .putBoolean("lsfgPerformance", c.lsfgPerformance)
            .putString("latency", c.latency.name)
            .putBoolean("showFps", c.showFps)
            .putBoolean("showBubble", c.showBubble)
            .putBoolean("rootMaxRefresh", c.rootMaxRefresh)
            .putBoolean("rootGpuBoost", c.rootGpuBoost)
            .putBoolean("gameUnthrottle", c.gameUnthrottle)
            .apply()
    }
}

/** Live status shared between the service, the in-game menu and the app UI. */
data class RunStatus(
    val running: Boolean = false,
    val srcFps: Float = 0f,
    val outFps: Float = 0f,
    val workMs: Float = 0f,
    val displayHz: Float = 0f,
    val backend: Backend = Backend.MALIBOOST,
    val capture: String = "",
    val error: String? = null,
)

object Status {
    val state = MutableStateFlow(RunStatus())
}

object Gpu {
    @Volatile var info: GpuInfo? = null
        private set

    fun ensure(): GpuInfo? {
        if (info == null) info = runCatching { GpuInfo.query() }.getOrNull()
        return info
    }
}
