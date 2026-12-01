package com.charls.livehls

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VirtualDisplay -> SurfaceTexture -> (redraw at a fixed fps) -> encoder surface.
 * The encoder gets a frame every 1/fps seconds even if the screen is static,
 * so timestamps never gap.
 */
class GlFrameRelay(
    private val width: Int,
    private val height: Int,
    private val encoderSurface: Surface,
    private val fps: Int = 30,
) {
    @Volatile private var inputSurface: Surface? = null
    @Volatile private var running = true
    @Volatile private var error: Throwable? = null
    private val newFrame = AtomicBoolean(false)
    private val ready = CountDownLatch(1)
    private val thread = Thread({ loop() }, "hls-gl")

    private val quad = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f,
        ))
        position(0)
    }

    /** Starts the GL thread and returns the Surface the VirtualDisplay should draw into. */
    fun start(): Surface {
        thread.start()
        ready.await()
        error?.let { throw IllegalStateException("GL init failed", it) }
        return inputSurface ?: throw IllegalStateException("no input surface")
    }

    fun stop() {
        running = false
        try { thread.join(1500) } catch (e: InterruptedException) { }
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    private fun loop() {
        var dpy = EGL14.EGL_NO_DISPLAY
        var ctx = EGL14.EGL_NO_CONTEXT
        var surf = EGL14.EGL_NO_SURFACE
        var st: SurfaceTexture? = null
        var input: Surface? = null
        try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val ver = IntArray(2)
            EGL14.eglInitialize(dpy, ver, 0, ver, 1)
            val attrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            )
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            EGL14.eglChooseConfig(dpy, attrs, 0, cfgs, 0, 1, num, 0)
            if (num[0] == 0) throw RuntimeException("no EGL config")
            ctx = EGL14.eglCreateContext(
                dpy, cfgs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            surf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
            EGL14.eglMakeCurrent(dpy, surf, surf, ctx)

            val vs = compile(GLES20.GL_VERTEX_SHADER, """
                uniform mat4 uST;
                attribute vec4 aPos;
                attribute vec2 aTex;
                varying vec2 vTex;
                void main() {
                    gl_Position = aPos;
                    vTex = (uST * vec4(aTex, 0.0, 1.0)).xy;
                }
            """.trimIndent())
            val fs = compile(GLES20.GL_FRAGMENT_SHADER, """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTex;
                uniform samplerExternalOES uTex;
                void main() { gl_FragColor = texture2D(uTex, vTex); }
            """.trimIndent())
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, vs)
            GLES20.glAttachShader(prog, fs)
            GLES20.glLinkProgram(prog)
            val aPos = GLES20.glGetAttribLocation(prog, "aPos")
            val aTex = GLES20.glGetAttribLocation(prog, "aTex")
            val uST = GLES20.glGetUniformLocation(prog, "uST")

            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            st = SurfaceTexture(t[0])
            st.setDefaultBufferSize(width, height)
            st.setOnFrameAvailableListener { newFrame.set(true) }
            input = Surface(st)
            inputSurface = input
            ready.countDown()

            val stm = FloatArray(16)
            Matrix.setIdentityM(stm, 0)
            var haveFrame = false
            val frameNs = 1_000_000_000L / fps
            var next = System.nanoTime()

            while (running) {
                if (newFrame.getAndSet(false)) {
                    st.updateTexImage()
                    st.getTransformMatrix(stm)
                    haveFrame = true
                }
                if (haveFrame) {
                    GLES20.glViewport(0, 0, width, height)
                    GLES20.glUseProgram(prog)
                    quad.position(0)
                    GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
                    GLES20.glEnableVertexAttribArray(aPos)
                    quad.position(2)
                    GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
                    GLES20.glEnableVertexAttribArray(aTex)
                    GLES20.glUniformMatrix4fv(uST, 1, false, stm, 0)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    EGLExt.eglPresentationTimeANDROID(dpy, surf, System.nanoTime())
                    EGL14.eglSwapBuffers(dpy, surf)
                }
                next += frameNs
                val wait = next - System.nanoTime()
                if (wait > 0) {
                    Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                } else if (wait < -5 * frameNs) {
                    next = System.nanoTime() // fell far behind, resync
                }
            }
        } catch (e: Throwable) {
            Log.e("LiveHls", "GL relay problem", e)
            error = e
            ready.countDown()
        } finally {
            try { input?.release() } catch (e: Exception) { }
            try { st?.release() } catch (e: Exception) { }
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
                EGL14.eglTerminate(dpy)
            }
        }
    }
}
