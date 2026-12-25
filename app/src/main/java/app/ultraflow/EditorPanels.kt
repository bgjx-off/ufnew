package app.ultraflow

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class PanelTab(val title: String) { TRANSFORM("Transform"), EFFECTS("Effects"), LAYER("Layer") }

/** Builds the property panels for the selected layer. Every control writes through [EditorEngine]. */
class EditorPanels(private val ctx: Context, private val engine: EditorEngine, private val host: Host) {
    interface Host {
        fun relink(media: MediaRef)
        fun pickEffect(layer: Layer)
    }

    private val refreshers = ArrayList<() -> Unit>()
    private val swatches = intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFFF3B30.toInt(), 0xFFFF9500.toInt(), 0xFFFFE600.toInt(),
        0xFF00FF00.toInt(), 0xFF00E5FF.toInt(), 0xFF2979FF.toInt(), 0xFFD500F9.toInt())
    private var linkScale = true

    private fun dp(v: Float) = UI.dp(ctx, v)

    /** Re-reads animated values (call when the playhead moves). */
    fun refresh() { for (r in refreshers) r() }

    fun build(tab: PanelTab, layer: Layer): View {
        refreshers.clear()
        val col = LinearLayout(ctx)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(14f), dp(4f), dp(14f), dp(14f))
        when (tab) {
            PanelTab.TRANSFORM -> transform(col, layer)
            PanelTab.EFFECTS -> effects(col, layer)
            PanelTab.LAYER -> layerTab(col, layer)
        }
        refresh()
        return col
    }

    // ------------------------------------------------------------------ building blocks

    private fun styleSeek(sb: SeekBar) {
        sb.progressTintList = ColorStateList.valueOf(UI.GREEN)
        sb.thumbTintList = ColorStateList.valueOf(UI.GREEN)
        sb.progressBackgroundTintList = ColorStateList.valueOf(UI.SURFACE3)
    }

    private fun header(parent: LinearLayout, text: String) {
        val t = UI.label(ctx, text.uppercase(), 11f, UI.MUTED, true)
        t.setPadding(0, dp(12f), 0, dp(2f))
        parent.addView(t)
    }

    /** Slider bound to an [AnimatedFloat] with an optional keyframe diamond. */
    private fun slider(parent: LinearLayout, label: String, layer: Layer, af: AnimatedFloat, lo: Float, hi: Float,
                       fmt: (Float) -> String, animatable: Boolean = true, setter: ((Float) -> Unit)? = null) {
        val row = LinearLayout(ctx)
        row.orientation = LinearLayout.HORIZONTAL
        row.setGravity(Gravity.CENTER_VERTICAL)
        val name = UI.label(ctx, label, 13f, UI.TEXT)
        name.layoutParams = LinearLayout.LayoutParams(dp(86f), LinearLayout.LayoutParams.WRAP_CONTENT)
        val sb = SeekBar(ctx)
        sb.max = 1000
        styleSeek(sb)
        sb.layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f)
        val value = UI.label(ctx, "", 12f, UI.MUTED)
        value.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        value.layoutParams = LinearLayout.LayoutParams(dp(58f), LinearLayout.LayoutParams.WRAP_CONTENT)
        row.addView(name); row.addView(sb); row.addView(value)
        var dia: IconView? = null
        if (animatable) {
            dia = IconView(ctx, Ic.DIAMOND, UI.MUTED)
            dia.layoutParams = LinearLayout.LayoutParams(dp(38f), dp(38f))
            dia.setOnClickListener { engine.toggleKeyframe(layer, af); refresh() }
            row.addView(dia)
        } else {
            row.addView(View(ctx).also { it.layoutParams = LinearLayout.LayoutParams(dp(8f), dp(8f)) })
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val v = lo + (hi - lo) * p / 1000f
                if (setter != null) setter(v) else engine.setValue(layer, af, v)
                value.text = fmt(v)
                refreshKey(dia, layer, af)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        refreshers.add {
            val v = af.at(engine.relTime(layer))
            sb.progress = (((v - lo) / (hi - lo)) * 1000f).roundToInt().coerceIn(0, 1000)
            value.text = fmt(v)
            refreshKey(dia, layer, af)
        }
        parent.addView(row)
    }

    private fun refreshKey(dia: IconView?, layer: Layer, af: AnimatedFloat) {
        dia ?: return
        dia.active = engine.hasKeyHere(layer, af)
        dia.tint = if (af.animated) UI.GREEN else UI.MUTED
        dia.invalidate()
    }

    /** Slider for a plain (non-animated) value. */
    private fun plain(parent: LinearLayout, label: String, lo: Float, hi: Float, get: () -> Float, set: (Float) -> Unit, fmt: (Float) -> String) {
        val row = LinearLayout(ctx)
        row.setGravity(Gravity.CENTER_VERTICAL)
        val name = UI.label(ctx, label, 13f, UI.TEXT)
        name.layoutParams = LinearLayout.LayoutParams(dp(86f), LinearLayout.LayoutParams.WRAP_CONTENT)
        val sb = SeekBar(ctx); sb.max = 1000; styleSeek(sb)
        sb.layoutParams = LinearLayout.LayoutParams(0, dp(40f), 1f)
        val value = UI.label(ctx, "", 12f, UI.MUTED)
        value.gravity = Gravity.END
        value.layoutParams = LinearLayout.LayoutParams(dp(66f), LinearLayout.LayoutParams.WRAP_CONTENT)
        row.addView(name); row.addView(sb); row.addView(value)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val v = lo + (hi - lo) * p / 1000f
                set(v); value.text = fmt(v)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        refreshers.add {
            val v = get()
            sb.progress = (((v - lo) / (hi - lo)) * 1000f).roundToInt().coerceIn(0, 1000)
            value.text = fmt(v)
        }
        parent.addView(row)
    }

    private fun chipRow(parent: LinearLayout, build: (LinearLayout) -> Unit) {
        val hs = HorizontalScrollView(ctx)
        hs.isHorizontalScrollBarEnabled = false
        val row = LinearLayout(ctx)
        row.setGravity(Gravity.CENTER_VERTICAL)
        row.setPadding(0, dp(4f), 0, dp(4f))
        build(row)
        hs.addView(row)
        parent.addView(hs)
    }

    private fun addChip(row: LinearLayout, text: String, selected: Boolean, onClick: () -> Unit) {
        val c = UI.chip(ctx, text, selected, onClick)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.rightMargin = dp(8f)
        row.addView(c, lp)
    }

    private fun swatchRow(parent: LinearLayout, current: () -> Int, onPick: (Int) -> Unit) {
        val row = LinearLayout(ctx)
        row.setPadding(0, dp(6f), 0, dp(6f))
        val views = ArrayList<View>()
        for (c in swatches) {
            val v = View(ctx)
            val lp = LinearLayout.LayoutParams(dp(30f), dp(30f)); lp.rightMargin = dp(8f)
            v.layoutParams = lp
            v.setOnClickListener { onPick(c); refresh() }
            views.add(v); row.addView(v)
        }
        refreshers.add {
            val cur = current() or 0xFF000000.toInt()
            for (i in swatches.indices) views[i].background = UI.rounded(ctx, swatches[i], 15f,
                if ((swatches[i] or 0xFF000000.toInt()) == cur) UI.GREEN else 0xFF555555.toInt(), if ((swatches[i] or 0xFF000000.toInt()) == cur) 3f else 1f)
        }
        val hs = HorizontalScrollView(ctx); hs.isHorizontalScrollBarEnabled = false; hs.addView(row)
        parent.addView(hs)
    }

    // ------------------------------------------------------------------ transform

    private fun pct(v: Float) = "${(v * 100).roundToInt()}%"
    private fun deg(v: Float) = "${v.roundToInt()}°"
    private fun px(v: Float) = "${v.roundToInt()}"

    private fun transform(col: LinearLayout, l: Layer) {
        val p = engine.project
        header(col, "Position")
        slider(col, "X", l, l.posX, -p.width * 1.2f, p.width * 1.2f, ::px)
        slider(col, "Y", l, l.posY, -p.height * 1.2f, p.height * 1.2f, ::px)
        header(col, "Scale")
        slider(col, "Scale X", l, l.scaleX, 0.01f, 5f, ::pct, true) { v -> if (linkScale) engine.setValues(l, l.scaleX, l.scaleX to v, l.scaleY to v) else engine.setValue(l, l.scaleX, v) }
        slider(col, "Scale Y", l, l.scaleY, 0.01f, 5f, ::pct, true) { v -> if (linkScale) engine.setValues(l, l.scaleX, l.scaleX to v, l.scaleY to v) else engine.setValue(l, l.scaleY, v) }
        chipRow(col) { r ->
            val link = IconView(ctx, Ic.LINK, UI.TEXT)
            link.layoutParams = LinearLayout.LayoutParams(dp(40f), dp(36f))
            link.active = linkScale
            link.setOnClickListener { linkScale = !linkScale; link.active = linkScale; link.invalidate() }
            r.addView(link)
            r.addView(UI.label(ctx, if (true) "Keep aspect ratio" else "", 12f, UI.MUTED))
        }
        header(col, "Rotation & opacity")
        slider(col, "Rotation", l, l.rotation, -360f, 360f, ::deg)
        slider(col, "Opacity", l, l.opacity, 0f, 1f, ::pct)
        header(col, "Anchor point")
        slider(col, "Anchor X", l, l.anchorX, 0f, 1f, ::pct)
        slider(col, "Anchor Y", l, l.anchorY, 0f, 1f, ::pct)
        header(col, "Crop")
        slider(col, "Left", l, l.cropL, 0f, 0.9f, ::pct)
        slider(col, "Top", l, l.cropT, 0f, 0.9f, ::pct)
        slider(col, "Right", l, l.cropR, 0f, 0.9f, ::pct)
        slider(col, "Bottom", l, l.cropB, 0f, 0.9f, ::pct)
        header(col, "Flip")
        chipRow(col) { r ->
            lateinit var h: TextView
            lateinit var v: TextView
            fun rebuild() {
                r.removeAllViews()
                addChip(r, "Horizontal", l.flipH) { engine.setFlip(l, !l.flipH, null); rebuild() }
                addChip(r, "Vertical", l.flipV) { engine.setFlip(l, null, !l.flipV); rebuild() }
                addChip(r, "Reset transform", false) { resetTransform(l) }
            }
            rebuild()
        }
    }

    private fun resetTransform(l: Layer) {
        engine.edit(structural = true) {
            for (k in listOf("posX", "posY", "rotation", "cropL", "cropT", "cropR", "cropB")) { val a = l.prop(k); a.keys.clear(); a.base = 0f }
            for (k in listOf("scaleX", "scaleY", "opacity")) { val a = l.prop(k); a.keys.clear(); a.base = 1f }
            for (k in listOf("anchorX", "anchorY")) { val a = l.prop(k); a.keys.clear(); a.base = 0.5f }
            l.flipH = false; l.flipV = false
        }
    }

    // ------------------------------------------------------------------ effects

    private fun effects(col: LinearLayout, l: Layer) {
        if (l.effects.isEmpty()) {
            val t = UI.label(ctx, if (l.type == LayerType.EFFECT) "This effect layer applies its effects to everything below it." else "No effects yet. Effects are applied to this layer before it is transformed.", 13f, UI.MUTED)
            t.setPadding(0, dp(10f), 0, dp(6f))
            col.addView(t)
        }
        for (inst in l.effects.toList()) {
            val def = EffectsLibrary.byId(inst.effectId) ?: continue
            val head = LinearLayout(ctx)
            head.setGravity(Gravity.CENTER_VERTICAL)
            head.setPadding(0, dp(12f), 0, dp(2f))
            val nm = UI.label(ctx, def.name, 15f, UI.GREEN, true)
            nm.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            head.addView(nm)
            head.addView(UI.label(ctx, def.category, 11f, UI.MUTED).also { it.setPadding(0, 0, dp(10f), 0) })
            val onOff = UI.chip(ctx, if (inst.enabled) "On" else "Off", inst.enabled) { engine.setEffectEnabled(inst, !inst.enabled) }
            head.addView(onOff)
            val del = IconView(ctx, Ic.TRASH, UI.DANGER)
            del.layoutParams = LinearLayout.LayoutParams(dp(40f), dp(36f))
            del.setOnClickListener { engine.removeEffect(l, inst) }
            head.addView(del)
            col.addView(head)
            chipRow(col) { r ->
                addChip(r, "Move up", false) { engine.moveEffect(l, inst, -1) }
                addChip(r, "Move down", false) { engine.moveEffect(l, inst, 1) }
                addChip(r, "Duplicate", false) { engine.duplicateEffect(l, inst) }
                addChip(r, "Reset", false) { engine.resetEffect(l, inst) }
            }
            if (def.special == EffectsLibrary.SPECIAL_TRAILS) {
                col.addView(UI.label(ctx, "Draws fading copies of the layer along its animated motion.", 11f, UI.MUTED))
            }
            for (pdef in def.params) {
                val af = inst.params.getOrPut(pdef.key) { AnimatedFloat(pdef.def) }
                when (pdef.kind) {
                    ParamKind.SLIDER -> slider(col, pdef.label, l, af, pdef.min, pdef.max, { v ->
                        val s = if (pdef.max - pdef.min <= 6f) String.format("%.2f", v) else v.roundToInt().toString()
                        s + pdef.unit
                    })
                    ParamKind.COLOR -> {
                        col.addView(UI.label(ctx, pdef.label, 12f, UI.MUTED))
                        swatchRow(col, { floatToRgb(af.base) }) { c -> engine.edit("c${inst.id}${pdef.key}") { af.base = rgbToFloat(c) } }
                    }
                    ParamKind.TOGGLE -> chipRow(col) { r ->
                        fun rebuild() { r.removeAllViews(); addChip(r, pdef.label, af.base >= 0.5f) { engine.edit { af.base = if (af.base >= 0.5f) 0f else 1f }; rebuild() } }
                        rebuild()
                    }
                }
            }
        }
        val add = UI.pill(ctx, "+  Add effect", true) { host.pickEffect(l) }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(14f)
        col.addView(add, lp)
    }


    // ------------------------------------------------------------------ layer tab

    private fun layerTab(col: LinearLayout, l: Layer) {
        val media = engine.project.mediaOf(l)
        header(col, "Layer")
        val name = EditText(ctx)
        name.setText(l.name)
        name.hint = l.displayName()
        name.setTextColor(UI.TEXT); name.setHintTextColor(UI.MUTED); name.textSize = 14f
        name.setSingleLine(true)
        name.background = UI.rounded(ctx, UI.SURFACE2, 10f)
        name.setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        name.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { if (s.toString() != l.name) engine.setName(l, s.toString()) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        col.addView(name)

        if (media?.missing == true) {
            col.addView(UI.label(ctx, "The media file for this layer is missing.", 13f, UI.DANGER).also { it.setPadding(0, dp(10f), 0, dp(4f)) })
            col.addView(UI.pill(ctx, "Relink media…", true) { host.relink(media) })
        }

        chipRow(col) { r ->
            fun rebuild() {
                r.removeAllViews()
                addChip(r, if (l.visible) "Visible" else "Hidden", l.visible) { engine.setVisible(l, !l.visible); rebuild() }
                addChip(r, "Move up", false) { engine.moveLayerInStack(l, true) }
                addChip(r, "Move down", false) { engine.moveLayerInStack(l, false) }
            }
            rebuild()
        }

        if (l.isVisual) {
            header(col, "Blend mode")
            chipRow(col) { r ->
                fun rebuild() {
                    r.removeAllViews()
                    for (b in BlendMode.values()) addChip(r, b.label, l.blend == b) { engine.setBlend(l, b); rebuild() }
                }
                rebuild()
            }
        }
        if (l.type == LayerType.EFFECT) {
            header(col, "Strength")
            slider(col, "Opacity", l, l.opacity, 0f, 1f, ::pct)
        }
        if (l.type == LayerType.VIDEO || l.type == LayerType.AUDIO) {
            header(col, "Audio & speed")
            slider(col, "Volume", l, l.volume, 0f, 2f, ::pct)
            plain(col, "Speed", 0.25f, 4f, { l.speed }, { v -> engine.setSpeed(l, (v * 20).roundToInt() / 20f) }, { String.format("%.2fx", it) })
        }
        if (l.type == LayerType.TEXT) textControls(col, l)
        if (l.type == LayerType.SHAPE) shapeControls(col, l)
    }

    private fun textControls(col: LinearLayout, l: Layer) {
        val spec = { l.text ?: TextSpec() }
        header(col, "Text")
        val et = EditText(ctx)
        et.setText(spec().text)
        et.setTextColor(UI.TEXT); et.textSize = 15f
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        et.minLines = 2
        et.gravity = Gravity.TOP
        et.background = UI.rounded(ctx, UI.SURFACE2, 10f)
        et.setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        et.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { if (s.toString() != spec().text) engine.setText(l, spec().copy(text = s.toString())) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        col.addView(et)
        header(col, "Style")
        chipRow(col) { r ->
            fun rebuild() {
                r.removeAllViews()
                addChip(r, FontCache.info(spec().fontKey).label + " ▾", true) { fontDialog(l) { rebuild() } }
                addChip(r, "Bold", spec().bold) { engine.setText(l, spec().copy(bold = !spec().bold)); rebuild() }
                addChip(r, "Italic", spec().italic) { engine.setText(l, spec().copy(italic = !spec().italic)); rebuild() }
                addChip(r, "Left", spec().align == 0) { engine.setText(l, spec().copy(align = 0)); rebuild() }
                addChip(r, "Center", spec().align == 1) { engine.setText(l, spec().copy(align = 1)); rebuild() }
                addChip(r, "Right", spec().align == 2) { engine.setText(l, spec().copy(align = 2)); rebuild() }
            }
            rebuild()
        }
        plain(col, "Size", 12f, engine.project.height * 0.4f, { spec().sizePx }, { engine.setText(l, spec().copy(sizePx = it)) }, ::px)
        plain(col, "Spacing", -0.1f, 0.6f, { spec().letterSpacing }, { engine.setText(l, spec().copy(letterSpacing = it)) }, { String.format("%.2f", it) })
        plain(col, "Wrap width", 0f, engine.project.width.toFloat(), { spec().wrapWidth }, { engine.setText(l, spec().copy(wrapWidth = if (it < 40f) 0f else it)) }, { if (it < 40f) "Auto" else it.roundToInt().toString() })
        col.addView(UI.label(ctx, "Colour", 12f, UI.MUTED))
        swatchRow(col, { spec().color }) { c -> engine.setText(l, spec().copy(color = c)) }
    }

    private fun shapeControls(col: LinearLayout, l: Layer) {
        val spec = { l.shape ?: ShapeSpec() }
        header(col, "Shape")
        chipRow(col) { r ->
            fun rebuild() {
                r.removeAllViews()
                addChip(r, "Rectangle", spec().kind == ShapeKind.RECT) { engine.setShape(l, spec().copy(kind = ShapeKind.RECT)); rebuild() }
                addChip(r, "Rounded", spec().kind == ShapeKind.ROUNDED) { engine.setShape(l, spec().copy(kind = ShapeKind.ROUNDED)); rebuild() }
                addChip(r, "Ellipse", spec().kind == ShapeKind.ELLIPSE) { engine.setShape(l, spec().copy(kind = ShapeKind.ELLIPSE)); rebuild() }
            }
            rebuild()
        }
        val maxDim = max(engine.project.width, engine.project.height) * 1.5f
        plain(col, "Width", 10f, maxDim, { spec().w }, { engine.setShape(l, spec().copy(w = it)) }, ::px)
        plain(col, "Height", 10f, maxDim, { spec().h }, { engine.setShape(l, spec().copy(h = it)) }, ::px)
        plain(col, "Corner", 0f, min(spec().w, spec().h) / 2f + 1f, { spec().corner }, { engine.setShape(l, spec().copy(corner = it)) }, ::px)
        col.addView(UI.label(ctx, "Colour", 12f, UI.MUTED))
        swatchRow(col, { spec().color }) { c -> engine.setShape(l, spec().copy(color = c)) }
    }

    private fun fontDialog(l: Layer, done: () -> Unit) {
        val names = FontCache.fonts.map { it.label }.toTypedArray()
        AlertDialog.Builder(ctx).setTitle("Font").setItems(names) { _, i ->
            engine.setText(l, (l.text ?: TextSpec()).copy(fontKey = FontCache.fonts[i].key))
            done()
        }.show()
    }
}
