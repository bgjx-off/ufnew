package app.ultraflow

import android.opengl.GLES20
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

object Gl {
    const val TAG = "UltraflowGL"
    const val TEXTURE_EXTERNAL_OES = 0x8D65

    fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw RuntimeException("Shader compile failed: $log")
        }
        return s
    }

    fun program(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = try { compile(GLES20.GL_FRAGMENT_SHADER, fs) } catch (e: RuntimeException) { GLES20.glDeleteShader(v); throw e }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glBindAttribLocation(p, 0, "aPos")
        GLES20.glLinkProgram(p)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            throw RuntimeException("Program link failed: $log")
        }
        return p
    }

    fun newTexture(target: Int = GLES20.GL_TEXTURE_2D): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(target, t[0])
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    fun deleteTexture(id: Int) { if (id != 0) GLES20.glDeleteTextures(1, intArrayOf(id), 0) }

    fun log(msg: String) = Log.i(TAG, msg)
}

/** Unit quad (-0.5..0.5) drawn as a triangle strip. Attribute 0 = aPos. */
object Quad {
    private val buf: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-0.5f, -0.5f, 0.5f, -0.5f, -0.5f, 0.5f, 0.5f, 0.5f)); position(0)
    }

    fun draw() {
        buf.position(0)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 8, buf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(0)
    }
}

/** Offscreen RGBA render target. Texel row 0 is the top of the image. */
class Fbo(val w: Int, val h: Int) {
    var tex = 0
    var fb = 0

    fun create(): Fbo {
        tex = Gl.newTexture()
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fb = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0)
        val st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) { destroy(); throw RuntimeException("Framebuffer incomplete: $st ($w x $h)") }
        return this
    }

    fun bind() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb)
        GLES20.glViewport(0, 0, w, h)
    }

    fun clear(r: Float = 0f, g: Float = 0f, b: Float = 0f, a: Float = 0f) {
        bind()
        GLES20.glClearColor(r, g, b, a)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    fun destroy() {
        if (fb != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fb), 0)
        Gl.deleteTexture(tex)
        fb = 0; tex = 0
    }
}

/** Reuses framebuffers of identical size so per-frame effect chains do not allocate. */
class FboPool {
    private val free = ArrayList<Fbo>()

    fun acquire(w: Int, h: Int): Fbo {
        for (i in free.indices) if (free[i].w == w && free[i].h == h) return free.removeAt(i)
        return Fbo(w, h).create()
    }

    fun release(f: Fbo) { free.add(f) }

    /** Called once per frame: keeps the pool small. */
    fun trim(maxFree: Int = 10) {
        while (free.size > maxFree) free.removeAt(0).destroy()
    }

    fun destroyAll() { for (f in free) f.destroy(); free.clear() }
}

/** Small helper around a linked program with cached uniform locations. */
class GlProgram(vs: String, fs: String) {
    val id: Int = Gl.program(vs, fs)
    private val locs = HashMap<String, Int>()

    fun use() = GLES20.glUseProgram(id)
    fun loc(name: String): Int = locs.getOrPut(name) { GLES20.glGetUniformLocation(id, name) }
    fun destroy() = GLES20.glDeleteProgram(id)
}
