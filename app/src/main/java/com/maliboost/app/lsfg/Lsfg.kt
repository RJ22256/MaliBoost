package com.maliboost.app.lsfg

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Optional Lossless Scaling backend: user-supplied Lossless.dll → SPIR-V on device. */
object Lsfg {

    data class VulkanInfo(val device: String, val robustness2: Boolean, val ahb: Boolean)

    fun shaderDir(ctx: Context) = File(ctx.filesDir, "lsfg-shaders")

    /** The APK contains the LSFG native backend. */
    val available: Boolean get() = LsfgNative.loaded

    fun isImported(ctx: Context) = File(shaderDir(ctx), "256.spv").exists()

    val vulkan: VulkanInfo? by lazy {
        if (!available) return@lazy null
        val s = runCatching { LsfgNative.probe() }.getOrDefault("")
        val p = s.split("|")
        if (p.size < 3) null else VulkanInfo(p[0], p[1] == "1", p[2] == "1")
    }

    /** Imports a Lossless.dll picked by the user. Returns an error message, or null on success.
     *  The temporary DLL copy is always deleted; only translated SPIR-V is kept. */
    suspend fun import(ctx: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        if (!available) return@withContext "This build doesn't include the LSFG backend."
        val tmp = File(ctx.cacheDir, "Lossless.dll")
        val dir = shaderDir(ctx).apply { deleteRecursively(); mkdirs() }
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            } ?: return@withContext "Couldn't open that file."
            val err = LsfgNative.importDll(tmp.absolutePath, dir.absolutePath)
            if (err.isNotEmpty()) { dir.deleteRecursively(); err } else null
        } catch (t: Throwable) {
            dir.deleteRecursively()
            t.message ?: "Import failed"
        } finally {
            tmp.delete()
        }
    }

    fun remove(ctx: Context) { shaderDir(ctx).deleteRecursively() }
}
