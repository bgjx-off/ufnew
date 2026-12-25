package app.ultraflow

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

/** Draws the selection box over the preview and turns touches into live transform edits. */
class PreviewOverlay(ctx: Context) : View(ctx) {
    private lateinit var engine: EditorEngine
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * d; color = UI.GREEN }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xFFFFFFFF.toInt() }

    private var target: Layer? = null
    private var pinching = false
    private var startX = 0f
    private var startY = 0f
    private var moved = false
    private var ix = 0f; private var iy = 0f
    private var dist0 = 1f; private var ang0 = 0f
    private var isx = 1f; private var isy = 1f; private var irot = 0f

    fun bind(e: EditorEngine) { engine = e }

    private fun toCanvasX(px: Float) = (px / width - 0.5f) * engine.project.width
    private fun toCanvasY(py: Float) = (py / height - 0.5f) * engine.project.height

    override fun onDraw(c: Canvas) {
        if (!this::engine.isInitialized) return
        val l = engine.selected() ?: return
        if (!l.isVisual || !l.activeAt(engine.playheadUs)) return
        val xf = engine.xfOf(l) ?: return
        val k = xf.corners()
        val p = engine.project
        val path = Path()
        for (i in 0 until 4) {
            val x = (k[i * 2] / p.width + 0.5f) * width
            val y = (k[i * 2 + 1] / p.height + 0.5f) * height
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            c.drawCircle(x, y, 4 * d, dot)
        }
        path.close()
        c.drawPath(path, line)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!this::engine.isInitialized || width == 0) return false
        parent?.requestDisallowInterceptTouchEvent(true)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                moved = false; pinching = false
                val cx = toCanvasX(e.x); val cy = toCanvasY(e.y)
                val sel = engine.selected()
                val selXf = if (sel != null && sel.isVisual && sel.activeAt(engine.playheadUs)) engine.xfOf(sel) else null
                target = if (sel != null && selXf != null && selXf.contains(cx, cy)) sel else engine.hitTest(cx, cy)
                target?.let { t ->
                    if (t.id != engine.selectedId) engine.select(t.id)
                    val rel = engine.relTime(t)
                    startX = e.x; startY = e.y
                    ix = t.posX.at(rel); iy = t.posY.at(rel)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val t = engine.selected()
                if (t != null && t.isVisual && e.pointerCount >= 2) {
                    target = t
                    pinching = true; moved = true
                    val rel = engine.relTime(t)
                    dist0 = max(1f, hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)))
                    ang0 = Math.toDegrees(atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()
                    isx = t.scaleX.at(rel); isy = t.scaleY.at(rel); irot = t.rotation.at(rel)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val t = target
                if (t != null) {
                    if (pinching && e.pointerCount >= 2) {
                        val dist = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
                        val ang = Math.toDegrees(atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()
                        val f = dist / dist0
                        engine.setValues(t, "pinch${t.id}",
                            t.scaleX to clampF(isx * f, 0.01f, 20f), t.scaleY to clampF(isy * f, 0.01f, 20f), t.rotation to irot + (ang - ang0))
                    } else if (!pinching) {
                        if (!moved && hypot(e.x - startX, e.y - startY) > 6 * d) moved = true
                        if (moved) {
                            val dx = (e.x - startX) / width * engine.project.width
                            val dy = (e.y - startY) / height * engine.project.height
                            engine.setValues(t, "drag${t.id}", t.posX to ix + dx, t.posY to iy + dy)
                        }
                    }
                    invalidate()
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // after a pinch, ignore the remaining finger until it lifts
                if (pinching) { target = null }
            }
            MotionEvent.ACTION_UP -> {
                if (!moved && target == null) engine.select(null)
                target = null; pinching = false
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { target = null; pinching = false }
        }
        return true
    }
}
