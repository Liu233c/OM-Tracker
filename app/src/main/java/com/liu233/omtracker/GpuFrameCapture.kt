package com.liu233.omtracker

import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * OpenGL ES 2.0 headless SurfaceTexture zero-copy screen capture & GPU cropper.
 * - VirtualDisplay renders directly into GPU external texture (zero 7.2MB full-screen CPU copy!).
 * - Fragment shader performs hardware bilinear crop + green/yellow/red bracket erasure in one pass.
 * - Only reads back tiny 128x128 / 256x256 patches (256KB vs 7.2MB -> 96% less CPU memory bandwidth!).
 * All methods MUST be called on the VisionTrack thread (single-thread EGL context).
 */
class GpuFrameCapture(
    val width: Int,
    val height: Int,
    private val callbackHandler: Handler,
    private val onFrameReady: () -> Unit
) {
    companion object {
        private const val VERT_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aUv;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
            }
        """

        // Hardware bilinear crop + in-shader self-feedback bracket erasure
        private const val FRAG_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform mat4 uStMatrix;
            uniform vec4 uCropRect;    // (u0, v0, u1-u0, v1-v0) in [0..1] top-down screen UV
            uniform vec4 uEraseBox;    // (l, t, r, b) in [0..1] top-down screen UV; z <= 0 disables erase
            uniform vec2 uEraseBand;   // (bandU, bandV)
            varying vec2 vUv;

            bool isBracketColor(vec3 c) {
                bool isGreen  = (c.g > 0.64 && (c.g - c.r) > 0.21 && (c.g - c.b) > 0.17);
                bool isYellow = (c.r > 0.84 && c.g > 0.70 && c.b < 0.22);
                bool isRed    = (c.r > 0.84 && c.g < 0.43 && c.b < 0.43);
                return isGreen || isYellow || isRed;
            }

            vec4 sampleScreen(vec2 sUv) {
                vec2 clamped = clamp(sUv, vec2(0.0), vec2(1.0));
                vec2 texUv = (uStMatrix * vec4(clamped.x, 1.0 - clamped.y, 0.0, 1.0)).xy;
                return texture2D(uTex, texUv);
            }

            void main() {
                vec2 uv = clamp(uCropRect.xy + vUv * uCropRect.zw, vec2(0.0), vec2(1.0));
                vec4 col = sampleScreen(uv);
                if (uEraseBox.z > 0.0) {
                    bool inBoxX = (uv.x >= uEraseBox.x - uEraseBand.x) && (uv.x <= uEraseBox.z + uEraseBand.x);
                    bool inBoxY = (uv.y >= uEraseBox.y - uEraseBand.y) && (uv.y <= uEraseBox.w + uEraseBand.y);
                    bool nearTop = inBoxX && (abs(uv.y - uEraseBox.y) <= uEraseBand.y);
                    bool nearBot = inBoxX && (abs(uv.y - uEraseBox.w) <= uEraseBand.y);
                    bool nearLeft = inBoxY && (abs(uv.x - uEraseBox.x) <= uEraseBand.x);
                    bool nearRight = inBoxY && (abs(uv.x - uEraseBox.z) <= uEraseBand.x);
                    if ((nearTop || nearBot || nearLeft || nearRight) && isBracketColor(col.rgb)) {
                        float shiftU = nearLeft ? (uEraseBand.x * 1.35) : (nearRight ? (-uEraseBand.x * 1.35) : 0.0);
                        float shiftV = nearTop ? (uEraseBand.y * 1.35) : (nearBot ? (-uEraseBand.y * 1.35) : 0.0);
                        col = sampleScreen(uv + vec2(shiftU, shiftV));
                    }
                }
                gl_FragColor = col;
            }
        """

        // Full-screen quad: note OpenGL glReadPixels reads bottom-to-top, so we flip V (v=0 at bottom, v=1 at top)
        // to produce top-to-bottom row order matching standard Android Image/Bitmap layout!
        private val QUAD_DATA = floatArrayOf(
            // x,   y,    u,   v
            -1f, -1f,  0f,  0f,
             1f, -1f,  1f,  0f,
            -1f,  1f,  0f,  1f,
             1f,  1f,  1f,  1f
        )
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var oesTexId = 0
    private var fboId = 0
    private var fboTexId = 0
    private var fboW = 0
    private var fboH = 0

    private var aPosLoc = 0
    private var aUvLoc = 0
    private var uStMatrixLoc = 0
    private var uCropRectLoc = 0
    private var uEraseBoxLoc = 0
    private var uEraseBandLoc = 0
    private val stMatrix = FloatArray(16)

    private val quadBuf: FloatBuffer = ByteBuffer.allocateDirect(QUAD_DATA.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(QUAD_DATA); rewind()
        }

    lateinit var surfaceTexture: SurfaceTexture; private set
    lateinit var surface: Surface; private set

    init {
        initEgl()
        initGl()
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)

        val cfgAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, numCfg, 0)
        val cfg = configs[0] ?: throw IllegalStateException("No EGLConfig")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val pbAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, cfg, pbAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun initGl() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERT_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAG_SHADER)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)

        aPosLoc = GLES20.glGetAttribLocation(program, "aPos")
        aUvLoc = GLES20.glGetAttribLocation(program, "aUv")
        uStMatrixLoc = GLES20.glGetUniformLocation(program, "uStMatrix")
        uCropRectLoc = GLES20.glGetUniformLocation(program, "uCropRect")
        uEraseBoxLoc = GLES20.glGetUniformLocation(program, "uEraseBox")
        uEraseBandLoc = GLES20.glGetUniformLocation(program, "uEraseBand")

        val texs = IntArray(2)
        GLES20.glGenTextures(2, texs, 0)
        oesTexId = texs[0]
        fboTexId = texs[1]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val fbos = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        fboId = fbos[0]

        surfaceTexture = SurfaceTexture(oesTexId).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({ onFrameReady() }, callbackHandler)
        }
        surface = Surface(surfaceTexture)
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        return sh
    }

    private fun ensureFboSize(w: Int, h: Int) {
        if (fboW == w && fboH == h) return
        fboW = w
        fboH = h
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTexId, 0)
    }

    fun updateFrame() {
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(stMatrix)
    }

    /**
     * Render normalized screen region [u0, v0, u1, v1] into (outW x outH) RGBA ByteBuffer via GPU.
     * Output rows are ordered top-to-bottom (standard Android image layout).
     */
    fun readRegionRgba(
        u0: Float, v0: Float, u1: Float, v1: Float,
        outW: Int, outH: Int,
        outBuf: ByteBuffer,
        eraseNormBox: RectF? = null,
        eraseBandPx: Float = 14f
    ) {
        ensureFboSize(outW, outH)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform4f(uCropRectLoc, u0, v0, u1 - u0, v1 - v0)
        if (eraseNormBox != null && !eraseNormBox.isEmpty) {
            GLES20.glUniform4f(uEraseBoxLoc, eraseNormBox.left, eraseNormBox.top, eraseNormBox.right, eraseNormBox.bottom)
            GLES20.glUniform2f(uEraseBandLoc, eraseBandPx / width, eraseBandPx / height)
        } else {
            GLES20.glUniform4f(uEraseBoxLoc, 0f, 0f, -1f, 0f)
            GLES20.glUniform2f(uEraseBandLoc, 0f, 0f)
        }

        quadBuf.position(0)
        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf)

        quadBuf.position(2)
        GLES20.glEnableVertexAttribArray(aUvLoc)
        GLES20.glVertexAttribPointer(aUvLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        outBuf.clear()
        GLES20.glReadPixels(0, 0, outW, outH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, outBuf)
        outBuf.rewind()
    }

    fun release() {
        runCatching { surface.release() }
        runCatching { surfaceTexture.release() }
        if (fboId != 0) { GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0); fboId = 0 }
        if (oesTexId != 0) { GLES20.glDeleteTextures(2, intArrayOf(oesTexId, fboTexId), 0); oesTexId = 0; fboTexId = 0 }
        if (program != 0) { GLES20.glDeleteProgram(program); program = 0 }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }
}
