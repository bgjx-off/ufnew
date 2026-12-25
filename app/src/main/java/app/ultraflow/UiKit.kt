package app.ultraflow

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Shared look: black / dark grey surfaces with a #00FF00 accent. Everything is built in code, no layout XML. */
object UI {
    const val GREEN = 0xFF00FF00.toInt()
    const val GREEN_DIM = 0xFF1E5E1E.toInt()
    const val BG = 0xFF0A0B0F.toInt()
    const val SURFACE = 0xFF14161C.toInt()
    const val SURFACE2 = 0xFF1D2029.toInt()
    const val SURFACE3 = 0xFF2C303C.toInt()
    const val TEXT = 0xFFFFFFFF.toInt()
    const val MUTED = 0xFF969CAD.toInt()
    const val DANGER = 0xFFFF5252.toInt()

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
    fun dpf(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density

    fun rounded(ctx: Context, color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(color)
        d.setCornerRadius(dpf(ctx, radiusDp))
        if (strokeDp > 0f) d.setStroke(dp(ctx, strokeDp), strokeColor)
        return d
    }

    fun label(ctx: Context, text: String, sp: Float = 14f, color: Int = TEXT, bold: Boolean = false): TextView {
        val t = TextView(ctx)
        t.text = text
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp)
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        return t
    }

    /** Rounded text button. [filled] = green accent. */
    fun pill(ctx: Context, text: String, filled: Boolean = false, onClick: () -> Unit): TextView {
        val t = label(ctx, text, 14f, if (filled) 0xFF000000.toInt() else TEXT, true)
        t.gravity = Gravity.CENTER
        t.setPadding(dp(ctx, 16f), dp(ctx, 9f), dp(ctx, 16f), dp(ctx, 9f))
        t.background = rounded(ctx, if (filled) GREEN else SURFACE3, 22f)
        t.setOnClickListener { onClick() }
        return t
    }

    fun chip(ctx: Context, text: String, selected: Boolean, onClick: () -> Unit): TextView {
        val t = label(ctx, text, 13f, if (selected) 0xFF000000.toInt() else TEXT, true)
        t.gravity = Gravity.CENTER
        t.setPadding(dp(ctx, 14f), dp(ctx, 7f), dp(ctx, 14f), dp(ctx, 7f))
        t.background = rounded(ctx, if (selected) GREEN else SURFACE3, 18f)
        t.setOnClickListener { onClick() }
        return t
    }

    fun iconButton(ctx: Context, ic: Ic, sizeDp: Float = 44f, tint: Int = TEXT, onClick: () -> Unit): IconView {
        val v = IconView(ctx, ic, tint)
        v.layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
        v.setOnClickListener { onClick() }
        return v
    }

    fun spacer(ctx: Context): View = View(ctx).also { it.layoutParams = LinearLayout.LayoutParams(0, 0, 1f) }

    fun formatTime(us: Long): String {
        val t = us.coerceAtLeast(0)
        val totalTenths = t / 100_000L
        val m = totalTenths / 600
        val s = (totalTenths / 10) % 60
        return String.format("%d:%02d.%d", m, s, totalTenths % 10)
    }
}

enum class Ic { PLAY, PAUSE, UNDO, REDO, PLUS, TRASH, SPLIT, COPY, TEXT, IMAGE, MUSIC, FX, SLIDERS, EXPORT, CLOSE, CHECK, MORE, DIAMOND, EYE, UP, DOWN, SHAPE, BACK, LAYERS, ZOOM_IN, ZOOM_OUT, LINK }

/** Tiny vector icon set drawn on a 24x24 grid. */
class IconView(ctx: Context, var ic: Ic, var tint: Int = UI.TEXT) : View(ctx) {
    var active = false
        set(v) { field = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init { isClickable = true }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height) * 0.62f / 24f
        c.save()
        c.translate((width - 24f * s) / 2f, (height - 24f * s) / 2f)
        c.scale(s, s)
        val col = if (!isEnabled) 0xFF555555.toInt() else tint
        paint.color = col
        Icons.draw(c, ic, paint, active)
        c.restore()
    }

    override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); alpha = if (enabled) 1f else 0.45f; invalidate() }
}

