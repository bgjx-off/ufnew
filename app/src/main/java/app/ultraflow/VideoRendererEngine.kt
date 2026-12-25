package app.ultraflow

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** EGL context + surfaces. Must be used from a single thread. */
class EglCore {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null

    init {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        if (!EGL14.eglInitialize(display, v, 0, v, 1)) throw RuntimeException("eglInitialize failed")
        config = chooseConfig(true) ?: chooseConfig(false) ?: throw RuntimeException("No EGL config")
        val attrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, attrs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext failed")
    }

    private fun chooseConfig(recordable: Boolean): EGLConfig? {
        val a = ArrayList<Int>()
        a.addAll(listOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT))
        if (recordable) a.addAll(listOf(0x3142, 1))   // EGL_RECORDABLE_ANDROID
        a.add(EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        return if (EGL14.eglChooseConfig(display, a.toIntArray(), 0, cfgs, 0, 1, n, 0) && n[0] > 0) cfgs[0] else null
    }

    fun createWindow(surface: Any): EGLSurface {
        val s = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (s == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface failed: ${EGL14.eglGetError()}")
        return s
    }

    fun createPbuffer(w: Int = 1, h: Int = 1): EGLSurface =
        EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE), 0)

    fun makeCurrent(s: EGLSurface) { if (!EGL14.eglMakeCurrent(display, s, s, context)) throw RuntimeException("eglMakeCurrent failed") }
    fun swap(s: EGLSurface): Boolean = EGL14.eglSwapBuffers(display, s)
    fun setPresentationTime(s: EGLSurface, ns: Long) { EGLExt.eglPresentationTimeANDROID(display, s, ns) }
    fun destroySurface(s: EGLSurface) { EGL14.eglDestroySurface(display, s) }

    fun release() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
    }
}

/**
 * Hardware video decoder feeding an external texture. Frames are selected by nearest presentation time,
 * so the same code gives real-time playback, scrubbing and frame-exact export.
 */
class VideoSource(private val path: String, private val callbackHandler: Handler) {
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var st: SurfaceTexture? = null
    private var surface: Surface? = null
    var texId = 0
        private set
    private val lock = Object()
    private var frameReady = false
    val stMatrix = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
    var durationUs = 0L
        private set
    private var frameDurUs = 33_333L
    private var metaRotation = 0
    var manualRotation = 0
        private set
    private var rotChecked = false
    private var curPts = Long.MIN_VALUE
    private var hasFrame = false
    private var inputDone = false
    private var outEos = false
    private val info = MediaCodec.BufferInfo()
    var failed = false
        private set

