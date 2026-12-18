package com.dsh.cinemonitor.render

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.view.Surface

/**
 * 最小 EGL 封装（OpenGL ES 3.0）。所有调用必须在渲染线程（持有 EGL 上下文锁）执行。
 *
 * 生命周期：
 * - [init]：创建 display / config（RGBA8888，支持 WINDOW+PBUFFER）/ ES3 context / 1×1 pbuffer，
 *   在无窗口 Surface 时也能用 pbuffer 作为当前 surface 编译着色器与创建纹理；
 * - [createWindowSurface]：绑定 SurfaceView 的 Surface 并 makeCurrent；
 * - [destroyWindow]：切回 pbuffer 后销毁窗口 EGLSurface（保留 context 与 GL 资源）；
 * - [destroy]：彻底释放（release 时调用）。
 */
internal class EglEnv {
    var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private set
    var context: EGLContext = EGL14.EGL_NO_CONTEXT
        private set
    private var config: EGLConfig? = null
    var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private set
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    var hasWindow: Boolean = false
        private set
    var width: Int = 0
        private set
    var height: Int = 0
        private set
    var initialized: Boolean = false
        private set

    /** 初始化 EGL 并 makeCurrent 到 1×1 pbuffer；成功返回 null，失败返回错误描述。 */
    fun init(): String? {
        destroy()
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return "eglGetDisplay 失败"
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            val err = EGL14.eglGetError()
            destroy()
            return "eglInitialize 失败 (0x${Integer.toHexString(err)})"
        }
        val cfgAttrs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, 0,
            EGL14.EGL_STENCIL_SIZE, 0,
            EGL14.EGL_NONE,
        )
        val numConfigs = IntArray(1)
        val configs = arrayOfNulls<EGLConfig>(1)
        if (!EGL14.eglChooseConfig(display, cfgAttrs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] < 1 || configs[0] == null) {
            val err = EGL14.eglGetError()
            destroy()
            return "eglChooseConfig 失败 (0x${Integer.toHexString(err)})"
        }
        config = configs[0]
        val ctxAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) {
            val err = EGL14.eglGetError()
            destroy()
            return "eglCreateContext(ES3) 失败 (0x${Integer.toHexString(err)})"
        }
        val pbAttrs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, pbAttrs, 0)
        if (pbuffer == EGL14.EGL_NO_SURFACE) {
            val err = EGL14.eglGetError()
            destroy()
            return "eglCreatePbufferSurface 失败 (0x${Integer.toHexString(err)})"
        }
        if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            val err = EGL14.eglGetError()
            destroy()
            return "eglMakeCurrent(pbuffer) 失败 (0x${Integer.toHexString(err)})"
        }
        initialized = true
        return null
    }

    /** 创建/替换窗口 Surface 并 makeCurrent；成功返回 null，失败返回错误描述。 */
    fun createWindowSurface(surface: Surface, w: Int, h: Int): String? {
        if (!initialized) return "EGL 未初始化"
        destroyWindow()
        val attrs = intArrayOf(EGL14.EGL_NONE)
        val s = EGL14.eglCreateWindowSurface(display, config, surface, attrs, 0)
        if (s == EGL14.EGL_NO_SURFACE) {
            val err = EGL14.eglGetError()
            return "eglCreateWindowSurface 失败 (0x${Integer.toHexString(err)})"
        }
        if (!EGL14.eglMakeCurrent(display, s, s, context)) {
            val err = EGL14.eglGetError()
            EGL14.eglDestroySurface(display, s)
            makeCurrentOffscreen()
            return "eglMakeCurrent(window) 失败 (0x${Integer.toHexString(err)})"
        }
        EGL14.eglSwapInterval(display, 1)
        windowSurface = s
        hasWindow = true
        width = w.coerceAtLeast(1)
        height = h.coerceAtLeast(1)
        return null
    }

    fun updateSize(w: Int, h: Int) {
        width = w.coerceAtLeast(1)
        height = h.coerceAtLeast(1)
    }

    /** 销毁窗口 EGLSurface（先切回 pbuffer 保持上下文 current）。 */
    fun destroyWindow() {
        if (hasWindow) {
            if (context != EGL14.EGL_NO_CONTEXT && pbuffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            }
            if (display != EGL14.EGL_NO_DISPLAY && windowSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, windowSurface)
            }
            windowSurface = EGL14.EGL_NO_SURFACE
            hasWindow = false
        }
    }

    fun makeCurrentOffscreen(): Boolean {
        if (!initialized) return false
        return EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
    }

    /** 返回 EGL14.EGL_SUCCESS 或 eglGetError() 错误码。 */
    fun swapBuffers(): Int {
        if (!hasWindow) return EGL14.EGL_BAD_SURFACE
        if (EGL14.eglSwapBuffers(display, windowSurface)) return EGL14.EGL_SUCCESS
        return EGL14.eglGetError()
    }

    fun destroy() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (windowSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, windowSurface)
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        config = null
        windowSurface = EGL14.EGL_NO_SURFACE
        pbuffer = EGL14.EGL_NO_SURFACE
        hasWindow = false
        initialized = false
    }

    companion object {
        /** EGL_OPENGL_ES3_BIT_KHR / EGL_OPENGL_ES3_BIT */
        const val EGL_OPENGL_ES3_BIT = 0x0040
    }
}