object Icons {
    private fun stroke(p: Paint) { p.style = Paint.Style.STROKE; p.strokeWidth = 2f; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND }
    private fun fill(p: Paint) { p.style = Paint.Style.FILL }

    fun draw(c: Canvas, ic: Ic, p: Paint, active: Boolean) {
        val path = Path()
        when (ic) {
            Ic.PLAY -> { fill(p); path.moveTo(7f, 4f); path.lineTo(20f, 12f); path.lineTo(7f, 20f); path.close(); c.drawPath(path, p) }
            Ic.PAUSE -> { fill(p); c.drawRoundRect(RectF(6f, 4f, 10.5f, 20f), 1f, 1f, p); c.drawRoundRect(RectF(13.5f, 4f, 18f, 20f), 1f, 1f, p) }
            Ic.UNDO, Ic.REDO -> {
                stroke(p)
                if (ic == Ic.REDO) { c.translate(24f, 0f); c.scale(-1f, 1f) }
                path.moveTo(9f, 6f); path.lineTo(4f, 11f); path.lineTo(9f, 16f)
                path.moveTo(4f, 11f); path.lineTo(14f, 11f); path.quadTo(20f, 11f, 20f, 16f); path.quadTo(20f, 20f, 14f, 20f); path.lineTo(10f, 20f)
                c.drawPath(path, p)
            }
            Ic.PLUS -> { stroke(p); c.drawLine(12f, 4f, 12f, 20f, p); c.drawLine(4f, 12f, 20f, 12f, p) }
            Ic.TRASH -> {
                stroke(p); c.drawLine(4f, 7f, 20f, 7f, p); c.drawLine(9f, 7f, 9f, 4f, p); c.drawLine(9f, 4f, 15f, 4f, p); c.drawLine(15f, 4f, 15f, 7f, p)
                path.moveTo(6f, 7f); path.lineTo(7f, 20f); path.lineTo(17f, 20f); path.lineTo(18f, 7f); c.drawPath(path, p)
            }
            Ic.SPLIT -> {
                stroke(p); c.drawLine(12f, 2f, 12f, 22f, p)
                c.drawRoundRect(RectF(3f, 6f, 9f, 18f), 2f, 2f, p); c.drawRoundRect(RectF(15f, 6f, 21f, 18f), 2f, 2f, p)
            }
            Ic.COPY -> { stroke(p); c.drawRoundRect(RectF(8f, 8f, 20f, 20f), 2.5f, 2.5f, p); path.moveTo(16f, 8f); path.lineTo(16f, 5f); path.quadTo(16f, 4f, 15f, 4f); path.lineTo(5f, 4f); path.quadTo(4f, 4f, 4f, 5f); path.lineTo(4f, 15f); path.quadTo(4f, 16f, 5f, 16f); path.lineTo(8f, 16f); c.drawPath(path, p) }
            Ic.TEXT -> { stroke(p); c.drawLine(5f, 6f, 19f, 6f, p); c.drawLine(12f, 6f, 12f, 19f, p); c.drawLine(9f, 19f, 15f, 19f, p) }
            Ic.IMAGE -> {
                stroke(p); c.drawRoundRect(RectF(3f, 4f, 21f, 20f), 3f, 3f, p)
                path.moveTo(3f, 17f); path.lineTo(9f, 11f); path.lineTo(14f, 16f); path.lineTo(17f, 13f); path.lineTo(21f, 17f); c.drawPath(path, p)
                fill(p); c.drawCircle(16f, 8.5f, 1.8f, p)
            }
            Ic.MUSIC -> { fill(p); c.drawCircle(8f, 17f, 3.2f, p); stroke(p); c.drawLine(11f, 17f, 11f, 5f, p); c.drawLine(11f, 5f, 19f, 7.5f, p) }
            Ic.FX -> {
                fill(p); path.moveTo(12f, 2f); path.quadTo(13f, 11f, 22f, 12f); path.quadTo(13f, 13f, 12f, 22f); path.quadTo(11f, 13f, 2f, 12f); path.quadTo(11f, 11f, 12f, 2f); c.drawPath(path, p)
            }
            Ic.SLIDERS -> {
                stroke(p)
                c.drawLine(3f, 7f, 21f, 7f, p); c.drawLine(3f, 12f, 21f, 12f, p); c.drawLine(3f, 17f, 21f, 17f, p)
                fill(p); c.drawCircle(8f, 7f, 2.6f, p); c.drawCircle(16f, 12f, 2.6f, p); c.drawCircle(10f, 17f, 2.6f, p)
            }
            Ic.EXPORT -> {
                stroke(p); c.drawLine(12f, 15f, 12f, 3f, p); c.drawLine(7f, 8f, 12f, 3f, p); c.drawLine(17f, 8f, 12f, 3f, p)
                path.moveTo(4f, 13f); path.lineTo(4f, 20f); path.lineTo(20f, 20f); path.lineTo(20f, 13f); c.drawPath(path, p)
            }
            Ic.CLOSE -> { stroke(p); c.drawLine(5f, 5f, 19f, 19f, p); c.drawLine(19f, 5f, 5f, 19f, p) }
            Ic.CHECK -> { stroke(p); path.moveTo(4f, 12f); path.lineTo(10f, 18f); path.lineTo(20f, 6f); c.drawPath(path, p) }
            Ic.MORE -> { fill(p); c.drawCircle(12f, 5f, 2f, p); c.drawCircle(12f, 12f, 2f, p); c.drawCircle(12f, 19f, 2f, p) }
            Ic.DIAMOND -> {
                path.moveTo(12f, 3f); path.lineTo(21f, 12f); path.lineTo(12f, 21f); path.lineTo(3f, 12f); path.close()
                if (active) fill(p) else stroke(p)
                c.drawPath(path, p)
            }
            Ic.EYE -> { stroke(p); path.moveTo(2f, 12f); path.quadTo(12f, 2f, 22f, 12f); path.quadTo(12f, 22f, 2f, 12f); c.drawPath(path, p); fill(p); c.drawCircle(12f, 12f, 3f, p) }
            Ic.UP -> { stroke(p); path.moveTo(5f, 15f); path.lineTo(12f, 8f); path.lineTo(19f, 15f); c.drawPath(path, p) }
            Ic.DOWN -> { stroke(p); path.moveTo(5f, 9f); path.lineTo(12f, 16f); path.lineTo(19f, 9f); c.drawPath(path, p) }
            Ic.BACK -> { stroke(p); path.moveTo(15f, 4f); path.lineTo(7f, 12f); path.lineTo(15f, 20f); c.drawPath(path, p) }
            Ic.SHAPE -> { stroke(p); c.drawCircle(9f, 9f, 5.5f, p); c.drawRoundRect(RectF(10f, 10f, 20f, 20f), 2f, 2f, p) }
            Ic.LAYERS -> {
                stroke(p)
                path.moveTo(12f, 3f); path.lineTo(22f, 9f); path.lineTo(12f, 15f); path.lineTo(2f, 9f); path.close(); c.drawPath(path, p)
                path.reset(); path.moveTo(2f, 14f); path.lineTo(12f, 20f); path.lineTo(22f, 14f); c.drawPath(path, p)
            }
            Ic.ZOOM_IN -> { stroke(p); c.drawCircle(10f, 10f, 6f, p); c.drawLine(14.5f, 14.5f, 20f, 20f, p); c.drawLine(7.5f, 10f, 12.5f, 10f, p); c.drawLine(10f, 7.5f, 10f, 12.5f, p) }
            Ic.ZOOM_OUT -> { stroke(p); c.drawCircle(10f, 10f, 6f, p); c.drawLine(14.5f, 14.5f, 20f, 20f, p); c.drawLine(7.5f, 10f, 12.5f, 10f, p) }
            Ic.LINK -> {
                stroke(p); c.drawRoundRect(RectF(2f, 8f, 13f, 16f), 4f, 4f, p); c.drawRoundRect(RectF(11f, 8f, 22f, 16f), 4f, 4f, p)
                if (!active) { p.color = UI.DANGER; c.drawLine(4f, 20f, 20f, 4f, p) }
            }
        }
    }
}
