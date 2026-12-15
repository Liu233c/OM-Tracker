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
import android.opengl.GLES30
import android.os.Handler
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * OpenGL ES 3.0 headless SurfaceTexture zero-copy screen capture with Dual-PBO async readback
 * (with automatic GLES 2.0 fallback):
 * - VirtualDisplay renders directly into GPU external texture (zero full-screen CPU copy).
 * - Fragment shader performs hardware bilinear crop + localized green/yellow/red bracket erasure.
 * - Dual Pixel Buffer Objects (PBOs) eliminate Adreno glReadPixels stalls and feed directly into
 *   ARM64 NEON JNI via glMapBufferRange (zero intermediate ByteArray/FloatArray copies).
 * All methods MUST be called on the VisionTrack thread (single-thread EGL context).
 */
class GpuFrameCapture(
    val width: Int,
    val height: Int,
    private val callbackHandler: Handler,
    private val onFrameReady: () -> Unit
) {
    data class PboMeta(
        var cx: Float = 0f,
        var cy: Float = 0f,
        var cropW: Float = 0f,
        var cropH: Float = 0f,
        var valid: Boolean = false
    )

    companion object {
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x00000040

        private const val VERT_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aUv;
            uniform bool uRotateClockwise;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = uRotateClockwise ? vec2(aUv.y, 1.0 - aUv.x) : aUv;
            }
        """

        // Hardware bilinear crop + localized in-shader self-feedback bracket erasure
        private const val FRAG_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform mat4 uStMatrix;
            uniform vec4 uCropRect;    // (u0, v0, u1-u0, v1-v0) in [0..1] top-down screen UV
            uniform vec4 uEraseBox;    // (l, t, r, b) in [0..1] top-down screen UV; z <= 0 disables erase
            uniform vec2 uEraseBand;   // (bandU, bandV)
            uniform vec2 uAfStep;      // (~5.5px / screenSize) for thin system-camera AF box erasure
            varying vec2 vUv;

            bool isBracketColor(vec3 c) {
                bool isGreen  = (c.g > 0.64 && (c.g - c.r) > 0.21 && (c.g - c.b) > 0.17);
                bool isYellow = (c.r > 0.84 && c.g > 0.70 && c.b < 0.22);
                bool isRed    = (c.r > 0.84 && c.g < 0.43 && c.b < 0.43);
                return isGreen || isYellow || isRed;
            }

            bool isCamAfColor(vec3 c) {
                bool isWhite = (c.r > 0.86 && c.g > 0.86 && c.b > 0.86);
                bool isAfYellow = (c.r > 0.84 && c.g > 0.68 && c.b < 0.32);
                return isWhite || isAfYellow;
            }

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            vec4 sampleScreen(vec2 sUv) {
                vec2 clamped = clamp(sUv, vec2(0.0), vec2(1.0));
                vec2 texUv = (uStMatrix * vec4(clamped.x, 1.0 - clamped.y, 0.0, 1.0)).xy;
                return texture2D(uTex, texUv);
            }

            void main() {
                vec2 uv = clamp(uCropRect.xy + vUv * uCropRect.zw, vec2(0.0), vec2(1.0));
                vec4 col = sampleScreen(uv);
                bool erased = false;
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
                        erased = true;
                    }
                }
                // Surgically erase thin white/yellow system-camera AF brackets (1D ridge check preserves solid white objects!)
                if (!erased && isCamAfColor(col.rgb)) {
                    float cL = luma(col.rgb);
                    vec4 up = sampleScreen(uv - vec2(0.0, uAfStep.y));
                    vec4 dn = sampleScreen(uv + vec2(0.0, uAfStep.y));
                    // A focus bracket is a continuous line. Keep bright strokes on
                    // a small moving subject unless the ridge extends both ways.
                    if (cL - max(luma(up.rgb), luma(dn.rgb)) > 0.20 &&
                        isCamAfColor(sampleScreen(uv - vec2(2.0 * uAfStep.x, 0.0)).rgb) &&
                        isCamAfColor(sampleScreen(uv + vec2(2.0 * uAfStep.x, 0.0)).rgb)) {
                        col = 0.5 * (up + dn);
                    } else {
                        vec4 lt = sampleScreen(uv - vec2(uAfStep.x, 0.0));
                        vec4 rt = sampleScreen(uv + vec2(uAfStep.x, 0.0));
                        if (cL - max(luma(lt.rgb), luma(rt.rgb)) > 0.20 &&
                            isCamAfColor(sampleScreen(uv - vec2(0.0, 2.0 * uAfStep.y)).rgb) &&
                            isCamAfColor(sampleScreen(uv + vec2(0.0, 2.0 * uAfStep.y)).rgb)) {
                            col = 0.5 * (lt + rt);
                        }
                    }
                }
                gl_FragColor = col;
            }
        """

        // Full-screen quad: OpenGL glReadPixels reads bottom-to-top, so v=0 at bottom produces
        // top-to-bottom row order matching standard Android Image/Bitmap layout.
        private val QUAD_DATA = floatArrayOf(
            -1f, -1f,  0f,  0f,
             1f, -1f,  1f,  0f,
            -1f,  1f,  0f,  1f,
             1f,  1f,  1f,  1f
        )
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    var isGles3: Boolean = false; private set

    private var program = 0
    private var oesTexId = 0
    private var fboId = 0
    private var fboTexId = 0
    private var fboW = 0
    private var fboH = 0

    // Dual PBO ring for zero-stall GLES 3.0 readback
    private val pboIds = IntArray(2)
    private var pboW = 0
    private var pboH = 0
    private var pboWriteIdx = 0
    private val pboMeta = arrayOf(PboMeta(), PboMeta())
    private var lastPboIssueNs = 0L

    private var aPosLoc = 0
    private var aUvLoc = 0
    private var uStMatrixLoc = 0
    private var uCropRectLoc = 0
    private var uRotateClockwiseLoc = 0
    private var uEraseBoxLoc = 0
    private var uEraseBandLoc = 0
    private var uAfStepLoc = 0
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

        // Prefer GLES 3.0 for Dual-PBO async readback; fall back cleanly to GLES 2.0
        val cfg3 = chooseConfig(EGL_OPENGL_ES3_BIT_KHR)
        val cfg = if (cfg3 != null) {
            val ctx3 = EGL14.eglCreateContext(
                eglDisplay, cfg3, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
            )
            if (ctx3 != null && ctx3 != EGL14.EGL_NO_CONTEXT) {
                eglContext = ctx3
                isGles3 = true
                cfg3
            } else {
                null
            }
        } else {
            null
        } ?: run {
            val cfg2 = chooseConfig(EGL14.EGL_OPENGL_ES2_BIT) ?: throw IllegalStateException("No EGLConfig")
            eglContext = EGL14.eglCreateContext(
                eglDisplay, cfg2, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            isGles3 = false
            cfg2
        }

        val pbAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, cfg, pbAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun chooseConfig(renderableBit: Int): EGLConfig? {
        val cfgAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, renderableBit,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        return if (EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, numCfg, 0) && numCfg[0] > 0) {
            configs[0]
        } else {
            null
        }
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
        uRotateClockwiseLoc = GLES20.glGetUniformLocation(program, "uRotateClockwise")
        uEraseBoxLoc = GLES20.glGetUniformLocation(program, "uEraseBox")
        uEraseBandLoc = GLES20.glGetUniformLocation(program, "uEraseBand")
        uAfStepLoc = GLES20.glGetUniformLocation(program, "uAfStep")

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

        if (isGles3) {
            GLES30.glGenBuffers(2, pboIds, 0)
        }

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
        // Viewport and glReadPixels already use the requested sub-rectangle.
        // Reuse storage when alternating a small guide patch and a model input.
        if (fboW >= w && fboH >= h) return
        fboW = maxOf(fboW, w)
        fboH = maxOf(fboH, h)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, fboW, fboH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTexId, 0)
    }

    private fun ensurePboSize(w: Int, h: Int) {
        if (pboW == w && pboH == h) return
        pboW = w
        pboH = h
        val bytes = w * h * 4
        for (i in 0 until 2) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[i])
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, bytes, null, GLES30.GL_STREAM_READ)
            pboMeta[i].valid = false
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        pboWriteIdx = 0
        lastPboIssueNs = 0L
    }

    fun resetPbo() {
        pboMeta[0].valid = false
        pboMeta[1].valid = false
        lastPboIssueNs = 0L
    }

    fun updateFrame() {
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(stMatrix)
    }

    private fun renderCropToFbo(
        u0: Float, v0: Float, u1: Float, v1: Float,
        outW: Int, outH: Int,
        eraseNormBox: RectF?, eraseBandPx: Float,
        rotateClockwise: Boolean = false
    ) {
        ensureFboSize(outW, outH)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

        GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glUniform4f(uCropRectLoc, u0, v0, u1 - u0, v1 - v0)
        GLES20.glUniform1i(uRotateClockwiseLoc, if (rotateClockwise) 1 else 0)
        GLES20.glUniform2f(uAfStepLoc, 5.5f / width, 5.5f / height)
        if (eraseNormBox != null && !eraseNormBox.isEmpty) {
            GLES20.glUniform4f(uEraseBoxLoc, eraseNormBox.left, eraseNormBox.top, eraseNormBox.right, eraseNormBox.bottom)
            val shorter = minOf(eraseNormBox.width() * width, eraseNormBox.height() * height)
            val band = minOf(eraseBandPx, maxOf(4f, shorter * .15f))
            GLES20.glUniform2f(uEraseBandLoc, band / width, band / height)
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
    }

    /**
     * Synchronous one-shot readback into caller Direct ByteBuffer (for init, Z-template, async snapshot).
     */
    fun readRegionRgba(
        u0: Float, v0: Float, u1: Float, v1: Float,
        outW: Int, outH: Int,
        outBuf: ByteBuffer,
        eraseNormBox: RectF? = null,
        eraseBandPx: Float = 14f,
        rotateClockwise: Boolean = false
    ) {
        renderCropToFbo(u0, v0, u1, v1, outW, outH, eraseNormBox, eraseBandPx, rotateClockwise)
        if (isGles3) GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        outBuf.clear()
        GLES20.glReadPixels(0, 0, outW, outH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, outBuf)
        outBuf.rewind()
    }

    /**
     * Dual-PBO hot-path tracking crop readback:
     * - When running at high FPS (allowPipeline=true & prev frame <= 24ms old), overlaps current GPU DMA
     *   with reading the already-completed alternate PBO (zero GPU pipeline stall!).
     * - When pacing at 30fps or priming the first frame, alternates PBO slots and maps immediately
     *   so there is zero extra frame latency while still avoiding buffer-in-use hazards & extra copies.
     * Invokes [consumer] with the mapped Direct ByteBuffer and the exact (cx, cy, cropSize) that produced it.
     */
    fun readTrackingPatchPbo(
        cx: Float, cy: Float, cropSize: Float,
        outSize: Int,
        eraseNormBox: RectF?,
        eraseBandPx: Float,
        allowPipeline: Boolean,
        fallbackBuf: ByteBuffer,
        consumer: (rgbaBuf: ByteBuffer, metaCx: Float, metaCy: Float, metaCropSize: Float) -> Unit
    ) {
        readTrackingPatchPboRect(
            cx, cy, cropSize, cropSize, outSize, eraseNormBox, eraseBandPx, allowPipeline, fallbackBuf
        ) { rgbaBuf, metaCx, metaCy, metaCropW, _ ->
            consumer(rgbaBuf, metaCx, metaCy, metaCropW)
        }
    }

    /**
     * Rectangular Dual-PBO hot-path tracking crop readback (used by FEAR-XS and square trackers).
     */
    fun readTrackingPatchPboRect(
        cx: Float, cy: Float, cropW: Float, cropH: Float,
        outSize: Int,
        eraseNormBox: RectF?,
        eraseBandPx: Float,
        allowPipeline: Boolean,
        fallbackBuf: ByteBuffer,
        consumer: (rgbaBuf: ByteBuffer, metaCx: Float, metaCy: Float, metaCropW: Float, metaCropH: Float) -> Unit
    ) {
        val invW = 1f / width
        val invH = 1f / height
        val halfW = cropW * 0.5f
        val halfH = cropH * 0.5f
        val u0 = (cx - halfW) * invW
        val v0 = (cy - halfH) * invH
        val u1 = (cx + halfW) * invW
        val v1 = (cy + halfH) * invH

        if (!isGles3 || pboIds[0] == 0) {
            readRegionRgba(u0, v0, u1, v1, outSize, outSize, fallbackBuf, eraseNormBox, eraseBandPx)
            consumer(fallbackBuf, cx, cy, cropW, cropH)
            return
        }

        ensurePboSize(outSize, outSize)
        val bytes = outSize * outSize * 4
        val nowNs = System.nanoTime()
        val readIdx = 1 - pboWriteIdx
        val canOverlap = allowPipeline && pboMeta[readIdx].valid &&
            lastPboIssueNs != 0L && (nowNs - lastPboIssueNs) <= 24_000_000L

        // 1. Render current crop into FBO and kick off async GPU DMA into pboIds[pboWriteIdx]
        renderCropToFbo(u0, v0, u1, v1, outSize, outSize, eraseNormBox, eraseBandPx)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[pboWriteIdx])
        GLES30.glReadPixels(0, 0, outSize, outSize, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
        pboMeta[pboWriteIdx].apply {
            this.cx = cx
            this.cy = cy
            this.cropW = cropW
            this.cropH = cropH
            this.valid = true
        }
        lastPboIssueNs = nowNs

        // 2. Choose which PBO to map: previous ready slot (zero-stall overlap) or current slot (zero-latency)
        val mapIdx = if (canOverlap) readIdx else pboWriteIdx
        if (!canOverlap) {
            pboMeta[readIdx].valid = false
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pboIds[mapIdx])
        val mapped = GLES30.glMapBufferRange(
            GLES30.GL_PIXEL_PACK_BUFFER, 0, bytes, GLES30.GL_MAP_READ_BIT
        ) as? ByteBuffer
        if (mapped != null) {
            val m = pboMeta[mapIdx]
            consumer(mapped, m.cx, m.cy, m.cropW, m.cropH)
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        } else {
            // Defensive fallback if GPU driver refuses mapping
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            fallbackBuf.clear()
            GLES20.glReadPixels(0, 0, outSize, outSize, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, fallbackBuf)
            fallbackBuf.rewind()
            consumer(fallbackBuf, cx, cy, cropW, cropH)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        pboWriteIdx = 1 - pboWriteIdx
    }

    fun release() {
        runCatching { surface.release() }
        runCatching { surfaceTexture.release() }
        if (isGles3 && pboIds[0] != 0) {
            GLES30.glDeleteBuffers(2, pboIds, 0)
            pboIds[0] = 0; pboIds[1] = 0
        }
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
