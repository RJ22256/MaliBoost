package com.maliboost.app.engine

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import com.maliboost.app.Backend
import com.maliboost.app.Latency
import com.maliboost.app.Preset
import com.maliboost.app.lsfg.LsfgNative
import com.maliboost.app.CrashLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Three threads, three EGL contexts in one share group:
 *
 *   capture   latches each captured frame and copies it into a slot (~1 ms).
 *             It never waits on anything, so SurfaceFlinger is never held
 *             up feeding us. (v0.1 did everything on one thread; a blocked
 *             eglSwapBuffers there stalled the capture and halved game fps.)
 *   worker    builds motion data for the new frame: our own luma pyramid +
 *             block matching, or Lossless Scaling's LSFG via Vulkan.
 *   presenter wakes on vsync, picks the moment to show, and draws a real
 *             or generated frame into the overlay.
 *
 * GPU ordering between threads uses GL fence syncs (server-side waits only).
 */
class FrameGenEngine(
    val capW: Int,
    val capH: Int,
    private val preset: Preset,
    val backend: Backend,
    private val lsfgMultiplier: Int,
    private val lsfgFlowScale: Float,
    private val lsfgPerformance: Boolean,
    private val lsfgShaderDir: String,
    refreshHz: Float,
    private val listener: Listener,
) : SurfaceTexture.OnFrameAvailableListener, Choreographer.FrameCallback {

    interface Listener {
        fun onStats(srcFps: Float, outFps: Float, workMs: Float, displayHz: Float)
        fun onError(message: String)
    }

    // ---- live-tunable (read on the presenter thread)
    @Volatile var multiplier = 2
    @Volatile var latency = Latency.BALANCED
    @Volatile var active = true

    // Measured from Choreographer, not assumed: the system can switch the
    // panel between 30/60/90/120 Hz while a game runs.
    private var vsyncNs = (1e9 / refreshHz.coerceIn(30f, 165f)).toLong()
    private var lastVsync = 0L

    private val captureT = HandlerThread("MB-capture", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val workerT = HandlerThread("MB-worker", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val presentT = HandlerThread("MB-present", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val capture = Handler(captureT.looper)
    private val worker = Handler(workerT.looper)
    private val present = Handler(presentT.looper)

    private lateinit var eglCapture: EglCore
    private lateinit var eglWorker: EglCore
    private lateinit var eglPresent: EglCore

    // ---- capture-thread state
    private var oesTex = 0
    private lateinit var surfaceTexture: SurfaceTexture
    private lateinit var inputSurface: Surface
    private val texMatrix = FloatArray(16)
    private lateinit var pCopy: Gl.Program
    private var nextSeq = 0L
    private var lastArrival = 0L

    // ---- worker-thread state
    private lateinit var pLuma: Gl.Program
    private lateinit var pDown: Gl.Program
    private lateinit var pMotion: Gl.Program
    private lateinit var pSmooth: Gl.Program
    private lateinit var pBlitW: Gl.Program
    private val scratch = arrayOfNulls<Gl.Target>(4)
    private var lsfgIn: Array<Gl.Target> = emptyArray()
    private var lsfgOut: Array<Gl.Target> = emptyArray()
    private var lsfgFrames = 0L
    @Volatile private var lsfgFailed = false

    // ---- presenter-thread state
    private lateinit var pInterp: Gl.Program
    private lateinit var pBlit: Gl.Program
    private var winW = 0
    private var winH = 0
    private var lastOutNs = 0L
    private var lastKey = ""
    private var statsT0 = 0L
    @Volatile private var running = false

    // ---- shared
    @Volatile private var intervalNs = 33_333_333.0
    @Volatile private var workNs = 0.0
    private val srcCount = AtomicInteger()
    private var outCount = 0

    private class Slot {
        lateinit var color: Gl.Target
        var luma: Array<Gl.Target> = emptyArray()
        var motion: Gl.Target? = null
        var gen: Array<Gl.Target> = emptyArray()
        var seq = -1L
        var ts = 0L
        var state = FREE
        var copyFence = 0L
        var readyFence = 0L
        var hasPair = false
    }

    private val slots = Array(SLOTS) { Slot() }

    // =====================================================================
    // lifecycle

    /** Builds the pipeline; returns the Surface the VirtualDisplay renders into. */
    fun start(): Surface {
        runSync(capture) {
            eglCapture = EglCore()
            val t = IntArray(1)
            GLES30.glGenTextures(1, t, 0)
            oesTex = t[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            pCopy = Gl.Program(Shaders.VS, Shaders.COPY_OES)
            for (s in slots) s.color = Gl.Target(capW, capH, GLES30.GL_RGBA8)
            GLES30.glFinish()
        }
        runSync(worker) {
            eglWorker = EglCore(eglCapture)
            pBlitW = Gl.Program(Shaders.VS, Shaders.BLIT)
            if (backend == Backend.LSFG) initLsfg() else initMaliBoost()
            GLES30.glFinish()
        }
        runSync(present) {
            eglPresent = EglCore(eglCapture)
            pInterp = Gl.Program(Shaders.VS, Shaders.INTERP)
            pBlit = Gl.Program(Shaders.VS, Shaders.BLIT)
            GLES30.glDisable(GLES30.GL_DITHER)
            running = true
            statsT0 = System.nanoTime()
            Choreographer.getInstance().postFrameCallback(this)
        }
        runSync(capture) {
            surfaceTexture = SurfaceTexture(oesTex).apply {
                setDefaultBufferSize(capW, capH)
                setOnFrameAvailableListener(this@FrameGenEngine, capture)
            }
            inputSurface = Surface(surfaceTexture)
        }
        return inputSurface
    }

    /**
     * Attach/detach the overlay surface. Waits (briefly) for the presenter, so
     * that when SurfaceView's surfaceDestroyed returns we are no longer
     * drawing into it. Never waits longer than 500 ms.
     */
    fun setOutput(surface: Surface?, w: Int, h: Int) {
        runSync(present, 500) {
            if (!this::eglPresent.isInitialized || !running) return@runSync
            eglPresent.setWindow(if (surface != null && surface.isValid) surface else null)
            winW = w; winH = h
            lastKey = ""
        }
    }

    /** Tear everything down. Call off the main thread; every step is time-boxed. */
    fun release() {
        running = false
        runCatching {
            runSync(capture) {
                runCatching { surfaceTexture.setOnFrameAvailableListener(null); surfaceTexture.release(); inputSurface.release() }
            }
        }
        runCatching {
            runSync(present) {
                Choreographer.getInstance().removeFrameCallback(this)
                if (this::eglPresent.isInitialized) eglPresent.release()
            }
        }
        runCatching {
            runSync(worker, 5000) {
                if (backend == Backend.LSFG) runCatching { LsfgNative.destroy() }
                lsfgIn.forEach { it.release() }
                lsfgOut.forEach { it.release() }
                scratch.forEach { it?.release() }
                for (s in slots) { s.luma.forEach { it.release() }; s.motion?.release(); s.gen.forEach { it.release() } }
                if (this::eglWorker.isInitialized) eglWorker.release()
            }
        }
        runCatching {
            runSync(capture) {
                for (s in slots) {
                    runCatching { s.color.release() }
                    if (s.copyFence != 0L) GLES30.glDeleteSync(s.copyFence)
                    if (s.readyFence != 0L) GLES30.glDeleteSync(s.readyFence)
                }
                if (this::eglCapture.isInitialized) eglCapture.release()
            }
        }
        captureT.quitSafely(); workerT.quitSafely(); presentT.quitSafely()
    }

    private fun runSync(h: Handler, timeoutMs: Long = 3000, block: () -> Unit) {
        val latch = CountDownLatch(1)
        var err: Throwable? = null
        if (!h.post { try { block() } catch (t: Throwable) { err = t } finally { latch.countDown() } }) return
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "Pipeline thread ${h.looper.thread.name} didn't answer in $timeoutMs ms")
            return
        }
        err?.let { throw it }
    }

    /** Errors on pipeline threads are logged and reported, never fatal. */
    private inline fun guard(where: String, block: () -> Unit) {
        try { block() } catch (t: Throwable) {
            Log.e(TAG, "Error in $where", t)
            if (!reportedError) {
                reportedError = true
                CrashLog.record(t, fatal = false, where = where)
                listener.onError("$where: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }
    @Volatile private var reportedError = false

    // =====================================================================
    // capture thread

    override fun onFrameAvailable(st: SurfaceTexture) = guard("capture") { onFrame() }

    private fun onFrame() {
        if (!running) return
        surfaceTexture.updateTexImage()         // always latch: frees the buffer for SurfaceFlinger
        if (!active) return
        surfaceTexture.getTransformMatrix(texMatrix)
        val now = System.nanoTime()
        val stTs = surfaceTexture.timestamp
        val ts = if (abs(stTs - now) < 50_000_000L) stTs else now

        val seq = nextSeq
        val s = slots[(seq % SLOTS).toInt()]
        synchronized(s) {
            if (s.state == COPIED || s.state == PROCESSING) return   // worker behind: drop
            s.state = WRITING
            if (s.copyFence != 0L) { GLES30.glDeleteSync(s.copyFence); s.copyFence = 0L }
            if (s.readyFence != 0L) { GLES30.glDeleteSync(s.readyFence); s.readyFence = 0L }
        }

        s.color.bind()
        pCopy.use()
        Gl.bindTex(0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        pCopy.i("uSrc", 0)
        pCopy.m4("uTexMatrix", texMatrix)
        Gl.drawFullscreen()
        val fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        GLES30.glFlush()

        synchronized(s) {
            s.copyFence = fence
            s.seq = seq
            s.ts = ts
            s.state = COPIED
        }
        nextSeq++
        if (lastArrival != 0L) {
            val d = (ts - lastArrival).toDouble()
            if (d in 3e6..250e6) intervalNs = intervalNs * 0.9 + d * 0.1
        }
        lastArrival = ts
        srcCount.incrementAndGet()
        worker.post { guard("worker") { process(s, seq) } }
    }

    // =====================================================================
    // worker thread

    private fun initMaliBoost() {
        pLuma = Gl.Program(Shaders.VS, Shaders.LUMA)
        pDown = Gl.Program(Shaders.VS, Shaders.DOWN)
        pMotion = Gl.Program(Shaders.VS, Shaders.MOTION)
        pSmooth = Gl.Program(Shaders.VS, Shaders.SMOOTH)
        val fin = preset.finestLevel
        for (s in slots) {
            s.luma = Array(4) { Gl.Target(lvl(capW, it), lvl(capH, it), GLES30.GL_R8) }
            s.motion = Gl.Target(lvl(capW, fin), lvl(capH, fin), GLES30.GL_RGBA16F)
        }
        for (l in fin..3) scratch[l] = Gl.Target(lvl(capW, l), lvl(capH, l), GLES30.GL_RGBA16F)
    }

    private fun initLsfg() {
        val outputs = (lsfgMultiplier - 1).coerceIn(1, 3)
        LsfgNative.init(lsfgShaderDir, lsfgFlowScale, outputs, lsfgPerformance)
        val tex = LsfgNative.createContext(capW, capH, outputs)
        lsfgIn = Array(2) { Gl.Target.wrap(capW, capH, tex[it]) }
        lsfgOut = Array(outputs) { Gl.Target.wrap(capW, capH, tex[2 + it]) }
        for (s in slots) s.gen = Array(outputs) { Gl.Target(capW, capH, GLES30.GL_RGBA8) }
        Log.i(TAG, "LSFG ready: ${capW}x$capH, $outputs generated frame(s)")
    }

    private fun lvl(base: Int, level: Int) = max(1, base shr (level + 1))

    private fun process(s: Slot, seq: Long) {
        if (!running) return
        synchronized(s) {
            if (s.seq != seq || s.state != COPIED) return
            s.state = PROCESSING
            GLES30.glWaitSync(s.copyFence, 0, GLES30.GL_TIMEOUT_IGNORED)
        }
        val t0 = SystemClock.elapsedRealtimeNanos()
        val prev = slots[((seq - 1 + SLOTS) % SLOTS).toInt()]
        val pairOk = prev.seq == seq - 1 && prev.state == READY && s.ts - prev.ts < 250_000_000L

        var hasPair = false
        try {
            hasPair = if (backend == Backend.LSFG) processLsfg(s, pairOk) else processMaliBoost(prev, s, pairOk)
        } catch (t: Throwable) {
            if (!lsfgFailed) {
                lsfgFailed = true
                listener.onError(t.message ?: t.toString())
            }
        }
        val fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        GLES30.glFlush()
        synchronized(s) {
            if (s.readyFence != 0L) GLES30.glDeleteSync(s.readyFence)
            s.readyFence = fence
            s.hasPair = hasPair
            s.state = READY
        }
        workNs = workNs * 0.9 + (SystemClock.elapsedRealtimeNanos() - t0) * 0.1
    }

    private fun processMaliBoost(prev: Slot, s: Slot, pairOk: Boolean): Boolean {
        // luma pyramid of the new frame
        s.luma[0].bind()
        pLuma.use()
        Gl.bindTex(0, GLES30.GL_TEXTURE_2D, s.color.tex)
        pLuma.i("uSrc", 0)
        Gl.drawFullscreen()
        pDown.use()
        pDown.i("uSrc", 0)
        for (l in 1..3) {
            s.luma[l].bind()
            Gl.bindTex(0, GLES30.GL_TEXTURE_2D, s.luma[l - 1].tex)
            Gl.drawFullscreen()
        }
        if (!pairOk) return false

        // coarse → fine symmetric block matching
        pMotion.use()
        pMotion.i("uPrev", 0); pMotion.i("uCurr", 1); pMotion.i("uPrior", 2)
        val fin = preset.finestLevel
        for (l in 3 downTo fin) {
            val out = scratch[l]!!
            out.bind()
            Gl.bindTex(0, GLES30.GL_TEXTURE_2D, prev.luma[l].tex)
            Gl.bindTex(1, GLES30.GL_TEXTURE_2D, s.luma[l].tex)
            Gl.bindTex(2, GLES30.GL_TEXTURE_2D, if (l < 3) scratch[l + 1]!!.tex else s.motion!!.tex)
            pMotion.i("uHasPrior", if (l < 3) 1 else 0)
            pMotion.f2("uTexel", 1f / out.w, 1f / out.h)
            pMotion.i("uRadius", when (l) { 3 -> 4; 2 -> 2; else -> 1 })
            Gl.drawFullscreen()
        }
        val m = s.motion!!
        m.bind()
        pSmooth.use()
        Gl.bindTex(0, GLES30.GL_TEXTURE_2D, scratch[fin]!!.tex)
        pSmooth.i("uSrc", 0)
        pSmooth.f2("uTexel", 1f / m.w, 1f / m.h)
        Gl.drawFullscreen()
        return true
    }

    private fun processLsfg(s: Slot, pairOk: Boolean): Boolean {
        if (lsfgFailed) return false
        // LSFG alternates its two inputs: frame N lives in input N % 2.
        blit(s.color.tex, lsfgIn[(lsfgFrames % 2).toInt()])
        GLES30.glFinish()
        LsfgNative.present()            // blocks until LSFG's Vulkan device is idle
        lsfgFrames++
        if (!pairOk || lsfgFrames < 2) return false
        for (i in lsfgOut.indices) blit(lsfgOut[i].tex, s.gen[i])
        return true
    }

    private fun blit(srcTex: Int, dst: Gl.Target) {
        dst.bind()
        pBlitW.use()
        Gl.bindTex(0, GLES30.GL_TEXTURE_2D, srcTex)
        pBlitW.i("uSrc", 0)
        Gl.drawFullscreen()
    }

    // =====================================================================
    // presenter thread

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        Choreographer.getInstance().postFrameCallback(this)
        guard("presenter") { presentFrame(frameTimeNanos) }
    }

    private fun presentFrame(frameTimeNanos: Long) {
        if (lastVsync != 0L) {
            val d = frameTimeNanos - lastVsync
            if (d in 4_000_000L..40_000_000L) vsyncNs = (vsyncNs * 0.9 + d * 0.1).toLong()
        }
        lastVsync = frameTimeNanos
        reportStats(frameTimeNanos)
        if (eglPresent.window == android.opengl.EGL14.EGL_NO_SURFACE || !active) return

        // output pacing: game fps × multiplier, snapped to vsync, capped at refresh
        val mult = multiplier
        val src = intervalNs
        val outInterval = if (mult <= 0) vsyncNs.toDouble() else max(vsyncNs.toDouble(), src / mult)
        if (frameTimeNanos - lastOutNs < outInterval - vsyncNs * 0.5) return

        // Show a moment slightly in the past so the next real frame has
        // (normally) already arrived — that's what makes interpolation possible.
        val delay = src * latency.delayFactor + workNs + 1.5e6
        val tau = frameTimeNanos - delay.toLong()

        val ready = ArrayList<Slot>(SLOTS)
        for (s in slots) synchronized(s) { if (s.state == READY) ready.add(s) }
        if (ready.isEmpty()) return
        ready.sortBy { it.seq }

        var real: Slot? = null
        var a: Slot? = null
        var b: Slot? = null
        var t = 0f
        when {
            tau >= ready.last().ts -> real = ready.last()
            tau < ready.first().ts -> real = ready.first()
            else -> for (i in 0 until ready.size - 1) {
                val sa = ready[i]; val sb = ready[i + 1]
                if (tau >= sa.ts && tau < sb.ts) {
                    val gap = (sb.ts - sa.ts).toDouble()
                    if (sb.seq != sa.seq + 1 || !sb.hasPair || gap > src * 3) real = sa
                    else {
                        t = ((tau - sa.ts) / gap).toFloat()
                        if (t < 0.04f) real = sa else if (t > 0.96f) real = sb else { a = sa; b = sb }
                    }
                    break
                }
            }
        }
        if (real == null && b == null) real = ready.last()

        // LSFG only has fixed in-between frames: snap t to the nearest one.
        var genIdx = -1
        if (b != null && backend == Backend.LSFG) {
            val k = b.gen.size
            val idx = (t * (k + 1)).roundToInt()
            when (idx) {
                0 -> { real = a; b = null }
                k + 1 -> { real = b; b = null }
                else -> genIdx = idx - 1
            }
        }

        val key = if (b == null) "r${real!!.seq}" else "i${b.seq}:${if (genIdx >= 0) genIdx else (t * 64).toInt()}"
        if (key == lastKey) return
        lastKey = key

        Gl.bindWindow(winW, winH)
        if (b == null) {
            val r = real!!
            if (!waitReady(r)) return
            pBlit.use()
            Gl.bindTex(0, GLES30.GL_TEXTURE_2D, r.color.tex)
            pBlit.i("uSrc", 0)
        } else if (genIdx >= 0) {
            if (!waitReady(b)) return
            pBlit.use()
            Gl.bindTex(0, GLES30.GL_TEXTURE_2D, b.gen[genIdx].tex)
            pBlit.i("uSrc", 0)
        } else {
            if (!waitReady(a!!) || !waitReady(b)) return
            pInterp.use()
            Gl.bindTex(0, GLES30.GL_TEXTURE_2D, a.color.tex)
            Gl.bindTex(1, GLES30.GL_TEXTURE_2D, b.color.tex)
            Gl.bindTex(2, GLES30.GL_TEXTURE_2D, b.motion!!.tex)
            pInterp.i("uPrevC", 0); pInterp.i("uCurrC", 1); pInterp.i("uMotion", 2)
            pInterp.f("uT", t)
        }
        Gl.drawFullscreen()
        eglPresent.swap()
        lastOutNs = frameTimeNanos
        outCount++
    }

    private fun waitReady(s: Slot): Boolean = synchronized(s) {
        if (s.state != READY) return false
        GLES30.glWaitSync(s.readyFence, 0, GLES30.GL_TIMEOUT_IGNORED)
        true
    }

    private fun reportStats(now: Long) {
        val dt = now - statsT0
        if (dt < 1_000_000_000L) return
        val src = srcCount.getAndSet(0) * 1e9f / dt
        val out = outCount * 1e9f / dt
        outCount = 0
        statsT0 = now
        listener.onStats(src, out, (workNs / 1e6).toFloat(), (1e9 / vsyncNs).toFloat())
    }

    companion object {
        private const val TAG = "MaliBoost"
        private const val SLOTS = 4
        private const val FREE = 0
        private const val WRITING = 1
        private const val COPIED = 2
        private const val PROCESSING = 3
        private const val READY = 4
    }
}
