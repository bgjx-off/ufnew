package app.ultraflow

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Fonts bundled in assets/fonts plus the platform families. */
object FontCache {
    class FontInfo(val key: String, val label: String, val regular: String?, val bold: String?)

    val fonts = listOf(
        FontInfo("sans", "Sans", null, null),
        FontInfo("serif", "Serif", null, null),
        FontInfo("mono", "Monospace", null, null),
        FontInfo("inter", "Inter", "Inter-Regular.ttf", "Inter-Bold.ttf"),
        FontInfo("poppins", "Poppins", "Poppins-Regular.ttf", "Poppins-Bold.ttf"),
        FontInfo("montserrat", "Montserrat", "Montserrat-Regular.ttf", "Montserrat-Bold.ttf"),
        FontInfo("oswald", "Oswald", "Oswald-Regular.ttf", "Oswald-Bold.ttf"),
        FontInfo("bebas", "Bebas Neue", "BebasNeue-Regular.ttf", null),
        FontInfo("anton", "Anton", "Anton-Regular.ttf", null),
        FontInfo("bangers", "Bangers", "Bangers-Regular.ttf", null),
        FontInfo("lobster", "Lobster", "Lobster-Regular.ttf", null),
        FontInfo("pacifico", "Pacifico", "Pacifico-Regular.ttf", null),
    )

    private var assets: AssetManager? = null
    private val cache = HashMap<String, Typeface?>()

    fun init(context: Context) { if (assets == null) assets = context.applicationContext.assets }

    fun info(key: String): FontInfo = fonts.firstOrNull { it.key == key } ?: fonts[0]

    /** Maps an external font name (e.g. from an Alight Motion project) to the closest bundled font key. */
    fun keyForName(name: String): String {
        val n = name.lowercase()
        for (f in fonts) if (f.key.length > 3 && n.contains(f.key)) return f.key
        return when {
            n.contains("bebas") -> "bebas"
            n.contains("mono") || n.contains("courier") -> "mono"
            n.contains("serif") && !n.contains("sans") || n.contains("playfair") || n.contains("lora") || n.contains("times") -> "serif"
            else -> "sans"
        }
    }

    /** Returns the typeface and whether bold must be synthesised. */
    @Synchronized
    fun typeface(key: String, bold: Boolean, italic: Boolean): Pair<Typeface, Boolean> {
        val f = info(key)
        val style = (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0)
        return when (f.key) {
            "sans" -> Typeface.create(Typeface.SANS_SERIF, style) to false
            "serif" -> Typeface.create(Typeface.SERIF, style) to false
            "mono" -> Typeface.create(Typeface.MONOSPACE, style) to false
            else -> {
                val file = if (bold && f.bold != null) f.bold else f.regular
                val synthBold = bold && f.bold == null
                var tf = load(file)
                if (tf == null) return Typeface.create(Typeface.SANS_SERIF, style) to false
                if (italic) tf = Typeface.create(tf, Typeface.ITALIC)
                tf!! to synthBold
            }
        }
    }

    private fun load(file: String?): Typeface? {
        if (file == null) return null
        if (cache.containsKey(file)) return cache[file]
        val tf = try { assets?.let { Typeface.createFromAsset(it, "fonts/$file") } } catch (e: Exception) { null }
        cache[file] = tf
        return tf
    }
}

object TextRender {
    private const val MAX_DIM = 2048

    private fun paintFor(spec: TextSpec, scale: Float): TextPaint {
        val (tf, synth) = FontCache.typeface(spec.fontKey, spec.bold, spec.italic)
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
        p.typeface = tf
        p.isFakeBoldText = synth
        p.textSize = max(1f, spec.sizePx * scale)
        p.color = spec.color
        p.letterSpacing = spec.letterSpacing
        return p
    }

    private fun alignment(a: Int) = when (a) {
        0 -> Layout.Alignment.ALIGN_NORMAL
        2 -> Layout.Alignment.ALIGN_OPPOSITE
        else -> Layout.Alignment.ALIGN_CENTER
    }

    private fun layoutFor(spec: TextSpec, canvasW: Int, scale: Float, paint: TextPaint): StaticLayout {
        val text = spec.text.ifEmpty { " " }
        val maxW = max(8f, (if (spec.wrapWidth > 0f) spec.wrapWidth else canvasW * 0.9f) * scale)
        val first = StaticLayout.Builder.obtain(text, 0, text.length, paint, ceil(maxW).toInt())
            .setAlignment(alignment(spec.align)).setIncludePad(false).build()
        var widest = 1f
        for (i in 0 until first.lineCount) widest = max(widest, first.getLineWidth(i))
        val w = min(ceil(maxW).toInt(), ceil(widest).toInt() + 2)
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, w)
            .setAlignment(alignment(spec.align)).setIncludePad(false).build()
    }

    /** Size in project units (independent of raster scale). */
    fun measure(spec: TextSpec, canvasW: Int): FloatArray {
        val l = layoutFor(spec, canvasW, 1f, paintFor(spec, 1f))
        return floatArrayOf(l.width + 4f, l.height + 4f)
    }

    /** Rasterises the text. Returned bitmap is premultiplied ARGB and spans measure() * scale pixels. */
    fun render(spec: TextSpec, canvasW: Int, scale: Float): Bitmap {
        var s = scale
        var paint = paintFor(spec, s)
        var layout = layoutFor(spec, canvasW, s, paint)
        val dim = max(layout.width + 4, layout.height + 4)
        if (dim > MAX_DIM) {
            s *= MAX_DIM.toFloat() / dim
            paint = paintFor(spec, s)
            layout = layoutFor(spec, canvasW, s, paint)
        }
        val bw = max(2, layout.width + 4)
        val bh = max(2, layout.height + 4)
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.translate(2f, 2f)
        layout.draw(c)
        return bmp
    }
}

