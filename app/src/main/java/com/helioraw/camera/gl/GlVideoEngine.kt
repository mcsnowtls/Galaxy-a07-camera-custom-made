package com.helioraw.camera.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES32
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class RenderFlags(
    val applyLogInShader: Boolean = false,
    val applyRec709Lut: Boolean = false,
    val showZebra: Boolean = false,
    val showPeaking: Boolean = false,
    val showGrid: Boolean = false,
    val applyDither: Boolean = true
)

class GlVideoEngine(
    private val cameraWidth: Int,
    private val cameraHeight: Int,
    @Volatile var mirrorPreview: Boolean = false,
    private val previewRotationDegrees: Int = 0
) : SurfaceTexture.OnFrameAvailableListener {

    private val glThread = HandlerThread("HelioRaw-GLES").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesTexId = 0
    private var program = 0
    @Volatile private var previewW = 1080
    @Volatile private var previewH = 1920
    private var encoderW = 1920
    private var encoderH = 1080
    // Camera SurfaceTexture timestamps are monotonic since boot, not relative to REC start.
    // MediaMuxer needs clip-relative presentation timestamps beginning near zero.
    private var encoderStartTimestampNs = -1L
    private var lastEncoderPresentationNs = -1L

    private val texMatrix = FloatArray(16)
    @Volatile var flags: RenderFlags = RenderFlags()

    var cameraSurfaceTexture: SurfaceTexture? = null
        private set
    var cameraSurface: Surface? = null
        private set

    private var uTexMatrix = 0
    private var uMirrorPreviewX = 0
    private var uCameraTex = 0
    private var uTexelSize = 0
    private var uIsPreviewPass = 0
    private var uApplyLogInShader = 0
    private var uApplyRec709Lut = 0
    private var uShowZebra = 0
    private var uShowPeaking = 0
    private var uApplyDither = 0
    private var uTimeSeed = 0
    private var uPreviewRotation = 0
    private var uSourceAspect = 0
    private var uTargetAspect = 0
    private var uViewportSize = 0
    private var uShowGrid = 0

    private var quadVerts: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    private var quadTex: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }

    fun init(previewSurface: Surface, pW: Int, pH: Int) {
        val latch = CountDownLatch(1)
        glHandler.post {
            previewW = pW.coerceAtLeast(1)
            previewH = pH.coerceAtLeast(1)
            setupEgl(previewSurface)
            setupGlProgram()
            val texArr = IntArray(1)
            GLES32.glGenTextures(1, texArr, 0)
            oesTexId = texArr[0]
            GLES32.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
            GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
            GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
            GLES32.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)

            cameraSurfaceTexture = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(cameraWidth, cameraHeight)
                setOnFrameAvailableListener(this@GlVideoEngine, glHandler)
            }
            cameraSurface = Surface(cameraSurfaceTexture)
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    fun updatePreviewSize(pW: Int, pH: Int) {
        if (pW > 0 && pH > 0) {
            previewW = pW
            previewH = pH
        }
    }

    fun attachEncoderSurface(surface: Surface?, w: Int, h: Int) {
        glHandler.post {
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && eglDisplay != EGL14.EGL_NO_DISPLAY && eglConfig != null) {
                encoderW = w
                encoderH = h
                encoderStartTimestampNs = -1L
                lastEncoderPresentationNs = -1L
                encoderEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0
                )
            }
        }
    }

    override fun onFrameAvailable(st: SurfaceTexture?) {
        val surfTex = st ?: return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || previewEglSurface == EGL14.EGL_NO_SURFACE) return

        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
        surfTex.updateTexImage()
        surfTex.getTransformMatrix(texMatrix)
        val tsNs = surfTex.timestamp

        // Query the actual SurfaceView buffer dimensions instead of relying on
        // guessed dp/pixel values from Activity startup. The viewport and shader
        // aspect calculation must use the exact EGL surface resolution or the
        // preview can be stretched, especially on tall/high-density displays.
        val surfaceWidth = IntArray(1)
        val surfaceHeight = IntArray(1)
        val hasSurfaceSize =
            EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_WIDTH, surfaceWidth, 0) &&
            EGL14.eglQuerySurface(eglDisplay, previewEglSurface, EGL14.EGL_HEIGHT, surfaceHeight, 0)
        val actualPreviewW = if (hasSurfaceSize) surfaceWidth[0].coerceAtLeast(1) else previewW.coerceAtLeast(1)
        val actualPreviewH = if (hasSurfaceSize) surfaceHeight[0].coerceAtLeast(1) else previewH.coerceAtLeast(1)
        previewW = actualPreviewW
        previewH = actualPreviewH
        drawPass(actualPreviewW, actualPreviewH, isPreview = true, tsNs = tsNs)
        EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)

        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
            drawPass(encoderW, encoderH, isPreview = false, tsNs = tsNs)
            if (encoderStartTimestampNs < 0L) encoderStartTimestampNs = tsNs
            val relativePtsNs = (tsNs - encoderStartTimestampNs).coerceAtLeast(lastEncoderPresentationNs + 1L)
            lastEncoderPresentationNs = relativePtsNs
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, relativePtsNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
        }
    }

    private fun drawPass(w: Int, h: Int, isPreview: Boolean, tsNs: Long) {
        val f = flags
        GLES32.glViewport(0, 0, w, h)
        GLES32.glUseProgram(program)

        GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
        GLES32.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES32.glUniform1i(uCameraTex, 0)
        GLES32.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES32.glUniform1i(uMirrorPreviewX, if (isPreview && mirrorPreview) 1 else 0)
        GLES32.glUniform1f(uPreviewRotation, if (isPreview) previewRotationDegrees.toFloat() else 0f)
        val rawAspect = cameraWidth.toFloat() / cameraHeight.toFloat()
        val sourceAspect = if (isPreview && previewRotationDegrees % 180 != 0) 1f / rawAspect else rawAspect
        GLES32.glUniform1f(uSourceAspect, sourceAspect)
        GLES32.glUniform1f(uTargetAspect, w.toFloat() / h.toFloat())
        GLES32.glUniform2f(uViewportSize, w.toFloat(), h.toFloat())
        GLES32.glUniform1i(uShowGrid, if (isPreview && f.showGrid) 1 else 0)
        GLES32.glUniform2f(uTexelSize, 1f / cameraWidth.toFloat(), 1f / cameraHeight.toFloat())
        GLES32.glUniform1i(uIsPreviewPass, if (isPreview) 1 else 0)
        GLES32.glUniform1i(uApplyLogInShader, if (f.applyLogInShader) 1 else 0)
        GLES32.glUniform1i(uApplyRec709Lut, if (f.applyRec709Lut) 1 else 0)
        GLES32.glUniform1i(uShowZebra, if (f.showZebra) 1 else 0)
        GLES32.glUniform1i(uShowPeaking, if (f.showPeaking) 1 else 0)
        GLES32.glUniform1i(uApplyDither, if (!isPreview && f.applyDither) 1 else 0)
        GLES32.glUniform1f(uTimeSeed, ((tsNs / 1_000_000L) % 10_000L).toFloat() * 0.01f)

        GLES32.glEnableVertexAttribArray(0)
        GLES32.glVertexAttribPointer(0, 2, GLES32.GL_FLOAT, false, 0, quadVerts)
        GLES32.glEnableVertexAttribArray(1)
        GLES32.glVertexAttribPointer(1, 2, GLES32.GL_FLOAT, false, 0, quadTex)

        GLES32.glDrawArrays(GLES32.GL_TRIANGLE_STRIP, 0, 4)

        GLES32.glDisableVertexAttribArray(0)
        GLES32.glDisableVertexAttribArray(1)
    }

    private fun setupEgl(previewSurface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)

        val cfgAttr = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, cfgAttr, 0, cfgs, 0, 1, num, 0)
        eglConfig = cfgs[0]

        val ctxAttr = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttr, 0)
        previewEglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, eglConfig, previewSurface, intArrayOf(EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
    }

    private fun setupGlProgram() {
        val vs = compile(GLES32.GL_VERTEX_SHADER, CameraShaders.VERTEX_SHADER)
        val fs = compile(GLES32.GL_FRAGMENT_SHADER, CameraShaders.FRAGMENT_SHADER)
        program = GLES32.glCreateProgram()
        GLES32.glAttachShader(program, vs)
        GLES32.glAttachShader(program, fs)
        GLES32.glLinkProgram(program)

        uTexMatrix = GLES32.glGetUniformLocation(program, "uTexMatrix")
        uMirrorPreviewX = GLES32.glGetUniformLocation(program, "uMirrorPreviewX")
        uCameraTex = GLES32.glGetUniformLocation(program, "uCameraTex")
        uTexelSize = GLES32.glGetUniformLocation(program, "uTexelSize")
        uIsPreviewPass = GLES32.glGetUniformLocation(program, "uIsPreviewPass")
        uApplyLogInShader = GLES32.glGetUniformLocation(program, "uApplyLogInShader")
        uApplyRec709Lut = GLES32.glGetUniformLocation(program, "uApplyRec709Lut")
        uShowZebra = GLES32.glGetUniformLocation(program, "uShowZebra")
        uShowPeaking = GLES32.glGetUniformLocation(program, "uShowPeaking")
        uApplyDither = GLES32.glGetUniformLocation(program, "uApplyDither")
        uTimeSeed = GLES32.glGetUniformLocation(program, "uTimeSeed")
        uPreviewRotation = GLES32.glGetUniformLocation(program, "uPreviewRotation")
        uSourceAspect = GLES32.glGetUniformLocation(program, "uSourceAspect")
        uTargetAspect = GLES32.glGetUniformLocation(program, "uTargetAspect")
        uViewportSize = GLES32.glGetUniformLocation(program, "uViewportSize")
        uShowGrid = GLES32.glGetUniformLocation(program, "uShowGrid")
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES32.glCreateShader(type)
        GLES32.glShaderSource(s, src)
        GLES32.glCompileShader(s)
        return s
    }

    fun release() {
        val latch = CountDownLatch(1)
        glHandler.post {
            try { cameraSurfaceTexture?.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
            try { cameraSurface?.release() } catch (_: Throwable) {}
            try { cameraSurfaceTexture?.release() } catch (_: Throwable) {}
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        glThread.quitSafely()
    }
}