    fun open(): Boolean {
        try {
            val ex = MediaExtractor()
            extractor = ex
            ex.setDataSource(path)
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) { track = i; fmt = f; break }
            }
            if (track < 0 || fmt == null) throw RuntimeException("No video track")
            ex.selectTrack(track)
            if (fmt.containsKey(MediaFormat.KEY_DURATION)) durationUs = fmt.getLong(MediaFormat.KEY_DURATION)
            if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                val fps = try { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() } catch (e: Exception) { try { fmt.getFloat(MediaFormat.KEY_FRAME_RATE) } catch (e2: Exception) { 30f } }
                if (fps in 1f..240f) frameDurUs = (1_000_000f / fps).toLong()
            }
            metaRotation = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
            texId = Gl.newTexture(Gl.TEXTURE_EXTERNAL_OES)
            val tex = SurfaceTexture(texId)
            st = tex
            tex.setOnFrameAvailableListener({ synchronized(lock) { frameReady = true; lock.notifyAll() } }, callbackHandler)
            surface = Surface(tex)
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(fmt, surface, null, 0)
            c.start()
            return true
        } catch (e: Exception) {
            Log.e(Gl.TAG, "Video open failed for $path: ${e.message}")
            failed = true
            release()
            return false
        }
    }

    private fun feedInput(c: MediaCodec, ex: MediaExtractor) {
        var n = 0
        while (!inputDone && n < 4) {
            val i = c.dequeueInputBuffer(0)
            if (i < 0) return
            val buf = c.getInputBuffer(i) ?: return
            val size = ex.readSampleData(buf, 0)
            if (size < 0) {
                c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputDone = true
            } else {
                c.queueInputBuffer(i, 0, size, ex.sampleTime, 0)
                ex.advance()
            }
            n++
        }
    }

    private fun awaitFrame() {
        var ok: Boolean
        synchronized(lock) {
            val end = System.nanoTime() + 500_000_000L
            while (!frameReady) {
                val left = (end - System.nanoTime()) / 1_000_000L
                if (left <= 0) break
                try { lock.wait(left) } catch (e: InterruptedException) { break }
            }
            ok = frameReady
            frameReady = false
        }
        if (ok) {
            st?.updateTexImage()
            st?.getTransformMatrix(stMatrix)
            if (!rotChecked) {
                rotChecked = true
                val inMatrix = when (metaRotation) {
                    90, 270 -> abs(stMatrix[0]) < 0.01f
                    180 -> stMatrix[0] < -0.01f
                    else -> true
                }
                manualRotation = if (inMatrix) 0 else metaRotation
            }
        }
    }

    /** Makes the texture hold the frame nearest [targetUs]. Returns false when no frame is available. */
    fun frameAt(targetUs: Long, accurate: Boolean): Boolean {
        val c = codec ?: return false
        val ex = extractor ?: return false
        if (failed) return false
        try {
            val half = frameDurUs / 2
            val t = max(0L, targetUs)
            if (hasFrame && t >= curPts - half && t < curPts + half) return true
            if (hasFrame && outEos && t >= curPts) return true
            val needSeek = !hasFrame || t < curPts - half || t - curPts > 1_500_000L
            if (needSeek) {
                ex.seekTo(t, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                c.flush()
                inputDone = false
                outEos = false
            }
            val acceptFirst = needSeek && !accurate
            val deadline = System.nanoTime() + 4_000_000_000L
            while (System.nanoTime() < deadline) {
                feedInput(c, ex)
                val idx = c.dequeueOutputBuffer(info, 10_000)
                if (idx < 0) continue    // try-again / format change / buffers changed
                val pts = info.presentationTimeUs
                val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (eos) outEos = true
                if (info.size <= 0 && eos) { c.releaseOutputBuffer(idx, false); return hasFrame }
                if (!acceptFirst && pts + half < t && !eos) { c.releaseOutputBuffer(idx, false); continue }
                c.releaseOutputBuffer(idx, true)
                awaitFrame()
                curPts = pts
                hasFrame = true
                return true
            }
            return hasFrame
        } catch (e: Exception) {
            Log.e(Gl.TAG, "Decode error: ${e.message}")
            failed = true
            return hasFrame
        }
    }

    fun release() {
        try { codec?.stop() } catch (e: Exception) { }
        try { codec?.release() } catch (e: Exception) { }
        codec = null
        try { surface?.release() } catch (e: Exception) { }
        surface = null
        try { st?.release() } catch (e: Exception) { }
        st = null
        try { extractor?.release() } catch (e: Exception) { }
        extractor = null
        Gl.deleteTexture(texId)
        texId = 0
    }
}

/** Renders a [Project] at a point in time into a framebuffer. One instance per GL thread/context. */
class Compositor(private val callbackHandler: Handler, private val onWarn: (String) -> Unit = {}) {
    val pool = FboPool()
    lateinit var effects: EffectsEngine
        private set
    private lateinit var prog2d: GlProgram
    private lateinit var progOes: GlProgram
    private var compA: Fbo? = null
    private var compB: Fbo? = null
    private val videos = HashMap<String, VideoSource>()
    private val failed = HashSet<String>()
    private class Tex(val id: Int, val key: String, var used: Long = 0)
    private val images = HashMap<String, Tex>()
    private val rasters = HashMap<String, Tex>()
    private var npot = false
    private var tick = 0L