object ShapeRender {
    fun render(spec: ShapeSpec, scale: Float): Bitmap {
        var s = scale
        val dim = max(spec.w, spec.h) * s
        if (dim > 2048f) s *= 2048f / dim
        val w = max(2, (spec.w * s).toInt())
        val h = max(2, (spec.h * s).toInt())
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = spec.color
        val r = RectF(0f, 0f, w.toFloat(), h.toFloat())
        when (spec.kind) {
            ShapeKind.RECT -> c.drawRect(r, p)
            ShapeKind.ROUNDED -> c.drawRoundRect(r, spec.corner * s, spec.corner * s, p)
            ShapeKind.ELLIPSE -> c.drawOval(r, p)
        }
        return bmp
    }
}

/** Resolved placement of a layer on the canvas at one instant. Units are project pixels, origin at the canvas centre, y down. */
class Xf(
    val cw: Float, val ch: Float,          // cropped content size
    val bw: Float, val bh: Float,          // uncropped base size
    val a: Float, val b: Float, val c: Float, val d: Float,   // linear part of unit-quad -> canvas
    val tx: Float, val ty: Float,
    val opacity: Float,
    val sx: Float, val sy: Float,
    val cropL: Float, val cropT: Float, val cropR: Float, val cropB: Float,
) {
    /** Canvas point (origin centre) of unit quad coordinate (u,v), each in [-0.5, 0.5]. */
    fun map(u: Float, v: Float, out: FloatArray, off: Int) {
        out[off] = a * u + c * v + tx
        out[off + 1] = b * u + d * v + ty
    }

    /** Four corners TL, TR, BR, BL in canvas coordinates with origin at the centre. */
    fun corners(): FloatArray {
        val o = FloatArray(8)
        map(-0.5f, -0.5f, o, 0); map(0.5f, -0.5f, o, 2); map(0.5f, 0.5f, o, 4); map(-0.5f, 0.5f, o, 6)
        return o
    }

    fun contains(x: Float, y: Float): Boolean {
        val det = a * d - b * c
        if (abs(det) < 1e-9f) return false
        val px = x - tx
        val py = y - ty
        val u = (d * px - c * py) / det
        val v = (-b * px + a * py) / det
        return u >= -0.5f && u <= 0.5f && v >= -0.5f && v <= 0.5f
    }

    /** Column-major 4x4 mapping the unit quad to NDC of a canvas of the given project size (no y flip). */
    fun mvp(canvasW: Float, canvasH: Float, out: FloatArray = FloatArray(16)): FloatArray {
        val kx = 2f / canvasW
        val ky = 2f / canvasH
        java.util.Arrays.fill(out, 0f)
        out[0] = a * kx; out[1] = b * ky
        out[4] = c * kx; out[5] = d * ky
        out[10] = 1f
        out[12] = tx * kx; out[13] = ty * ky
        out[15] = 1f
        return out
    }
}

object Geo {
    /** Uncropped base size of a layer in project units, or null for layers without geometry. */
    fun baseSize(layer: Layer, media: MediaRef?, canvasW: Int, canvasH: Int): FloatArray? {
        return when (layer.type) {
            LayerType.VIDEO, LayerType.IMAGE -> {
                if (layer.boxW > 0f && layer.boxH > 0f) return floatArrayOf(layer.boxW, layer.boxH)
                val mw = (media?.width ?: 0).takeIf { it > 0 } ?: 1920
                val mh = (media?.height ?: 0).takeIf { it > 0 } ?: 1080
                val k = min(canvasW.toFloat() / mw, canvasH.toFloat() / mh)
                floatArrayOf(mw * k, mh * k)
            }
            LayerType.TEXT -> layer.text?.let { TextRender.measure(it, canvasW) }
            LayerType.SHAPE -> layer.shape?.let { floatArrayOf(it.w, it.h) }
            else -> null
        }
    }

    /** Evaluates the layer transform at a time relative to the layer start. */
    fun transform(layer: Layer, media: MediaRef?, relUs: Long, canvasW: Int, canvasH: Int): Xf? {
        val base = baseSize(layer, media, canvasW, canvasH) ?: return null
        val cl = clampF(layer.cropL.at(relUs), 0f, 0.95f)
        val cr = clampF(layer.cropR.at(relUs), 0f, 0.98f - cl)
        val ct = clampF(layer.cropT.at(relUs), 0f, 0.95f)
        val cb = clampF(layer.cropB.at(relUs), 0f, 0.98f - ct)
        val cw = base[0] * (1f - cl - cr)
        val ch = base[1] * (1f - ct - cb)
        val ax = layer.anchorX.at(relUs)
        val ay = layer.anchorY.at(relUs)
        val sx = layer.scaleX.at(relUs) * (if (layer.flipH) -1f else 1f)
        val sy = layer.scaleY.at(relUs) * (if (layer.flipV) -1f else 1f)
        val th = layer.rotation.at(relUs) * (PI / 180.0).toFloat()
        val cs = cos(th)
        val sn = sin(th)
        val a = cs * sx * cw
        val b = sn * sx * cw
        val c = -sn * sy * ch
        val d = cs * sy * ch
        val alx = (ax - 0.5f) * cw
        val aly = (ay - 0.5f) * ch
        // translation = pos + R * S * (-anchorLocal)
        val px = -alx * sx
        val py = -aly * sy
        val tx = layer.posX.at(relUs) + cs * px - sn * py
        val ty = layer.posY.at(relUs) + sn * px + cs * py
        return Xf(cw, ch, base[0], base[1], a, b, c, d, tx, ty,
            clampF(layer.opacity.at(relUs), 0f, 1f), sx, sy, cl, ct, cr, cb)
    }
}
