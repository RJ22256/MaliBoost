package com.maliboost.app

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import java.util.concurrent.CountDownLatch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pipeline (all on one GL thread):
 *
 *  captured frame ──► RGBA slot ──► luma pyramid (1/2 … 1/16)
 *                                        │
 *             previous slot's pyramid ───┴─► symmetric block matching,
 *                                            coarse→fine ──► median ──► motion field
 *
 *  every vsync: pick the two real frames that bracket (now − one source
 *  interval), warp both to that moment and blend → overlay window.
 *
 * Because the output time is chosen from timestamps, this adapts to any
 * ratio automatically: 30→60, 40→120, 45→90… No fixed "2x" mode.
 * The cost is roughly one source frame of extra latency, as with every
 * interpolation-based frame generator.
 */
class FrameGenEngine(
    private val preset: Preset,
    private val maxOutFps: Int,
    private val onStats: (srcFps: Float, outFps: Float) -> Unit,
) : SurfaceTexture.OnFrameAvailableListener, Choreographer.FrameCallback {

    private val thread = HandlerThread("MaliBoost", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val gl = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private lateinit var dpy: EGLDisplay
    private lateinit var cfg: EGLConfig
    private lateinit var ctx: EGLContext
    private lateinit var pbuffer: EGLSurface
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var winW = 0
    private var winH = 0

    private var oesTex = 0
    private lateinit var surfaceTexture: SurfaceTexture
    private lateinit var inputSurface: Surface
    private val texMatrix = FloatArray(16)

    private var pCopy = 0; private var pLuma = 0; private var pDown = 0
    private var pMotion = 0; private var pSmooth = 0; private var pInterp = 0; private var pBlit = 0

    private var capW = 0
    private var capH = 0

    private class Slot {
        lateinit var color: Gl.Target
        lateinit var luma: Array<Gl.Target>   // [0]=1/2 … [3]=1/16 of capture res
        lateinit var motion: Gl.Target        // motion from previous frame → this frame
        var ts = 0L
        var valid = false
        var hasMotion = false
    }

    private val slots = Array(3) { Slot() }
    private var newest = -1
    private var scratchMotion = arrayOfNulls<Gl.Target>(4)

    private var intervalNs = 33_333_333.0
    private var lastArrival = 0L
    private var lastOutNs = 0L
    private var lastDrawKey = ""
    private var srcCount = 0
    private var outCount = 0
    private var statsT0 = 0L
    private var running = false
    private var allocated = false

    // ---------------------------------------------------------------- public API

    /** Initialises GL and returns the Surface the VirtualDisplay should render into. */
    fun start(w: Int, h: Int): Surface {
        val latch = CountDownLatch(1)
        gl.post {
            initGl()
            allocate(w, h)
            surfaceTexture = SurfaceTexture(oesTex).apply {
                setDefaultBufferSize(w, h)
                setOnFrameAvailableListener(this@FrameGenEngine, gl)
            }
            inputSurface = Surface(surfaceTexture)
            running = true
            statsT0 = System.nanoTime()
            Choreographer.getInstance().postFrameCallback(this)
            latch.countDown()
        }
        latch.await()
        return inputSurface
    }

    fun setOutput(surface: Surface?, w: Int, h: Int) = gl.post {
        if (window != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(dpy, pbuffer, pbuffer, ctx)
            EGL14.eglDestroySurface(dpy, window)
            window = EGL14.EGL_NO_SURFACE
        }
        if (surface != null && surface.isValid) {
            window = EGL14.eglCreateWindowSurface(dpy, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
            winW = w; winH = h
        }
        makeCurrent()
        lastDrawKey = ""
    }

    fun resizeCapture(w: Int, h: Int) = gl.post {
        if (w == capW && h == capH) return@post
        makeCurrent()
        surfaceTexture.setDefaultBufferSize(w, h)
        freeTargets()
        allocate(w, h)
    }

    fun release() {
        gl.post {
            running = false
            Choreographer.getInstance().removeFrameCallback(this)
            runCatching { surfaceTexture.release(); inputSurface.release() }
            freeTargets()
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, window)
            EGL14.eglDestroySurface(dpy, pbuffer)
            EGL14.eglDestroyContext(dpy, ctx)
            thread.quitSafely()
        }
    }

    // ---------------------------------------------------------------- setup

    private fun initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        EGL14.eglInitialize(dpy, IntArray(2), 0, IntArray(2), 1)
        cfg = Egl.chooseConfig(dpy)
        ctx = EGL14.eglCreateContext(
            dpy, cfg, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        pbuffer = EGL14.eglCreatePbufferSurface(
            dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        makeCurrent()

        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        oesTex = t[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)

        pCopy = Gl.program(Shaders.VS, Shaders.COPY_OES)
        pLuma = Gl.program(Shaders.VS, Shaders.LUMA)
        pDown = Gl.program(Shaders.VS, Shaders.DOWN)
        pMotion = Gl.program(Shaders.VS, Shaders.MOTION)
        pSmooth = Gl.program(Shaders.VS, Shaders.SMOOTH)
        pInterp = Gl.program(Shaders.VS, Shaders.INTERP)
        pBlit = Gl.program(Shaders.VS, Shaders.BLIT)

        // No blending, depth or dithering anywhere.
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_DITHER)
    }

    private fun lvl(base: Int, level: Int) = max(1, base shr (level + 1))

    private fun allocate(w: Int, h: Int) {
        capW = w; capH = h
        val fin = preset.finestLevel
        for (s in slots) {
            s.color = Gl.Target(w, h, GLES30.GL_RGBA8)
            s.luma = Array(4) { Gl.Target(lvl(w, it), lvl(h, it), GLES30.GL_R8) }
            s.motion = Gl.Target(lvl(w, fin), lvl(h, fin), GLES30.GL_RGBA16F)
            s.valid = false; s.hasMotion = false
        }
        for (l in fin..3) scratchMotion[l] = Gl.Target(lvl(w, l), lvl(h, l), GLES30.GL_RGBA16F)
        newest = -1
        allocated = true
        Log.i(TAG, "Capture ${w}x$h, motion field ${lvl(w, fin)}x${lvl(h, fin)}")
    }

    private fun freeTargets() {
        if (!allocated) return
        for (s in slots) {
            s.color.release(); s.luma.forEach { it.release() }; s.motion.release()
            s.valid = false
        }
        scratchMotion.forEach { it?.release() }
        scratchMotion = arrayOfNulls(4)
        allocated = false
    }

    private fun makeCurrent() {
        val s = if (window != EGL14.EGL_NO_SURFACE) window else pbuffer
        EGL14.eglMakeCurrent(dpy, s, s, ctx)
    }

    // ---------------------------------------------------------------- new real frame

    override fun onFrameAvailable(st: SurfaceTexture) {
        if (!running) return
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(texMatrix)
        val now = System.nanoTime()
        val stTs = surfaceTexture.timestamp
        val ts = if (abs(stTs - now) < 50_000_000L) stTs else now

        val idx = (newest + 1) % 3
        val s = slots[idx]
        val prev = if (newest >= 0) slots[newest] else null

        // 1. OES -> RGBA slot
        s.color.bind()
        GLES30.glUseProgram(pCopy)
        Gl.bindTex(0, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pCopy, "uSrc"), 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pCopy, "uTexMatrix"), 1, false, texMatrix, 0)
        Gl.drawFullscreen()

        // 2. luma pyramid
        s.luma[0].bind()
        GLES30.glUseProgram(pLuma)
        Gl.bindTex(0, GLES30.GL_TEXTURE_2D, s.color.tex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pLuma, "uSrc"), 0)
        Gl.drawFullscreen()
        GLES30.glUseProgram(pDown)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pDown, "uSrc"), 0)
        for (l in 1..3) {
            s.luma[l].bind()
            Gl.bindTex(0, GLES30.GL_TEXTURE_2D, s.luma[l - 1].tex)
            Gl.drawFullscreen()
        }

        // 3. motion prev -> this
        s.hasMotion = false
        if (prev != null && prev.valid) {
            estimateMotion(prev, s)
            s.hasMotion = true
        }

        // timing
        if (lastArrival != 0L) {
            val d = (ts - lastArrival).toDouble()
            if (d in 3e6..250e6) intervalNs = intervalNs * 0.9 + d * 0.1
        }
        lastArrival = ts
        s.ts = ts
        s.valid = true
        newest = idx
        srcCount++
        GLES30.glFlush()
    }

    private fun estimateMotion(a: Slot, b: Slot) {
        GLES30.glUseProgram(pMotion)
        val uPrev = GLES30.glGetUniformLocation(pMotion, "uPrev")
        val uCurr = GLES30.glGetUniformLocation(pMotion, "uCurr")
        val uPrior = GLES30.glGetUniformLocation(pMotion, "uPrior")
        val uHas = GLES30.glGetUniformLocation(pMotion, "uHasPrior")
        val uTexel = GLES30.glGetUniformLocation(pMotion, "uTexel")
        val uRadius = GLES30.glGetUniformLocation(pMotion, "uRadius")
        GLES30.glUniform1i(uPrev, 0)
        GLES30.glUniform1i(uCurr, 1)
        GLES30.glUniform1i(uPrior, 2)

        val fin = preset.finestLevel
        for (l in 3 downTo fin) {
            val out = scratchMotion[l]!!
            out.bind()
            Gl.bindTex(0, GLES30.GL_TEXTURE_2D, a.luma[l].tex)
            Gl.bindTex(1, GLES30.GL_TEXTURE_2D, b.luma[l].tex)
            val coarser = if (l < 3) scratchMotion[l + 1]!! else out
            Gl.bindTex(2, GLES30.GL_TEXTURE_2D, if (l < 3) coarser.tex else a.motion.tex)
            GLES30.glUniform1i(uHas, if (l < 3) 1 else 0)
            GLES30.glUniform2f(uTexel, 1f / out.w, 1f / out.h)
            // Wide search only at the coarsest level; ±4 texels at 1/16 res
            // already covers ±64 px of motion at full capture resolution.
            GLES30.glUniform1i(uRadius, if (l == 3) 4 else if (l == 2) 2 else 1)
            Gl.drawFullscreen()
        }

        // median filter into the slot's motion field
        b.motion.bind()
        GLES30.glUseProgram(pSmooth)
        Gl.bindTex(0, GLES30.GL_TEXTURE_2D, scratchMotion[fin]!!.tex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pSmooth, "uSrc"), 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(pSmooth, "uTexel"), 1f / b.motion.w, 1f / b.motion.h)
        Gl.drawFullscreen()
    }

    // ---------------------------------------------------------------- vsync output

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        Choreographer.getInstance().postFrameCallback(this)
        reportStats(frameTimeNanos)
        if (window == EGL14.EGL_NO_SURFACE || newest < 0) return
        if (maxOutFps > 0 && frameTimeNanos - lastOutNs < (1e9 / maxOutFps * 0.9).toLong()) return

        val ordered = slots.indices.filter { slots[it].valid }.sortedBy { slots[it].ts }
        if (ordered.isEmpty()) return

        // Display one source interval (+2 ms margin) in the past, so that the
        // frame *after* the moment we show has normally already arrived.
        val tau = frameTimeNanos - (intervalNs + 2e6).toLong()

        var showReal = -1
        var a = -1; var b = -1; var t = 0f
        val first = ordered.first(); val last = ordered.last()
        when {
            tau >= slots[last].ts -> showReal = last
            tau < slots[first].ts -> showReal = first
            else -> {
                for (i in 0 until ordered.size - 1) {
                    val sa = slots[ordered[i]]; val sb = slots[ordered[i + 1]]
                    if (tau >= sa.ts && tau < sb.ts) {
                        val gap = (sb.ts - sa.ts).toDouble()
                        if (gap > intervalNs * 3 || !sb.hasMotion) {
                            showReal = ordered[i]                        // stall / scene cut
                        } else {
                            t = ((tau - sa.ts) / gap).toFloat()
                            a = ordered[i]; b = ordered[i + 1]
                            if (t < 0.04f) showReal = a else if (t > 0.96f) showReal = b
                        }
                        break
                    }
                }
                if (showReal < 0 && a < 0) showReal = last
            }
        }

        val key = if (showReal >= 0) "r$showReal@${slots[showReal].ts}"
                  else "i$a-$b@${slots[b].ts}:${(t * 64).toInt()}"
        if (key == lastDrawKey) return      // nothing new to show: save power
        lastDrawKey = key

        drawToWindow(showReal, a, b, t)
        EGL14.eglSwapBuffers(dpy, window)
        lastOutNs = frameTimeNanos
        outCount++
    }

    private fun drawToWindow(real: Int, a: Int, b: Int, t: Float) {
        Gl.bindWindow(winW, winH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        // letterbox capture aspect inside the overlay
        val sc = min(winW.toFloat() / capW, winH.toFloat() / capH)
        val vw = (capW * sc).toInt(); val vh = (capH * sc).toInt()
        GLES30.glViewport((winW - vw) / 2, (winH - vh) / 2, vw, vh)

        if (real >= 0) {
            GLES30.glUseProgram(pBlit)
            Gl.bindTex(0, GLES30.GL_TEXTURE_2D, slots[real].color.tex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pBlit, "uSrc"), 0)
        } else {
            GLES30.glUseProgram(pInterp)
            Gl.bindTex(0, GLES30.GL_TEXTURE_2D, slots[a].color.tex)
            Gl.bindTex(1, GLES30.GL_TEXTURE_2D, slots[b].color.tex)
            Gl.bindTex(2, GLES30.GL_TEXTURE_2D, slots[b].motion.tex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pInterp, "uPrevC"), 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pInterp, "uCurrC"), 1)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(pInterp, "uMotion"), 2)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(pInterp, "uT"), t)
        }
        Gl.drawFullscreen()
    }

    private fun reportStats(now: Long) {
        val dt = now - statsT0
        if (dt < 1_000_000_000L) return
        val src = srcCount * 1e9f / dt
        val out = outCount * 1e9f / dt
        srcCount = 0; outCount = 0; statsT0 = now
        main.post { onStats(src, out) }
    }

    companion object { private const val TAG = "MaliBoost" }
}