    private class Content(val tex: Int, val oes: Boolean, val st: FloatArray?, val rot: Int)

    companion object {
        internal const val VS = """
uniform mat4 uMvp;
uniform vec4 uUvRect;
attribute vec2 aPos;
varying vec2 vUv;
void main() { gl_Position = uMvp * vec4(aPos, 0.0, 1.0); vUv = mix(uUvRect.xy, uUvRect.zw, aPos + 0.5); }"""
        internal const val PREC = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
"""
        internal const val FS2D = PREC + """
varying vec2 vUv;
uniform sampler2D uTex;
uniform float uAlpha;
void main() { gl_FragColor = texture2D(uTex, vUv) * uAlpha; }"""
        internal const val FSOES = "#extension GL_OES_EGL_image_external : require\n" + PREC + """
varying vec2 vUv;
uniform samplerExternalOES uTex;
uniform mat4 uSt;
uniform float uAlpha;
uniform int uRot;
void main() {
  vec2 p = vUv;
  if (uRot == 90) p = vec2(vUv.y, 1.0 - vUv.x);
  else if (uRot == 270) p = vec2(1.0 - vUv.y, vUv.x);
  else if (uRot == 180) p = vec2(1.0) - vUv;
  vec2 t = (uSt * vec4(p.x, 1.0 - p.y, 0.0, 1.0)).xy;
  gl_FragColor = texture2D(uTex, t) * uAlpha;
}"""
    }

    fun init() {
        prog2d = GlProgram(VS, FS2D)
        progOes = GlProgram(VS, FSOES)
        effects = EffectsEngine(pool)
        val ext = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
        npot = ext.contains("GL_OES_texture_npot") || ext.contains("GL_ARB_texture_non_power_of_two")
    }

    fun release() {
        for (v in videos.values) v.release()
        videos.clear()
        for (t in images.values) Gl.deleteTexture(t.id)
        for (t in rasters.values) Gl.deleteTexture(t.id)
        images.clear(); rasters.clear()
        compA?.destroy(); compB?.destroy(); compA = null; compB = null
        pool.destroyAll()
        if (this::effects.isInitialized) effects.release()
        if (this::prog2d.isInitialized) { prog2d.destroy(); progOes.destroy() }
    }

    // ------------------------------------------------------------------ frame

    fun render(p: Project, tUs: Long, outW: Int, outH: Int, accurate: Boolean): Fbo {
        tick++
        var a = compA
        var b = compB
        if (a == null || b == null || a.w != outW || a.h != outH) {
            compA?.destroy(); compB?.destroy()
            a = Fbo(outW, outH).create(); b = Fbo(outW, outH).create()
            compA = a; compB = b
        }
        var cur: Fbo = a
        var other: Fbo = b
        val bg = p.bgColor
        val ba = (bg ushr 24 and 0xFF) / 255f
        cur.clear(((bg shr 16) and 0xFF) / 255f * ba, ((bg shr 8) and 0xFF) / 255f * ba, (bg and 0xFF) / 255f * ba, ba)
        val pxScale = outW.toFloat() / p.width
        manageVideos(p, tUs, accurate)
        for (layer in p.layers) {
            if (!layer.activeAt(tUs)) continue
            val rel = tUs - layer.startUs
            when (layer.type) {
                LayerType.AUDIO -> {}
                LayerType.EFFECT -> {
                    if (effects.activeShaderEffects(layer.effects).isEmpty()) continue
                    val res = effects.apply(cur, layer.effects, rel, pxScale)
                    if (res === cur) continue
                    other.bind()
                    GLES20.glDisable(GLES20.GL_BLEND)
                    drawTex(prog2d, cur.tex, FULL, UV_FULL, 1f, BlendMode.NORMAL, null, 0)
                    drawTex(prog2d, res.tex, FULL, UV_FULL, layer.opacity.at(rel).coerceIn(0f, 1f), BlendMode.NORMAL, null, 0)
                    pool.release(res)
                    val t = cur; cur = other; other = t
                }
                else -> { cur.bind(); drawLayer(layer, p, tUs, rel, cur, pxScale, accurate) }
            }
        }
        pool.trim()
        return cur
    }

    private val FULL = floatArrayOf(2f, 0f, 0f, 0f, 0f, 2f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
    private val FLIP = floatArrayOf(2f, 0f, 0f, 0f, 0f, -2f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
    private val UV_FULL = floatArrayOf(0f, 0f, 1f, 1f)

    /** Copies a finished composite to the currently bound window surface (top of image at top of window). */
    fun blit(src: Fbo, vw: Int, vh: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, vw, vh)
        GLES20.glDisable(GLES20.GL_BLEND)
        drawTex(prog2d, src.tex, FLIP, UV_FULL, 1f, BlendMode.NORMAL, null, 0)
    }

    fun readBitmap(src: Fbo): Bitmap {
        val buf = ByteBuffer.allocateDirect(src.w * src.h * 4).order(ByteOrder.nativeOrder())
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, src.fb)
        GLES20.glReadPixels(0, 0, src.w, src.h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        val bmp = Bitmap.createBitmap(src.w, src.h, Bitmap.Config.ARGB_8888)
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)
        return bmp
    }

    // ------------------------------------------------------------------ layers

    private fun drawLayer(layer: Layer, p: Project, tUs: Long, rel: Long, cur: Fbo, pxScale: Float, accurate: Boolean) {
        val media = p.mediaOf(layer)
        val xf = Geo.transform(layer, media, rel, p.width, p.height) ?: return
        val content = contentFor(layer, media, p, tUs, xf, pxScale, accurate) ?: return
        val uv = floatArrayOf(xf.cropL, xf.cropT, 1f - xf.cropR, 1f - xf.cropB)
        val fxList = effects.activeShaderEffects(layer.effects)
        val trails = effects.trails(layer.effects)
        val cw = p.width.toFloat()
        val chh = p.height.toFloat()

        if (fxList.isEmpty()) {
            cur.bind()
            if (trails != null) drawTrails(layer, media, p, rel, trails, content, uv, 1f, 1f, cur)
            drawTex(content, xf.mvp(cw, chh), uv, xf.opacity, layer.blend)
            return
        }

        var eff = pxScale * (abs(xf.sx) + abs(xf.sy)) * 0.5f
        val big = max(xf.cw, xf.ch) * eff
        if (big > 2048f) eff *= 2048f / big
        if (eff < 0.02f) return
        val fw = max(2, ceil(xf.cw * eff).toInt())
        val fh = max(2, ceil(xf.ch * eff).toInt())
        val pad = ceil(effects.requiredPadding(layer.effects, rel) * eff).toInt().coerceIn(0, 512)
        val w0 = fw + 2 * pad
        val h0 = fh + 2 * pad
        val f0 = pool.acquire(w0, h0)
        f0.clear()
        GLES20.glDisable(GLES20.GL_BLEND)
        val m = FloatArray(16)
        m[0] = 2f * fw / w0; m[5] = 2f * fh / h0; m[10] = 1f; m[15] = 1f
        drawTex(content, m, uv, 1f, BlendMode.NORMAL, noBlend = true)
        val res = effects.apply(f0, layer.effects, rel, eff)
        if (res !== f0) pool.release(f0)
        val kx = w0.toFloat() / fw
        val ky = h0.toFloat() / fh
        cur.bind()
        val tex = Content(res.tex, false, null, 0)
        if (trails != null) drawTrails(layer, media, p, rel, trails, tex, UV_FULL, kx, ky, cur)
        drawTex(tex, scaledMvp(xf, kx, ky, cw, chh), UV_FULL, xf.opacity, layer.blend)
        pool.release(res)
    }

    private fun scaledMvp(xf: Xf, kx: Float, ky: Float, cw: Float, ch: Float): FloatArray {
        val m = xf.mvp(cw, ch)
        m[0] *= kx; m[1] *= kx; m[4] *= ky; m[5] *= ky
        return m
    }

    private fun drawTrails(layer: Layer, media: MediaRef?, p: Project, rel: Long, trails: EffectInstance, content: Content,
                           uv: FloatArray, kx: Float, ky: Float, cur: Fbo) {
        val count = (trails.params["count"]?.at(rel) ?: 5f).toInt().coerceIn(1, 12)
        val stepUs = ((trails.params["step"]?.at(rel) ?: 60f) * 1000f).toLong()
        val decay = (trails.params["decay"]?.at(rel) ?: 0.6f).coerceIn(0f, 1f)
        for (k in count downTo 1) {
            val xf = Geo.transform(layer, media, max(0L, rel - k * stepUs), p.width, p.height) ?: continue
            val alpha = xf.opacity * decay.pow(k.toFloat()) * 0.8f
            if (alpha <= 0.004f) continue
            drawTex(content, scaledMvp(xf, kx, ky, p.width.toFloat(), p.height.toFloat()), uv, alpha, layer.blend)
        }
    }

    private fun drawTex(c: Content, mvp: FloatArray, uv: FloatArray, alpha: Float, blend: BlendMode, noBlend: Boolean = false) {
        if (noBlend) GLES20.glDisable(GLES20.GL_BLEND)
        if (c.oes) drawTex(progOes, c.tex, mvp, uv, alpha, if (noBlend) null else blend, c.st, c.rot, true)
        else drawTex(prog2d, c.tex, mvp, uv, alpha, if (noBlend) null else blend, null, 0)
    }

    private fun drawTex(prog: GlProgram, tex: Int, mvp: FloatArray, uv: FloatArray, alpha: Float, blend: BlendMode?,
                        st: FloatArray?, rot: Int, oes: Boolean = false) {
        if (blend == null) GLES20.glDisable(GLES20.GL_BLEND) else {
            GLES20.glEnable(GLES20.GL_BLEND)
            when (blend) {
                BlendMode.NORMAL -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                BlendMode.ADD -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
                BlendMode.MULTIPLY -> GLES20.glBlendFunc(GLES20.GL_DST_COLOR, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                BlendMode.SCREEN -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_COLOR)
            }
        }
        prog.use()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(if (oes) Gl.TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D, tex)
        GLES20.glUniform1i(prog.loc("uTex"), 0)
        GLES20.glUniformMatrix4fv(prog.loc("uMvp"), 1, false, mvp, 0)
        GLES20.glUniform4f(prog.loc("uUvRect"), uv[0], uv[1], uv[2], uv[3])
        GLES20.glUniform1f(prog.loc("uAlpha"), alpha)
        if (oes) {
            GLES20.glUniformMatrix4fv(prog.loc("uSt"), 1, false, st, 0)
            GLES20.glUniform1i(prog.loc("uRot"), rot)
        }
        Quad.draw()
    }

    // ------------------------------------------------------------------ content sources

    private fun contentFor(layer: Layer, media: MediaRef?, p: Project, tUs: Long, xf: Xf, pxScale: Float, accurate: Boolean): Content? {
        when (layer.type) {
            LayerType.IMAGE -> {
                val m = media ?: return null
                if (m.missing || m.path.isEmpty()) return null
                val t = images[m.id] ?: run {
                    if (failed.contains(m.id)) return null
                    val bmp = decodeImage(m.path)
                    if (bmp == null) { failed.add(m.id); onWarn("Could not load image ${m.name}"); return null }
                    val tex = upload(bmp, true)
                    if (images.size >= 16) images.entries.minByOrNull { it.value.used }?.let { Gl.deleteTexture(it.value.id); images.remove(it.key) }
                    Tex(tex, m.path).also { images[m.id] = it }
                }
                t.used = tick
                return Content(t.id, false, null, 0)
            }
            LayerType.VIDEO -> {
                val m = media ?: return null
                if (m.missing || m.path.isEmpty() || failed.contains(layer.id)) return null
                var src = videos[layer.id]
                if (src == null) {
                    src = VideoSource(m.path, callbackHandler)
                    if (!src.open()) { failed.add(layer.id); onWarn("Could not decode video ${m.name}"); return null }
                    videos[layer.id] = src
                }
                var st = layer.sourceTimeUs(tUs)
                if (m.durationUs > 0) st = min(st, m.durationUs)
                if (!src.frameAt(st, accurate)) {
                    if (src.failed) { failed.add(layer.id); src.release(); videos.remove(layer.id); onWarn("Decoder error in ${m.name}") }
                    return null
                }
                return Content(src.texId, true, src.stMatrix, src.manualRotation)
            }
            LayerType.TEXT, LayerType.SHAPE -> {
                val need = pxScale * max(abs(xf.sx), abs(xf.sy))
                val q = when { need <= 1f -> 1f; need <= 2f -> 2f; else -> 4f }
                val key = if (layer.type == LayerType.TEXT) "t${layer.text.hashCode()}:${p.width}:$q" else "s${layer.shape.hashCode()}:$q"
                var t = rasters[layer.id]
                if (t == null || t.key != key) {
                    t?.let { Gl.deleteTexture(it.id) }
                    val bmp = if (layer.type == LayerType.TEXT) TextRender.render(layer.text ?: return null, p.width, q)
                    else ShapeRender.render(layer.shape ?: return null, q)
                    t = Tex(upload(bmp, false), key)
                    rasters[layer.id] = t
                }
                return Content(t.id, false, null, 0)
            }
            else -> return null
        }
    }

    private fun upload(bmp: Bitmap, mips: Boolean): Int {
        val id = Gl.newTexture()
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        if (mips && npot) {
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
        }
        bmp.recycle()
        return id
    }

    private fun decodeImage(path: String): Bitmap? {
        return try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, o)
            var s = 1
            while (max(o.outWidth, o.outHeight) / s > 2048) s *= 2
            val o2 = BitmapFactory.Options().apply { inSampleSize = s; inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bmp = BitmapFactory.decodeFile(path, o2) ?: return null
            val orientation = try { ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) } catch (e: Exception) { 1 }
            val m = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
                else -> return bmp
            }
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).also { if (it !== bmp) bmp.recycle() }
        } catch (e: Throwable) { Log.e(Gl.TAG, "Image decode failed: $e"); null }
    }

    /** Keeps decoders only for layers near the playhead and pre-opens ones about to start. */
    private fun manageVideos(p: Project, t: Long, accurate: Boolean) {
        val keep = HashSet<String>()
        for (l in p.layers) {
            if (l.type != LayerType.VIDEO || !l.visible) continue
            if (t >= l.startUs - 2_000_000L && t < l.endUs + 1_000_000L) keep.add(l.id)
            if (accurate && t < l.startUs && l.startUs - t < 600_000L && !videos.containsKey(l.id) && !failed.contains(l.id)) {
                val m = p.mediaOf(l)
                if (m != null && !m.missing && m.path.isNotEmpty() && videos.size < 6) {
                    val s = VideoSource(m.path, callbackHandler)
                    if (s.open()) { s.frameAt(l.sourceInUs, true); videos[l.id] = s } else failed.add(l.id)
                }
            }
        }
        val it = videos.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (!keep.contains(e.key)) { e.value.release(); it.remove() }
        }
        val live = HashSet<String>()
        for (l in p.layers) live.add(l.id)
        val rit = rasters.entries.iterator()
        while (rit.hasNext()) { val e = rit.next(); if (!live.contains(e.key)) { Gl.deleteTexture(e.value.id); rit.remove() } }
        // media files may have been relinked: drop stale failure marks and image textures
        if (failed.isNotEmpty() && p.layers.none { failed.contains(it.id) } && p.media.none { failed.contains(it.id) }) failed.clear()
    }

    /** Forget cached state for media that changed on disk (relink). */
    fun invalidateMedia() {
        failed.clear()
        for (t in images.values) Gl.deleteTexture(t.id)
        images.clear()
        for (v in videos.values) v.release()
        videos.clear()
    }
}

/** Real-time preview on its own GL thread. The renderer only ever sees immutable project snapshots. */
class PreviewRenderer(private val onWarn: (String) -> Unit = {}) {
    private val thread = HandlerThread("uf-render").also { it.start() }
    private val cbThread = HandlerThread("uf-frames").also { it.start() }
    private val handler = Handler(thread.looper)
    private val cbHandler = Handler(cbThread.looper)
    private var egl: EglCore? = null
    private var pbuffer: EGLSurface? = null
    private var window: EGLSurface? = null
    private var compositor: Compositor? = null
    private var winW = 0
    private var winH = 0
    @Volatile private var project: Project? = null
    @Volatile private var reqTime = 0L
    @Volatile private var reqAccurate = true
    private val scheduled = AtomicBoolean(false)
    @Volatile private var mediaGeneration = 0
    private var seenGeneration = 0

    init {
        handler.post {
            try {
                val e = EglCore()
                egl = e
                pbuffer = e.createPbuffer()
                e.makeCurrent(pbuffer!!)
                compositor = Compositor(cbHandler, onWarn).also { it.init() }
            } catch (t: Throwable) { Log.e(Gl.TAG, "Renderer init failed", t); onWarn("Graphics initialisation failed") }
        }
    }

    fun setSurface(surface: Surface?, w: Int, h: Int) {
        handler.post {
            val e = egl ?: return@post
            try {
                window?.let { e.makeCurrent(pbuffer!!); e.destroySurface(it) }
                window = null
                if (surface != null && surface.isValid) {
                    window = e.createWindow(surface)
                    winW = w; winH = h
                    e.makeCurrent(window!!)
                    drawNow()
                }
            } catch (t: Throwable) { Log.e(Gl.TAG, "setSurface failed", t) }
        }
    }

    fun setProject(p: Project) { project = p; }

    /** Media files changed (e.g. relinked): flush decoders and textures. */
    fun invalidateMedia() { mediaGeneration++ }

    /** Requests a frame; requests arriving while one is rendering collapse into the newest. */
    fun render(timeUs: Long, accurate: Boolean) {
        reqTime = timeUs
        reqAccurate = accurate
        if (scheduled.compareAndSet(false, true)) handler.post { scheduled.set(false); drawNow() }
    }

    private fun drawNow() {
        val e = egl ?: return
        val c = compositor ?: return
        val w = window ?: return
        val p = project ?: return
        try {
            if (seenGeneration != mediaGeneration) { seenGeneration = mediaGeneration; c.invalidateMedia() }
            e.makeCurrent(w)
            val f = c.render(p, reqTime, winW, winH, reqAccurate)
            c.blit(f, winW, winH)
            e.swap(w)
        } catch (t: Throwable) { Log.e(Gl.TAG, "Preview render failed", t) }
    }

    /** Renders a single frame at a given size and hands the bitmap back on the render thread. */
    fun capture(timeUs: Long, w: Int, h: Int, cb: (Bitmap?) -> Unit) {
        handler.post {
            val e = egl; val c = compositor; val p = project
            if (e == null || c == null || p == null) { cb(null); return@post }
            try {
                e.makeCurrent(window ?: pbuffer!!)
                val f = c.render(p, timeUs, w, h, true)
                cb(c.readBitmap(f))
            } catch (t: Throwable) { Log.e(Gl.TAG, "Capture failed", t); cb(null) }
        }
    }

    fun release() {
        handler.post {
            try {
                compositor?.release()
                window?.let { egl?.destroySurface(it) }
                pbuffer?.let { egl?.destroySurface(it) }
                egl?.release()
            } catch (t: Throwable) { }
            compositor = null; egl = null
            thread.quitSafely(); cbThread.quitSafely()
        }
    }
}
