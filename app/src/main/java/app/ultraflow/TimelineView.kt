package app.ultraflow

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Multi-track timeline. Time maps linearly to x, with no padding after the last clip.
 * Scrolling and zooming only move the viewport; they never touch playback.
 */
class TimelineView(ctx: Context) : View(ctx) {
    private lateinit var engine: EditorEngine

    private enum class Mode { NONE, SCRUB, PAN, MOVE, TRIM_L, TRIM_R, PINCH, REORDER, RAIL }

    private val d = resources.displayMetrics.density
    private val rulerH = 28 * d
    private val rowH = 40 * d
    private val rowGap = 4 * d
    private val rowStride = rowH + rowGap
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val minPx = 6 * d / 1e6f
    private val maxPx = 900 * d / 1e6f

    private var pxPerUs = 70 * d / 1e6f
    /** The playhead stays in the middle and time moves under it, so this follows from the playhead. */
    private val scrollX0: Float get() = engine.playheadUs * pxPerUs - width / 2f
    private var scrollY0 = 0f
    private var mode = Mode.NONE
    private var touching = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var hitLayer: Layer? = null
    private var downStart = 0L
    private var downEnd = 0L
    private var downDur = 0L
    private var initialZoomDone = false

    private val scroller = OverScroller(ctx)
    private var velocity: VelocityTracker? = null
    private val scale = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean { zoomBy(det.scaleFactor); return true }
    })

    /** Holding a clip still starts multi-select with that layer ticked. */
    private val longPress = Runnable {
        val l = hitLayer
        if (touching && !moved && l != null && (mode == Mode.PAN || mode == Mode.MOVE)) {
            mode = Mode.NONE
            engine.toggleMark(l.id)
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
    }

    private fun dragRow(y: Float) {
        val l = hitLayer ?: return
        val count = engine.project.layers.size
        if (count < 2) return
        val row = ((y - rulerH + scrollY0) / rowStride).toInt().coerceIn(0, count - 1)
        val target = layerAtRow(row) ?: return
        if (target !== l) engine.reorderLayer(l, engine.project.layers.indexOf(target))
    }

    private val railW = 40 * d
    private val handleW = 34 * d

    /** Visibility (or tick) pill on the left of each row, drag handle on the right, and the move readout. */
    private fun drawControls(c: Canvas) {
        c.save()
        c.clipRect(0f, rulerH, width.toFloat(), height.toFloat())
        for (i in 0 until engine.project.layers.size) {
            val l = layerAtRow(i) ?: continue
            val top = rowsTop(i)
            val mid = top + rowH / 2f
            val ticked = l.id in engine.marked
            paint.style = Paint.Style.FILL
            paint.color = if (ticked) UI.GREEN else UI.SURFACE3
            rect.set(-12 * d, top + 3 * d, railW, top + rowH - 3 * d)
            c.drawRoundRect(rect, 16 * d, 16 * d, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f * d
            paint.color = if (ticked) UI.BG else if (l.visible) UI.TEXT else UI.MUTED
            val cx = railW / 2f
            if (engine.marked.isNotEmpty()) {
                c.drawCircle(cx, mid, 8 * d, paint)
                if (ticked) { c.drawLine(cx - 4 * d, mid, cx - d, mid + 3 * d, paint); c.drawLine(cx - d, mid + 3 * d, cx + 4 * d, mid - 3 * d, paint) }
            } else {
                rect.set(cx - 9 * d, mid - 5 * d, cx + 9 * d, mid + 5 * d)
                c.drawOval(rect, paint)
                c.drawCircle(cx, mid, 2.5f * d, paint)
                if (!l.visible) c.drawLine(cx - 8 * d, mid + 7 * d, cx + 8 * d, mid - 7 * d, paint)
            }
            paint.color = UI.MUTED
            for (k in -1..1) c.drawLine(width - 24 * d, mid + k * 5 * d, width - 10 * d, mid + k * 5 * d, paint)
        }
        paint.style = Paint.Style.FILL
        c.restore()
        val moving = hitLayer
        if (mode == Mode.MOVE && moved && moving != null) {
            val delta = moving.startUs - downStart
            val sign = if (delta < 0) "-" else "+"
            text.color = UI.GREEN
            c.drawText("Start ${UI.formatTime(moving.startUs)}   $sign${UI.formatTime(abs(delta))}", 8 * d, rulerH - 9 * d, text)
        }
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11 * d; typeface = Typeface.DEFAULT_BOLD }
    private val rect = RectF()

    fun bind(e: EditorEngine) { engine = e }

    private fun timeToX(us: Long) = us * pxPerUs - scrollX0
    private fun xToTime(x: Float): Long = ((x + scrollX0) / pxPerUs).toLong().coerceAtLeast(0L)

    private fun rowsTop(i: Int) = rulerH + i * rowStride - scrollY0
    private fun layerAtRow(i: Int): Layer? { val n = engine.project.layers.size; return if (i in 0 until n) engine.project.layers[n - 1 - i] else null }

    private fun layerAt(x: Float, y: Float): Layer? {
        if (y < rulerH) return null
        val row = ((y - rulerH + scrollY0) / rowStride).toInt()
        val inRow = (y - rulerH + scrollY0) - row * rowStride
        if (inRow > rowH) return null
        val l = layerAtRow(row) ?: return null
        val x0 = timeToX(l.startUs); val x1 = timeToX(l.endUs)
        return if (x >= x0 - 6 * d && x <= x1 + 6 * d) l else null
    }

    private fun clampScroll() {
        val contentH = engine.project.layers.size * rowStride
        scrollY0 = scrollY0.coerceIn(0f, max(0f, contentH - (height - rulerH)))
    }

    fun zoomBy(factor: Float) {
        pxPerUs = (pxPerUs * factor).coerceIn(minPx, maxPx)
        invalidate()
    }

    /** Zooms so the whole project fits on either side of the playhead. */
    fun fitToDuration() {
        val dur = engine.durationUs
        if (dur > 0 && width > 0) { pxPerUs = (width / 2f / dur).coerceIn(minPx, maxPx); invalidate() }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (!initialZoomDone && w > 0 && this::engine.isInitialized) {
            initialZoomDone = true
            val dur = engine.durationUs
            if (dur > 0 && dur * pxPerUs < w) pxPerUs = (w.toFloat() / dur).coerceIn(minPx, 160 * d / 1e6f)
        }
    }

    // ------------------------------------------------------------------ drawing

    private fun colorFor(t: LayerType) = when (t) {
        LayerType.VIDEO -> 0xFF1F6B47.toInt(); LayerType.IMAGE -> 0xFF2A5E8C.toInt(); LayerType.TEXT -> 0xFF8C5A2A.toInt()
        LayerType.AUDIO -> 0xFF6A3D8C.toInt(); LayerType.EFFECT -> 0xFF8C2A63.toInt(); LayerType.SHAPE -> 0xFF5E5E2A.toInt()
    }

    override fun onDraw(c: Canvas) {
        if (!this::engine.isInitialized) return
        clampScroll()
        c.drawColor(UI.SURFACE)
        val p = engine.project
        val n = p.layers.size
        c.save()
        c.clipRect(0f, rulerH, width.toFloat(), height.toFloat())
        val sel = engine.selectedId
        for (i in 0 until n) {
            val l = layerAtRow(i) ?: continue
            val top = rowsTop(i)
            if (top + rowH < rulerH || top > height) continue
            val x0 = timeToX(l.startUs); val x1 = timeToX(l.endUs)
            if (x1 < 0 || x0 > width) continue
            val selected = l.id == sel
            val media = p.mediaOf(l)
            val missing = media?.missing == true
            rect.set(x0, top, max(x1, x0 + 3 * d), top + rowH)
            paint.style = Paint.Style.FILL
            paint.color = if (missing) 0xFF6A1F1F.toInt() else colorFor(l.type)
            if (!l.visible) paint.alpha = 110
            c.drawRoundRect(rect, 7 * d, 7 * d, paint)
            paint.alpha = 255
            if (l.type == LayerType.AUDIO && media != null) drawWave(c, l, media.path, rect)
            c.save()
            c.clipRect(rect)
            text.color = 0xFFFFFFFF.toInt()
            val label = (if (missing) "! " else "") + l.displayName() + (if (l.effects.isNotEmpty() && l.type != LayerType.EFFECT) "  ✦" else "")
            c.drawText(label, max(rect.left, 0f) + 8 * d, top + rowH / 2f + 4 * d, text)
            c.restore()
            if (selected) {
                paint.style = Paint.Style.STROKE; paint.strokeWidth = 2 * d; paint.color = UI.GREEN
                c.drawRoundRect(rect, 7 * d, 7 * d, paint)
                paint.style = Paint.Style.FILL
                val hw = min(5 * d, rect.width() / 6f)
                rect.set(x0, top + 6 * d, x0 + hw, top + rowH - 6 * d); c.drawRoundRect(rect, 2 * d, 2 * d, paint)
                rect.set(x1 - hw, top + 6 * d, x1, top + rowH - 6 * d); c.drawRoundRect(rect, 2 * d, 2 * d, paint)
                drawKeys(c, l, x0, top)
            }
        }
        c.restore()
        drawRuler(c)
        val px = timeToX(engine.playheadUs)
        if (px >= -4 && px <= width + 4) {
            paint.color = UI.GREEN; paint.style = Paint.Style.FILL; paint.strokeWidth = 2 * d
            c.drawLine(px, 0f, px, height.toFloat(), paint)
            val tri = Path(); tri.moveTo(px - 6 * d, 0f); tri.lineTo(px + 6 * d, 0f); tri.lineTo(px, 9 * d); tri.close()
            c.drawPath(tri, paint)
        }
        if (n == 0) {
            text.color = UI.MUTED
            c.drawText("Tap + to add your first layer", 14 * d, rulerH + 30 * d, text)
        }
        // follow the playhead while playing, unless the user is dragging the timeline
        if (engine.playing && !touching) {
            postInvalidateOnAnimation()
        }
        drawControls(c)
    }

    private fun drawKeys(c: Canvas, l: Layer, x0: Float, top: Float) {
        val times = HashSet<Long>()
        for (t in l.allTracks()) for (k in t.keys) times.add(k.timeUs)
        if (times.isEmpty()) return
        paint.color = UI.GREEN
        paint.style = Paint.Style.FILL
        for (t in times) {
            val x = x0 + t * pxPerUs
            val y = top + rowH - 7 * d
            val s = 3.5f * d
            val path = Path(); path.moveTo(x, y - s); path.lineTo(x + s, y); path.lineTo(x, y + s); path.lineTo(x - s, y); path.close()
            c.drawPath(path, paint)
        }
    }

    private fun drawWave(c: Canvas, l: Layer, path: String, r: RectF) {
        val peaks = AudioCache.peaks(path) ?: return
        paint.color = 0x88FFFFFF.toInt()
        paint.strokeWidth = max(1f, d)
        val mid = (r.top + r.bottom) / 2f
        var x = max(r.left, 0f)
        val end = min(r.right, width.toFloat())
        val step = max(2f, 2 * d)
        while (x < end) {
            val tl = ((x + scrollX0) / pxPerUs).toLong() - l.startUs
            val src = l.sourceInUs + (tl * l.speed).toLong()
            val idx = (src / 10_000L).toInt()
            if (idx in peaks.indices) {
                val a = peaks[idx] / 127f * (rowH * 0.42f)
                c.drawLine(x, mid - a, x, mid + a, paint)
            }
            x += step
        }
    }

    private fun drawRuler(c: Canvas) {
        paint.style = Paint.Style.FILL
        paint.color = UI.SURFACE2
        c.drawRect(0f, 0f, width.toFloat(), rulerH, paint)
        val steps = longArrayOf(100_000, 200_000, 500_000, 1_000_000, 2_000_000, 5_000_000, 10_000_000, 30_000_000, 60_000_000, 300_000_000)
        var step = steps.last()
        for (s in steps) if (s * pxPerUs >= 56 * d) { step = s; break }
        val first = (scrollX0 / pxPerUs / step).toLong() * step
        text.color = UI.MUTED
        paint.color = 0xFF55555A.toInt()
        paint.strokeWidth = d
        var t = first
        val endT = ((scrollX0 + width) / pxPerUs).toLong()
        while (t <= endT) {
            val x = timeToX(t)
            c.drawLine(x, rulerH - 8 * d, x, rulerH, paint)
            val sub = step / 2
            c.drawLine(timeToX(t + sub), rulerH - 4 * d, timeToX(t + sub), rulerH, paint)
            c.drawText(UI.formatTime(t), x + 3 * d, rulerH - 12 * d, text)
            t += step
        }
    }

    // ------------------------------------------------------------------ touch

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            engine.seek((scroller.currX / pxPerUs).toLong(), !scroller.isFinished); postInvalidateOnAnimation()
        }
    }

    private fun snap(us: Long, self: Layer): Long {
        val tol = (8 * d / pxPerUs).toLong()
        var best = us
        var bestD = tol + 1
        fun consider(t: Long) { val dd = abs(t - us); if (dd < bestD) { bestD = dd; best = t } }
        consider(engine.playheadUs); consider(0L)
        for (l in engine.project.layers) if (l !== self) { consider(l.startUs); consider(l.endUs) }
        return best
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!this::engine.isInitialized) return false
        scale.onTouchEvent(e)
        if (scale.isInProgress) { removeCallbacks(longPress); mode = Mode.PINCH; return true }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                parent?.requestDisallowInterceptTouchEvent(true)
                touching = true; moved = false
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                velocity?.recycle(); velocity = VelocityTracker.obtain(); velocity?.addMovement(e)
                hitLayer = layerAt(e.x, e.y)
                removeCallbacks(longPress)
                if (hitLayer != null) postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                mode = Mode.NONE
                val rowLayer = if (e.y < rulerH) null else layerAtRow(((e.y - rulerH + scrollY0) / rowStride).toInt())
                if (e.y < rulerH) { mode = Mode.SCRUB; engine.seek(xToTime(e.x), true) }
                else if (rowLayer != null && (e.x < railW || e.x > width - handleW)) {
                    removeCallbacks(longPress)
                    hitLayer = rowLayer
                    mode = if (e.x < railW) Mode.RAIL else Mode.REORDER
                } else if (engine.marked.isNotEmpty()) mode = Mode.PAN
                else {
                    val h = hitLayer
                    if (h != null && h.id == engine.selectedId) {
                        val x0 = timeToX(h.startUs); val x1 = timeToX(h.endUs)
                        val hz = min(22 * d, (x1 - x0) / 3f)
                        mode = if (e.x - x0 < hz) Mode.TRIM_L else if (x1 - e.x < hz) Mode.TRIM_R else Mode.MOVE
                        downStart = h.startUs; downEnd = h.endUs; downDur = h.durationUs
                    } else mode = Mode.PAN
                }
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                val dx = e.x - lastX; val dy = e.y - lastY
                if (!moved && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) { moved = true; removeCallbacks(longPress) }
                lastX = e.x; lastY = e.y
                when (mode) {
                    Mode.SCRUB -> engine.seek(xToTime(e.x), true)
                    Mode.PAN -> if (moved) { scrollY0 -= dy; clampScroll(); engine.seek(engine.playheadUs - (dx / pxPerUs).toLong(), true); invalidate() }
                    Mode.MOVE -> if (moved) hitLayer?.let { l ->
                        val raw = downStart + ((e.x - downX) / pxPerUs).toLong()
                        var ns = snap(max(0L, raw), l)
                        val endSnap = snap(max(0L, raw) + downDur, l) - downDur
                        if (abs(endSnap - raw) < abs(ns - raw)) ns = endSnap
                        engine.moveLayer(l, max(0L, ns))
                    }
                    Mode.TRIM_L -> if (moved) hitLayer?.let { engine.trimStart(it, snap(downStart + ((e.x - downX) / pxPerUs).toLong(), it)) }
                    Mode.TRIM_R -> if (moved) hitLayer?.let { engine.trimEnd(it, snap(downEnd + ((e.x - downX) / pxPerUs).toLong(), it)) }
                    Mode.REORDER -> dragRow(e.y)
                    else -> {}
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touching = false
                removeCallbacks(longPress)
                velocity?.addMovement(e)
                when (mode) {
                    Mode.SCRUB -> engine.seek(xToTime(e.x), false)
                    Mode.RAIL -> if (!moved && e.actionMasked == MotionEvent.ACTION_UP) hitLayer?.let {
                        if (engine.marked.isNotEmpty()) engine.toggleMark(it.id) else engine.setVisible(it, !it.visible)
                    }
                    Mode.PAN -> if (!moved && e.actionMasked == MotionEvent.ACTION_UP) {
                        val h = hitLayer
                        if (engine.marked.isNotEmpty()) { if (h != null) engine.toggleMark(h.id) }
                        else if (h != null) engine.select(h.id) else { engine.select(null); if (e.y >= rulerH) engine.seek(xToTime(e.x), false) }
                    } else if (moved) {
                        velocity?.computeCurrentVelocity(1000)
                        val vx = velocity?.xVelocity ?: 0f
                        val contentW = (engine.durationUs * pxPerUs).toInt()
                        scroller.fling((engine.playheadUs * pxPerUs).toInt(), 0, (-vx).toInt(), 0, 0, contentW, 0, 0)
                        postInvalidateOnAnimation()
                    }
                    else -> {}
                }
                mode = Mode.NONE
                velocity?.recycle(); velocity = null
                invalidate()
            }
        }
        return true
    }
}
