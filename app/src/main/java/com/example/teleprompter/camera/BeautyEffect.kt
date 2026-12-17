package com.example.teleprompter.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import androidx.core.util.Consumer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * 画面美化效果：同时作用于预览与录制视频（不会录进提词文字）。
 *
 * 通过 OpenGL 处理相机帧：
 * - 补光：Gamma 提亮暗部/中间调，高光软压缩避免过曝；
 * - 美颜：按肤色蒙版对皮肤区域做 3x3 高斯柔化 + 轻微提亮。
 *
 * 真实进光的曝光补偿由 CameraController 通过 CameraControl 叠加。
 */
class BeautyCameraEffect(
    processor: BeautySurfaceProcessor,
    onError: (Throwable) -> Unit
) : CameraEffect(
    CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
    processor.executor,
    processor,
    Consumer<Throwable> { throwable -> onError(throwable) }
)

/**
 * CameraX [SurfaceProcessor] 实现。
 * 内部使用独立 GL 线程 + EGL 上下文，把相机输入帧渲染到所有输出 Surface。
 */
class BeautySurfaceProcessor(
    private val onError: (Throwable) -> Unit
) : SurfaceProcessor, SurfaceTexture.OnFrameAvailableListener {

    private val glThread = HandlerThread("BeautyGl").apply { start() }
    private val handler = Handler(glThread.looper)

    val executor: Executor = Executor { command ->
        if (!handler.post(command)) {
            Log.w(TAG, "GL command dropped: handler stopped")
        }
    }

    @Volatile private var smoothness = DEFAULT_SMOOTH
    @Volatile private var brighten = DEFAULT_BRIGHTEN
    @Volatile private var released = false
    @Volatile private var prepared = false
    private var errorReported = false

    // 以下状态只在 GL 线程读写
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var tempSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var positionLoc = -1
    private var texCoordLoc = -1
    private var texMatrixLoc = -1
    private var samplerLoc = -1
    private var texelSizeLoc = -1
    private var smoothLoc = -1
    private var brightenLoc = -1
    private var inputWidth = 1
    private var inputHeight = 1
    private val outputs = LinkedHashMap<SurfaceOutput, OutputEntry>()
    private val textureMatrix = FloatArray(16)
    private val outputMatrix = FloatArray(16)

    private val vertexBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    )
    private val texCoordBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    )

    private class OutputEntry(
        val eglSurface: EGLSurface,
        val width: Int,
        val height: Int
    )

    /**
     * 在主线程同步预初始化 EGL/Shader；失败时返回 false，调用方可退化为无美颜相机。
     */
    fun prepare(): Boolean {
        if (released) return false
        if (prepared) return true
        val latch = CountDownLatch(1)
        var ok = false
        val posted = handler.post {
            try {
                ensureGlInitialized()
                ok = true
            } catch (t: Throwable) {
                Log.e(TAG, "OpenGL init failed", t)
                releaseGl()
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return false
        val finished = latch.await(5, TimeUnit.SECONDS)
        prepared = finished && ok
        return prepared
    }

    fun setParams(smooth: Float, bright: Float) {
        smoothness = smooth.coerceIn(0f, 1f)
        brighten = bright.coerceIn(0f, 1f)
    }

    fun release() {
        if (released) return
        released = true
        prepared = false
        val posted = handler.post {
            try {
                releaseGl()
            } catch (t: Throwable) {
                Log.w(TAG, "releaseGl failed", t)
            } finally {
                glThread.quitSafely()
            }
        }
        if (!posted) {
            glThread.quitSafely()
        }
    }

    private fun reportError(t: Throwable) {
        if (!errorReported) {
            errorReported = true
            Log.e(TAG, "Beauty effect error", t)
            onError(t)
        }
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (released) {
            request.willNotProvideSurface()
            return
        }
        try {
            ensureGlInitialized()
            val width = request.resolution.width.coerceAtLeast(1)
            val height = request.resolution.height.coerceAtLeast(1)
            inputWidth = width
            inputHeight = height
            val texture = SurfaceTexture(textureId)
            texture.setDefaultBufferSize(width, height)
            val surface = Surface(texture)
            texture.setOnFrameAvailableListener(this, handler)
            request.provideSurface(surface, executor, Consumer {
                texture.setOnFrameAvailableListener(null)
                texture.release()
                surface.release()
            })
        } catch (t: Throwable) {
            reportError(t)
            request.willNotProvideSurface()
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released) {
            surfaceOutput.close()
            return
        }
        try {
            ensureGlInitialized()
            val config = eglConfig ?: throw IllegalStateException("EGL config missing")
            val surface = surfaceOutput.getSurface(executor, Consumer {
                removeOutput(surfaceOutput)
            })
            val eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay,
                config,
                surface,
                intArrayOf(EGL14.EGL_NONE),
                0
            )
            if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
                throw IllegalStateException(
                    "eglCreateWindowSurface failed: 0x" +
                        Integer.toHexString(EGL14.eglGetError())
                )
            }
            val size = surfaceOutput.size
            outputs[surfaceOutput] = OutputEntry(
                eglSurface,
                size.width.coerceAtLeast(1),
                size.height.coerceAtLeast(1)
            )
        } catch (t: Throwable) {
            reportError(t)
            surfaceOutput.close()
        }
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture) {
        if (released) return
        try {
            surfaceTexture.updateTexImage()
            if (outputs.isEmpty()) return
            surfaceTexture.getTransformMatrix(textureMatrix)
            drawFrame(surfaceTexture.timestamp)
        } catch (t: Throwable) {
            reportError(t)
        }
    }

    private fun removeOutput(surfaceOutput: SurfaceOutput) {
        val entry = outputs.remove(surfaceOutput) ?: return
        try {
            if (currentEglSurface == entry.eglSurface) {
                makeCurrent(tempSurface)
            }
            EGL14.eglDestroySurface(eglDisplay, entry.eglSurface)
        } catch (t: Throwable) {
            Log.w(TAG, "destroy output surface failed", t)
        }
        try {
            surfaceOutput.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close output failed", t)
        }
    }

    private fun ensureGlInitialized() {
        if (eglContext != EGL14.EGL_NO_CONTEXT && program != 0) return
        try {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) {
                throw IllegalStateException("eglGetDisplay failed")
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                throw IllegalStateException("eglInitialize failed")
            }
            eglDisplay = display
            val config = chooseConfig(display)
            eglConfig = config

            val context = EGL14.eglCreateContext(
                display,
                config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0
            )
            if (context == null || context == EGL14.EGL_NO_CONTEXT) {
                throw IllegalStateException(
                    "eglCreateContext failed: 0x" + Integer.toHexString(EGL14.eglGetError())
                )
            }
            eglContext = context

            val pbuffer = EGL14.eglCreatePbufferSurface(
                display,
                config,
                intArrayOf(
                    EGL14.EGL_WIDTH, 1,
                    EGL14.EGL_HEIGHT, 1,
                    EGL14.EGL_NONE
                ),
                0
            )
            if (pbuffer == null || pbuffer == EGL14.EGL_NO_SURFACE) {
                throw IllegalStateException(
                    "eglCreatePbufferSurface failed: 0x" +
                        Integer.toHexString(EGL14.eglGetError())
                )
            }
            tempSurface = pbuffer
            makeCurrent(tempSurface)
            createProgram()
            createTexture()
        } catch (t: Throwable) {
            releaseGl()
            throw t
        }
    }

    private fun chooseConfig(display: EGLDisplay): EGLConfig {
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        // 优先带 EGL_RECORDABLE_ANDROID，保证输出可被硬编码器消费
        val recordableAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        if (EGL14.eglChooseConfig(display, recordableAttribs, 0, configs, 0, 1, count, 0) &&
            count[0] > 0 && configs[0] != null
        ) {
            return configs[0]!!
        }
        val fallbackAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        if (EGL14.eglChooseConfig(display, fallbackAttribs, 0, configs, 0, 1, count, 0) &&
            count[0] > 0 && configs[0] != null
        ) {
            return configs[0]!!
        }
        throw IllegalStateException("No suitable EGL config")
    }

    private fun makeCurrent(surface: EGLSurface) {
        if (currentEglSurface == surface) return
        if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) {
            throw IllegalStateException(
                "eglMakeCurrent failed: 0x" + Integer.toHexString(EGL14.eglGetError())
            )
        }
        currentEglSurface = surface
    }

    private fun createProgram() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val p = GLES20.glCreateProgram()
        if (p == 0) {
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            throw IllegalStateException("glCreateProgram failed")
        }
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            throw IllegalStateException("Shader program link failed: $log")
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        program = p

        positionLoc = GLES20.glGetAttribLocation(p, "aPosition")
        texCoordLoc = GLES20.glGetAttribLocation(p, "aTextureCoord")
        texMatrixLoc = GLES20.glGetUniformLocation(p, "uTexMatrix")
        samplerLoc = GLES20.glGetUniformLocation(p, "sTexture")
        texelSizeLoc = GLES20.glGetUniformLocation(p, "uTexelSize")
        smoothLoc = GLES20.glGetUniformLocation(p, "uSmooth")
        brightenLoc = GLES20.glGetUniformLocation(p, "uBrighten")
        if (positionLoc < 0 || texCoordLoc < 0 || texMatrixLoc < 0 || samplerLoc < 0 ||
            texelSizeLoc < 0 || smoothLoc < 0 || brightenLoc < 0
        ) {
            throw IllegalStateException("Shader location missing")
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw IllegalStateException("glCreateShader failed")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed: $log")
        }
        return shader
    }

    private fun createTexture() {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        if (ids[0] == 0) throw IllegalStateException("glGenTextures failed")
        textureId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
    }

    private fun drawFrame(timestampNs: Long) {
        val display = eglDisplay
        val context = eglContext
        val p = program
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT || p == 0) return

        GLES20.glUseProgram(p)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(samplerLoc, 0)
        GLES20.glUniform2f(texelSizeLoc, 1f / inputWidth, 1f / inputHeight)
        GLES20.glUniform1f(smoothLoc, smoothness)
        GLES20.glUniform1f(brightenLoc, brighten)
        GLES20.glEnableVertexAttribArray(positionLoc)
        GLES20.glVertexAttribPointer(positionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(texCoordLoc)
        GLES20.glVertexAttribPointer(texCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        for ((surfaceOutput, entry) in outputs) {
            surfaceOutput.updateTransformMatrix(outputMatrix, textureMatrix)
            GLES20.glUniformMatrix4fv(texMatrixLoc, 1, false, outputMatrix, 0)
            if (currentEglSurface != entry.eglSurface) {
                if (!EGL14.eglMakeCurrent(
                        display,
                        entry.eglSurface,
                        entry.eglSurface,
                        context
                    )
                ) {
                    Log.w(TAG, "eglMakeCurrent output failed")
                    continue
                }
                currentEglSurface = entry.eglSurface
            }
            GLES20.glViewport(0, 0, entry.width, entry.height)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGLExt.eglPresentationTimeANDROID(display, entry.eglSurface, timestampNs)
            EGL14.eglSwapBuffers(display, entry.eglSurface)
        }
    }

    private fun releaseGl() {
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (eglContext != EGL14.EGL_NO_CONTEXT && tempSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(
                        eglDisplay, tempSurface, tempSurface, eglContext
                    )
                }
                if (textureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                }
                if (program != 0) {
                    GLES20.glDeleteProgram(program)
                }
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                for ((output, entry) in outputs) {
                    try {
                        EGL14.eglDestroySurface(eglDisplay, entry.eglSurface)
                    } catch (_: Throwable) {
                    }
                    try {
                        output.close()
                    } catch (_: Throwable) {
                    }
                }
                outputs.clear()
                if (tempSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, tempSurface)
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                }
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "releaseGl error", t)
        } finally {
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglConfig = null
            tempSurface = EGL14.EGL_NO_SURFACE
            currentEglSurface = EGL14.EGL_NO_SURFACE
            program = 0
            textureId = 0
            positionLoc = -1
            texCoordLoc = -1
            texMatrixLoc = -1
            samplerLoc = -1
            texelSizeLoc = -1
            smoothLoc = -1
            brightenLoc = -1
            outputs.clear()
        }
    }

    companion object {
        private const val TAG = "BeautySurfaceProcessor"
        const val DEFAULT_SMOOTH = 0.30f
        const val DEFAULT_BRIGHTEN = 0.35f
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX_SHADER = """
uniform mat4 uTexMatrix;
attribute vec4 aPosition;
attribute vec4 aTextureCoord;
varying vec2 vTextureCoord;
void main() {
    gl_Position = aPosition;
    vTextureCoord = (uTexMatrix * aTextureCoord).xy;
}
"""

        private const val FRAGMENT_SHADER = """
#extension GL_OES_EGL_image_external : require
precision highp float;
varying vec2 vTextureCoord;
uniform samplerExternalOES sTexture;
uniform vec2 uTexelSize;
uniform float uSmooth;
uniform float uBrighten;

void main() {
    vec4 src = texture2D(sTexture, vTextureCoord);
    vec3 c = src.rgb;

    // 美颜：只在肤色区域做柔化，并轻微提亮皮肤
    float y = dot(c, vec3(0.299, 0.587, 0.114));
    float cb = 0.564 * (c.b - y) + 0.5;
    float cr = 0.713 * (c.r - y) + 0.5;
    float mCb = smoothstep(0.29, 0.35, cb) * (1.0 - smoothstep(0.50, 0.56, cb));
    float mCr = smoothstep(0.49, 0.54, cr) * (1.0 - smoothstep(0.69, 0.75, cr));
    float mY = smoothstep(0.10, 0.22, y);
    float skin = clamp(mCb * mCr * mY, 0.0, 1.0);

    vec2 px = uTexelSize * (1.0 + 2.0 * uSmooth);
    vec3 blur = c * 4.0;
    blur += texture2D(sTexture, vTextureCoord + vec2(px.x, 0.0)).rgb * 2.0;
    blur += texture2D(sTexture, vTextureCoord - vec2(px.x, 0.0)).rgb * 2.0;
    blur += texture2D(sTexture, vTextureCoord + vec2(0.0, px.y)).rgb * 2.0;
    blur += texture2D(sTexture, vTextureCoord - vec2(0.0, px.y)).rgb * 2.0;
    blur += texture2D(sTexture, vTextureCoord + px).rgb;
    blur += texture2D(sTexture, vTextureCoord - px).rgb;
    blur += texture2D(sTexture, vTextureCoord + vec2(px.x, -px.y)).rgb;
    blur += texture2D(sTexture, vTextureCoord + vec2(-px.x, px.y)).rgb;
    blur /= 16.0;

    c = mix(c, blur, skin * uSmooth * 0.85);
    c = mix(c, vec3(1.0) - pow(max(vec3(1.0) - c, 0.0), vec3(1.2)), skin * uSmooth * 0.25);

    // 补光：提升暗部与中间调，同时保护高光不过曝
    float gamma = 1.0 + uBrighten * 1.1;
    c = vec3(1.0) - pow(max(vec3(1.0) - c, 0.0), vec3(gamma));
    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""

        private fun createFloatBuffer(data: FloatArray): FloatBuffer {
            val buffer = ByteBuffer
                .allocateDirect(data.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            buffer.put(data).position(0)
            return buffer
        }
    }
}
