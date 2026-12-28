package app.virtola

import android.graphics.Rect
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Draws the X screen with OpenGL ES 3; the GPU turns BGRX into RGB and
 * scales the picture into place. With a [screen] in a hardware buffer, the
 * texture is that buffer and nothing needs uploading ([needsUpload] false).
 * Otherwise only rectangles that changed travel, straight from the mapped
 * framebuffer into a texture (no copy on the CPU).
 *
 * Not thread-safe: create, use and close it on one thread.
 */
class DesktopGl(
    private val width: Int,
    private val height: Int,
    private val screen: HardwareScreen? = null,
) : AutoCloseable {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: EGLContext
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var rectUniform = 0
    private var sourceUniform = 0
    private var texture = 0
    /** EGLImage of [screen] while the texture shows it, else 0. */
    private var image = 0L
    /** The texture holds nothing yet, or lost track of the screen. */
    private var stale = true

    init {
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "No OpenGL ES 3 config"
        }
        config = configs[0]!!
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
    }

    val hasSurface get() = surface != EGL14.EGL_NO_SURFACE

    /** Whether [upload] has to bring changes; known once a surface is attached. */
    val needsUpload get() = image == 0L

    /** Draws into [target] from now on; the texture survives a new surface. */
    fun attach(target: Surface) {
        detach()
        surface = EGL14.eglCreateWindowSurface(display, config, target, intArrayOf(EGL14.EGL_NONE), 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
        if (program == 0) setup()
    }

    /** Lets go of the surface, which Android is about to destroy. */
    fun detach() {
        if (!hasSurface) return
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
        surface = EGL14.EGL_NO_SURFACE
    }

    /** Takes [changed] (screen pixels) from [pixels]; everything the first time. */
    fun upload(pixels: ByteBuffer, changed: Rect) {
        val r = if (stale) Rect(0, 0, width, height) else Rect(changed)
        if (!r.intersect(0, 0, width, height)) return
        val start = pixels.duplicate().apply { position((r.top * width + r.left) * 4) }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, width)
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D, 0, r.left, r.top, r.width(), r.height(),
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, start,
        )
        stale = false
    }

    /**
     * Draws [src] (screen pixels; all of it if null) at [dst] (view pixels)
     * on black; [swap] shows it.
     */
    fun draw(dst: Rect, src: Rect? = null) {
        val size = IntArray(2)
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_WIDTH, size, 0)
        EGL14.eglQuerySurface(display, surface, EGL14.EGL_HEIGHT, size, 1)
        val vw = size[0].toFloat()
        val vh = size[1].toFloat()
        GLES30.glViewport(0, 0, size[0], size[1])
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (vw > 0 && vh > 0 && !dst.isEmpty) {
            val s = src ?: Rect(0, 0, width, height)
            GLES30.glUniform4f(
                sourceUniform,
                s.left.toFloat() / width, s.top.toFloat() / height,
                s.right.toFloat() / width, s.bottom.toFloat() / height,
            )
            GLES30.glUniform4f(
                rectUniform,
                dst.left / vw * 2 - 1, 1 - dst.top / vh * 2,
                dst.right / vw * 2 - 1, 1 - dst.bottom / vh * 2,
            )
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
    }

    /** Hands the frame to the display; false if the surface is gone. */
    fun swap(): Boolean = EGL14.eglSwapBuffers(display, surface)

    override fun close() {
        // The EGLImage belongs to the display, not the context, and the native
        // side finds the display through the current context: it has to be
        // current to free it, with the surface or, once that is gone, without.
        val current = hasSurface ||
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, context)
        if (current) {
            if (image != 0L) HardwareScreen.destroyImage(image)
            if (texture != 0) GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
            if (program != 0) GLES30.glDeleteProgram(program)
        } else if (image != 0L) {
            android.util.Log.w("VirtolaDesktop", "Cannot free the screen's EGLImage: no surfaceless context")
        }
        image = 0L
        texture = 0
        program = 0
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        detach()
        EGL14.eglDestroyContext(display, context)
    }

    private fun setup() {
        program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, shader(GLES30.GL_VERTEX_SHADER, VERTEX))
        GLES30.glAttachShader(program, shader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES30.glLinkProgram(program)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Link failed: ${GLES30.glGetProgramInfoLog(program)}" }
        GLES30.glUseProgram(program)
        rectUniform = GLES30.glGetUniformLocation(program, "rect")
        sourceUniform = GLES30.glGetUniformLocation(program, "source")

        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        texture = ids[0]
        image = screen?.let { HardwareScreen.bindTexture(it.buffer, texture) } ?: 0L
        if (screen != null && image == 0L) android.util.Log.w("VirtolaDesktop", "Cannot sample the screen buffer; uploading")
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        if (image == 0L) GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, width, height)
        for ((name, value) in listOf(
            GLES30.GL_TEXTURE_MIN_FILTER to GLES30.GL_LINEAR,
            GLES30.GL_TEXTURE_MAG_FILTER to GLES30.GL_LINEAR,
            GLES30.GL_TEXTURE_WRAP_S to GLES30.GL_CLAMP_TO_EDGE,
            GLES30.GL_TEXTURE_WRAP_T to GLES30.GL_CLAMP_TO_EDGE,
        )) GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, name, value)
        stale = true
    }

    private fun shader(type: Int, source: String): Int {
        val id = GLES30.glCreateShader(type)
        GLES30.glShaderSource(id, source)
        GLES30.glCompileShader(id)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "Shader failed: ${GLES30.glGetShaderInfoLog(id)}" }
        return id
    }

    private companion object {
        /**
         * A strip of four corners spanning [rect] (left, top, right, bottom in
         * clip space), showing [source] of the texture (the same, 0 to 1).
         */
        const val VERTEX = """#version 300 es
uniform vec4 rect;
uniform vec4 source;
out vec2 uv;
void main() {
    vec2 corner = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
    uv = mix(source.xy, source.zw, corner);
    gl_Position = vec4(mix(rect.xy, rect.zw, corner), 0.0, 1.0);
}"""

        /** The framebuffer is BGRX; X is not alpha. */
        const val FRAGMENT = """#version 300 es
precision mediump float;
uniform sampler2D screen;
in vec2 uv;
out vec4 color;
void main() {
    color = vec4(texture(screen, uv).bgr, 1.0);
}"""
    }
}
