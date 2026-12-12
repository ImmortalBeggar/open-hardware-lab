package com.openhwlab.core

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Offscreen GLES: real GPU name, throughput benchmark, and arbitrary shader execution. */
object GpuProbe {

    data class Info(
        val vendor: String,
        val renderer: String,
        val version: String,
        val slVersion: String,
        val maxTexture: Int,
        val maxVertexUniform: Int,
    )

    class Ctx(val display: EGLDisplay, val context: EGLContext, val surface: EGLSurface, val w: Int, val h: Int)

    /** Create an offscreen context with a pbuffer of the given size. */
    fun create(w: Int = 32, h: Int = 32): Ctx? {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return null
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) return null
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] <= 0) return null
        val cfg = configs[0] ?: return null
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val context = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) return null
        val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE)
        val surface = EGL14.eglCreatePbufferSurface(display, cfg, surfAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(display, context)
            return null
        }
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return null
        return Ctx(display, context, surface, w, h)
    }

    fun destroy(c: Ctx) {
        runCatching {
            EGL14.eglMakeCurrent(c.display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(c.display, c.surface)
            EGL14.eglDestroyContext(c.display, c.context)
            EGL14.eglTerminate(c.display)
        }
    }

    fun info(): Info? {
        val c = create() ?: return null
        return try {
            val vendor: String = GLES20.glGetString(GLES20.GL_VENDOR) ?: "?"
            val renderer: String = GLES20.glGetString(GLES20.GL_RENDERER) ?: "?"
            val version: String = GLES20.glGetString(GLES20.GL_VERSION) ?: "?"
            val slVersion: String = GLES20.glGetString(GLES20.GL_SHADING_LANGUAGE_VERSION) ?: "?"
            Info(vendor, renderer, version, slVersion,
                arrInt(GLES20.GL_MAX_TEXTURE_SIZE), arrInt(GLES20.GL_MAX_VERTEX_UNIFORM_VECTORS))
        } catch (t: Throwable) {
            null
        } finally {
            destroy(c)
        }
    }

    private fun arrInt(pname: Int): Int {
        val a = IntArray(1)
        GLES20.glGetIntegerv(pname, a, 0)
        return a[0]
    }

    /**
     * Run a user fragment shader full-screen and read back RGBA8 pixels.
     * The caller supplies only the fragment main() body-compatible source; we prepend
     * a precision header and provide `vUv` (0..1) and `uRes`.
     *
     * Returns raw RGBA bytes (w*h*4) or null on failure.
     */
    fun runShader(fragmentSource: String, w: Int, h: Int): ByteArray? {
        val c = create(w, h) ?: return null
        return try {
            val vs = """
                attribute vec2 aPos;
                varying vec2 vUv;
                void main(){
                  vUv = aPos * 0.5 + 0.5;
                  gl_Position = vec4(aPos, 0.0, 1.0);
                }
            """.trimIndent()
            // Inject precision + varying if the user omitted them.
            val fs = buildString {
                if (!fragmentSource.contains("precision")) append("precision highp float;\n")
                if (!fragmentSource.contains("varying")) append("varying vec2 vUv;\n")
                if (!fragmentSource.contains("uniform vec2 uRes")) append("uniform vec2 uRes;\n")
                append(fragmentSource)
            }
            val prog = buildProgram(vs, fs) ?: return null
            GLES20.glUseProgram(prog)

            val quad = FloatBuffer.allocate(8).apply {
                put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
            }
            val vbo = IntArray(1)
            GLES20.glGenBuffers(1, vbo, 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo[0])
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 32, quad, GLES20.GL_STATIC_DRAW)
            val aPos = GLES20.glGetAttribLocation(prog, "aPos")
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, 0)

            GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uRes"), w.toFloat(), h.toFloat())
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glFinish()

            val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)

            GLES20.glDeleteBuffers(1, vbo, 0)
            GLES20.glDeleteProgram(prog)
            val out = ByteArray(w * h * 4)
            buf.rewind()
            buf.get(out)
            out
        } catch (t: Throwable) {
            null
        } finally {
            destroy(c)
        }
    }

    /**
     * Fullscreen fragment shader doing [iters] math steps per pixel.
     * Returns estimated GFLOPS (float32 ops) - a rough relative number.
     */
    fun bench(size: Int = 1024, iters: Int = 256, passes: Int = 3): Float {
        val c = create(size, size) ?: return -1f
        return try {
            val vs = """
                attribute vec2 aPos;
                void main(){ gl_Position = vec4(aPos, 0.0, 1.0); }
            """.trimIndent()
            val fsBody = StringBuilder()
            fsBody.append("precision highp float;\nuniform vec2 uRes;\nvoid main(){\n")
            fsBody.append("  vec2 p = gl_FragCoord.xy / uRes;\n  float a = p.x, b = p.y;\n")
            for (i in 0 until iters) {
                fsBody.append("  a = sin(a*1.0001 + b*0.7) * 0.999 + cos(b*1.0003 + a*0.3);\n")
                fsBody.append("  b = cos(b*1.0002 - a*0.5) * 0.998 + sin(a*1.0007 - b*0.2);\n")
            }
            fsBody.append("  gl_FragColor = vec4(a*0.5+0.5, b*0.5+0.5, 0.0, 1.0);\n}\n")

            val prog = buildProgram(vs, fsBody.toString()) ?: return -2f
            GLES20.glUseProgram(prog)

            val quad = FloatBuffer.allocate(8).apply {
                put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
            }
            val vbo = IntArray(1)
            GLES20.glGenBuffers(1, vbo, 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo[0])
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 32, quad, GLES20.GL_STATIC_DRAW)
            val aPos = GLES20.glGetAttribLocation(prog, "aPos")
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, 0)

            GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uRes"), size.toFloat(), size.toFloat())
            GLES20.glViewport(0, 0, size, size)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glFinish()

            val t0 = System.nanoTime()
            for (i in 0 until passes) {
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }
            GLES20.glFinish()
            val secs = (System.nanoTime() - t0) / 1e9
            GLES20.glDeleteBuffers(1, vbo, 0)
            GLES20.glDeleteProgram(prog)
            if (secs <= 0) return -3f
            val pixels = size.toDouble() * size.toDouble() * passes
            val ops = pixels * iters * 2.0 * 4.0
            (ops / secs / 1e9).toFloat()
        } catch (t: Throwable) {
            -4f
        } finally {
            destroy(c)
        }
    }

    private fun buildProgram(vs: String, fs: String): Int? {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs) ?: return null
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs) ?: return null
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val st = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, st, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        return if (st[0] == 0) null else p
    }

    private fun compile(type: Int, src: String): Int? {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val st = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, st, 0)
        if (st[0] == 0) {
            OhlLog.i("gpu", "shader compile failed: " + GLES20.glGetShaderInfoLog(s))
            GLES20.glDeleteShader(s)
            return null
        }
        return s
    }
}
