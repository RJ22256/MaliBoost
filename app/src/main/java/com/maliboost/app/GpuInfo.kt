package com.maliboost.app

import android.opengl.EGL14
import android.opengl.GLES30

/** Identifies the GPU and picks frame-gen settings that suit its Mali generation. */
data class GpuInfo(
    val renderer: String,
    val version: String,
    val isMali: Boolean,
    val model: String,          // e.g. "G57", "G710", "T880"
    val architecture: String,   // Midgard / Bifrost / Valhall / 5th Gen
    val hasHalfFloatTargets: Boolean,
) {
    /** Tier 0 = weakest. Drives the "Auto" preset. */
    val tier: Int
        get() {
            if (!isMali) return 1
            val n = model.filter { it.isDigit() }.toIntOrNull() ?: 0
            return when (architecture) {
                "Midgard" -> 0
                "Bifrost" -> if (n >= 72) 1 else 0          // G71/72/76 vs G31/51/52
                "Valhall" -> when {
                    n in setOf(57, 68, 310, 510) -> 1         // mid-range Valhall
                    else -> 2                                 // G77, G78, G610, G710
                }
                else -> 3                                     // 5th gen (G615/G715/G720/G925…)
            }
        }

    fun autoPreset(): Preset = when (tier) {
        0 -> Preset.PERFORMANCE
        1 -> Preset.BALANCED
        2 -> Preset.QUALITY
        else -> Preset.ULTRA
    }

    companion object {
        fun query(): GpuInfo {
            val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            EGL14.eglInitialize(dpy, IntArray(2), 0, IntArray(2), 1)
            val cfg = com.maliboost.app.engine.EglCore.chooseConfig(dpy)
            val ctx = EGL14.eglCreateContext(
                dpy, cfg, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
            )
            val surf = EGL14.eglCreatePbufferSurface(
                dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
            )
            EGL14.eglMakeCurrent(dpy, surf, surf, ctx)
            val renderer = GLES30.glGetString(GLES30.GL_RENDERER) ?: "unknown"
            val version = GLES30.glGetString(GLES30.GL_VERSION) ?: "unknown"
            val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(dpy, surf)
            EGL14.eglDestroyContext(dpy, ctx)
            return parse(renderer, version, ext)
        }

        fun parse(renderer: String, version: String, ext: String): GpuInfo {
            val isMali = renderer.contains("Mali", true) || renderer.contains("Immortalis", true)
            val model = Regex("""([GT])(\d{2,3})""").find(renderer)?.value ?: "?"
            val n = model.drop(1).toIntOrNull() ?: 0
            val arch = when {
                !isMali -> "non-Mali"
                model.startsWith("T") -> "Midgard"
                n in setOf(31, 51, 52, 71, 72, 76) -> "Bifrost"
                n in setOf(57, 68, 77, 78, 310, 510, 610, 710) -> "Valhall"
                else -> "5th Gen"
            }
            val es32 = version.contains("OpenGL ES 3.2")
            val half = es32 || ext.contains("GL_EXT_color_buffer_half_float") ||
                ext.contains("GL_EXT_color_buffer_float")
            return GpuInfo(renderer, version, isMali, model, arch, half)
        }
    }
}

/**
 * captureScale: resolution we capture/interpolate at (overlay upscales).
 * finestLevel: finest pyramid level motion is estimated on
 *   (1 = 1/4 res, 2 = 1/8 res). Lower = sharper motion, more GPU.
 */
enum class Preset(val label: String, val captureScale: Float, val finestLevel: Int) {
    PERFORMANCE("Performance (older Mali)", 0.5f, 2),
    BALANCED("Balanced", 0.67f, 2),
    QUALITY("Quality", 0.75f, 1),
    ULTRA("Ultra (flagship Mali)", 1.0f, 1),
}
