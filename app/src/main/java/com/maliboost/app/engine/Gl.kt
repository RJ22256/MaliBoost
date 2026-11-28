package com.maliboost.app.engine

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log

/** One EGL context (+ 1x1 pbuffer) per pipeline thread, all in one share group. */
class EglCore(shareWith: EglCore? = null) {
    val dpy: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    val cfg: EGLConfig
    val ctx: EGLContext
    private val pbuffer: EGLSurface
    var window: EGLSurface = EGL14.EGL_NO_SURFACE
        private set

    init {
        EGL14.eglInitialize(dpy, IntArray(2), 0, IntArray(2), 1)
        cfg = chooseConfig(dpy)
        ctx = EGL14.eglCreateContext(
            dpy, cfg, shareWith?.ctx ?: EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        check(ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        pbuffer = EGL14.eglCreatePbufferSurface(
            dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        makeCurrent()
    }

    fun makeCurrent() {
        val s = if (window != EGL14.EGL_NO_SURFACE) window else pbuffer
        EGL14.eglMakeCurrent(dpy, s, s, ctx)
    }

    fun setWindow(surface: Any?) {
        if (window != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(dpy, pbuffer, pbuffer, ctx)
            EGL14.eglDestroySurface(dpy, window)
            window = EGL14.EGL_NO_SURFACE
        }
        if (surface != null) {
            window = EGL14.eglCreateWindowSurface(dpy, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (window == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface failed: 0x" +
                Integer.toHexString(EGL14.eglGetError()))
        }
        makeCurrent()
        // We pace frames ourselves on Choreographer. Swap interval 0 means
        // eglSwapBuffers never blocks waiting for the compositor, which is
        // what used to freeze the pipeline when the overlay was hidden or resized.
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglSwapInterval(dpy, 0)
    }

    fun swap() = EGL14.eglSwapBuffers(dpy, window)

    fun release() {
        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, window)
        EGL14.eglDestroySurface(dpy, pbuffer)
        EGL14.eglDestroyContext(dpy, ctx)
    }

    companion object {
        private const val EGL_OPENGL_ES3_BIT = 0x40

        /** RGBA8888, no depth/stencil: unused attachments still cost bandwidth on a tiler. */
        fun chooseConfig(dpy: EGLDisplay): EGLConfig {
            val attrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_DEPTH_SIZE, 0, EGL14.EGL_STENCIL_SIZE, 0,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val n = IntArray(1)
            check(EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, 1, n, 0) && n[0] > 0) { "No EGL config" }
            return cfgs[0]!!
        }
    }
}

object Gl {
    private const val TAG = "MaliBoost"

    fun program(vs: String, fs: String): Int {
        val v = shader(GLES30.GL_VERTEX_SHADER, vs)
        val f = shader(GLES30.GL_FRAGMENT_SHADER, fs)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, v)
        GLES30.glAttachShader(p, f)
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("Link failed: " + GLES30.glGetProgramInfoLog(p))
        GLES30.glDeleteShader(v)
        GLES30.glDeleteShader(f)
        return p
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(s)
            Log.e(TAG, "Shader compile failed:\n$log")
            throw RuntimeException("Shader compile failed: $log")
        }
        return s
    }

    /**
     * A texture that one pipeline thread renders into. Textures are shared
     * across the share group but FBOs are not, so the FBO is created lazily
     * by whichever thread first binds it (always the same writer thread).
     * Immutable storage lets the Mali driver pick its AFBC layout up front.
     */
    class Target private constructor(val w: Int, val h: Int, val tex: Int, private val owned: Boolean) {
        private var fbo = 0

        constructor(w: Int, h: Int, internalFormat: Int) : this(w, h, newTexture(w, h, internalFormat), true)

        /** Bind for writing. Invalidating first stops the tiler loading old contents from memory. */
        fun bind() {
            if (fbo == 0) {
                val f = IntArray(1)
                GLES30.glGenFramebuffers(1, f, 0)
                fbo = f[0]
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
                GLES30.glFramebufferTexture2D(
                    GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0
                )
                val st = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
                check(st == GLES30.GL_FRAMEBUFFER_COMPLETE) { "FBO incomplete: 0x${st.toString(16)}" }
            } else {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            }
            GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, COLOR0, 0)
            GLES30.glViewport(0, 0, w, h)
        }

        /** Call on the writer thread (FBO) — texture deletion is share-group wide. */
        fun release() {
            if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            fbo = 0
            if (owned) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        }

        companion object {
            /** Wrap an existing texture (e.g. an AHardwareBuffer-backed one); not deleted on release. */
            fun wrap(w: Int, h: Int, tex: Int) = Target(w, h, tex, false)

            private fun newTexture(w: Int, h: Int, fmt: Int): Int {
                val t = IntArray(1)
                GLES30.glGenTextures(1, t, 0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
                GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, fmt, w, h)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                return t[0]
            }
        }
    }

    private val COLOR0 = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0)
    private val DEFAULT_COLOR = intArrayOf(GLES30.GL_COLOR)

    fun bindWindow(w: Int, h: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glInvalidateFramebuffer(GLES30.GL_FRAMEBUFFER, 1, DEFAULT_COLOR, 0)
        GLES30.glViewport(0, 0, w, h)
    }

    fun bindTex(unit: Int, target: Int, tex: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(target, tex)
    }

    /** Full-screen triangle from gl_VertexID: no vertex buffers. */
    fun drawFullscreen() = GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

    /** Small program wrapper that caches uniform locations. */
    class Program(vs: String, fs: String) {
        val id = program(vs, fs)
        private val locs = HashMap<String, Int>()
        fun use() = GLES30.glUseProgram(id)
        fun loc(name: String) = locs.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }
        fun i(name: String, v: Int) = GLES30.glUniform1i(loc(name), v)
        fun f(name: String, v: Float) = GLES30.glUniform1f(loc(name), v)
        fun f2(name: String, x: Float, y: Float) = GLES30.glUniform2f(loc(name), x, y)
        fun m4(name: String, m: FloatArray) = GLES30.glUniformMatrix4fv(loc(name), 1, false, m, 0)
    }
}
