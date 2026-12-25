package app.ultraflow

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The editor screen: preview, transport, timeline and tool panels. All state lives in [EditorEngine]. */
class EditorActivity : Activity(), EditorPanels.Host {
    companion object {
        const val EXTRA_ID = "projectId"
        private const val REQ_MEDIA = 1
        private const val REQ_AUDIO = 2
        private const val REQ_RELINK = 3
        private const val REQ_PERM = 10
        private const val REQ_EFFECT = 4
    }

    private lateinit var store: ProjectStore
    private lateinit var engine: EditorEngine
    private lateinit var renderer: PreviewRenderer
    private lateinit var panels: EditorPanels
    private lateinit var timeline: TimelineView
    private lateinit var overlay: PreviewOverlay
    private lateinit var surface: SurfaceView
    private lateinit var holder: FrameLayout
    private lateinit var previewBox: FrameLayout
    private lateinit var title: TextView
    private lateinit var timeLabel: TextView
    private lateinit var playBtn: IconView
    private lateinit var undoBtn: IconView
    private lateinit var redoBtn: IconView
    private lateinit var toolbar: LinearLayout
    private lateinit var addSheet: LinearLayout
    private lateinit var multiMenu: LinearLayout
    private lateinit var addButton: TextView
    private lateinit var panelBox: LinearLayout
    private lateinit var panelBody: ScrollView
    private lateinit var tabRow: LinearLayout
    private var panelOpen = false
    private var tab = PanelTab.TRANSFORM
    private var relinkTarget: MediaRef? = null
    private val exporter = ExportEngine()
    private var pendingExport: ExportSettings? = null
    private var exportDialog: AlertDialog? = null

    private fun dp(v: Float) = UI.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FontCache.init(this); AudioCache.init(this)
        store = ProjectStore(this)
        engine = EditorEngine(store)
        renderer = PreviewRenderer { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() } }
        engine.renderer = renderer
        val id = intent.getStringExtra(EXTRA_ID)
        if (id == null || !engine.load(id)) {
            Toast.makeText(this, "This project could not be opened", Toast.LENGTH_LONG).show()
            finish(); return
        }
        window.statusBarColor = UI.BG
        window.navigationBarColor = UI.BG
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        buildUi()
        engine.listeners.add(listener)
        updateAll()
    }

    // ------------------------------------------------------------------ UI construction

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(UI.BG)

        // top bar
        val top = LinearLayout(this)
        top.setGravity(Gravity.CENTER_VERTICAL)
        top.setPadding(dp(4f), 0, dp(10f), 0)
        top.addView(UI.iconButton(this, Ic.BACK) { onBackPressed() })
        title = UI.label(this, engine.project.name, 16f, UI.TEXT, true)
        title.maxLines = 1
        title.setOnClickListener { renameDialog() }
        top.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        undoBtn = UI.iconButton(this, Ic.UNDO) { engine.undo() }
        redoBtn = UI.iconButton(this, Ic.REDO) { engine.redo() }
        val exp = UI.pill(this, "Export", true) { showExportDialog() }
        top.addView(exp, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38f)).also { it.leftMargin = dp(6f) })
        root.addView(top, LinearLayout.LayoutParams(-1, dp(46f)))

        // preview
        previewBox = FrameLayout(this)
        previewBox.setBackgroundColor(0xFF050505.toInt())
        holder = FrameLayout(this)
        surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hgt: Int) { renderer.setSurface(h.surface, w, hgt); renderer.render(engine.playheadUs, true) }
            override fun surfaceDestroyed(h: SurfaceHolder) { renderer.setSurface(null, 0, 0) }
        })
        holder.addView(surface, FrameLayout.LayoutParams(-1, -1))
        overlay = PreviewOverlay(this)
        overlay.bind(engine)
        holder.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        previewBox.addView(holder, FrameLayout.LayoutParams(10, 10, Gravity.CENTER))
        previewBox.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob -> if (r - l != orr - ol || b - t != ob - ot) fitPreview() }
        root.addView(previewBox, LinearLayout.LayoutParams(-1, 0, 1f))

        // play bar: time on the left, undo / play / redo in the middle, zoom on the right
        val bar = LinearLayout(this)
        bar.setGravity(Gravity.CENTER_VERTICAL)
        bar.setPadding(dp(8f), 0, dp(4f), 0)
        timeLabel = UI.label(this, "0:00.0 / 0:00.0", 12f, UI.MUTED)
        bar.addView(timeLabel, LinearLayout.LayoutParams(0, -2, 1f))
        undoBtn.layoutParams = LinearLayout.LayoutParams(dp(36f), dp(40f))
        redoBtn.layoutParams = LinearLayout.LayoutParams(dp(36f), dp(40f))
        playBtn = UI.iconButton(this, Ic.PLAY) { engine.togglePlay() }
        bar.addView(undoBtn); bar.addView(redoBtn)
        bar.addView(UI.chip(this, "|<", false) { engine.jumpToEdit(false) })
        bar.addView(playBtn)
        bar.addView(UI.chip(this, ">|", false) { engine.jumpToEdit(true) })
        val zoom = LinearLayout(this)
        zoom.setGravity(Gravity.CENTER_VERTICAL or Gravity.END)
        zoom.addView(UI.chip(this, "Fit", false) { timeline.fitToDuration() })
        bar.addView(zoom, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(bar, LinearLayout.LayoutParams(-1, dp(46f)))

        // lower area: fixed height, so the preview keeps its size when a panel opens
        val bottom = FrameLayout(this)
        bottom.setBackgroundColor(UI.SURFACE)
        val editing = LinearLayout(this)
        editing.orientation = LinearLayout.VERTICAL
        timeline = TimelineView(this)
        timeline.bind(engine)
        editing.addView(timeline, LinearLayout.LayoutParams(-1, 0, 1f))
        toolbar = buildLayerMenu()
        editing.addView(toolbar, LinearLayout.LayoutParams(-1, -2))
        bottom.addView(editing, FrameLayout.LayoutParams(-1, -1))

        multiMenu = tiles(
            listOf<Pair<String, () -> Unit>>(
                "Cancel" to { engine.clearMarks() }, "Delete" to { engine.deleteMarked() }),
            listOf<Pair<String, () -> Unit>>(
                "Trim start" to { engine.trimStartMarked() }, "Split" to { engine.splitMarked() }, "Trim end" to { engine.trimEndMarked() }),
            listOf<Pair<String, () -> Unit>>(
                "Align starts" to { engine.alignStartsMarked() }, "Sequence" to { engine.sequenceMarked() }, "Align ends" to { engine.alignEndsMarked() }))
        multiMenu.visibility = View.GONE
        editing.addView(multiMenu, LinearLayout.LayoutParams(-1, -2))

        // nothing selected: a round add button that opens the add sheet
        addSheet = buildAddSheet()
        bottom.addView(addSheet, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        addButton = UI.label(this, "+", 30f, UI.GREEN)
        addButton.gravity = Gravity.CENTER
        addButton.background = UI.rounded(this, UI.SURFACE2, 28f, UI.GREEN, 1.5f)
        addButton.setOnClickListener { addSheet.visibility = View.VISIBLE; addButton.visibility = View.GONE }
        bottom.addView(addButton, FrameLayout.LayoutParams(dp(56f), dp(56f), Gravity.BOTTOM or Gravity.END).also { it.setMargins(0, 0, dp(16f), dp(16f)) })

        panels = EditorPanels(this, engine, this)
        panelBox = LinearLayout(this)
        panelBox.orientation = LinearLayout.VERTICAL
        panelBox.visibility = View.GONE
        panelBox.setBackgroundColor(UI.SURFACE)
        panelBox.isClickable = true // keeps touches from reaching the timeline underneath
        val head = LinearLayout(this)
        head.setGravity(Gravity.CENTER_VERTICAL)
        head.setPadding(dp(8f), dp(4f), dp(4f), 0)
        tabRow = LinearLayout(this)
        val tabsScroll = HorizontalScrollView(this); tabsScroll.isHorizontalScrollBarEnabled = false; tabsScroll.addView(tabRow)
        head.addView(tabsScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(UI.iconButton(this, Ic.CLOSE, 40f) { closePanel() })
        panelBox.addView(head, LinearLayout.LayoutParams(-1, dp(46f)))
        panelBody = ScrollView(this)
        panelBox.addView(panelBody, LinearLayout.LayoutParams(-1, 0, 1f))
        bottom.addView(panelBox, FrameLayout.LayoutParams(-1, dp(220f), Gravity.BOTTOM))
        val screenDp = resources.configuration.screenHeightDp
        val lowerDp = min(340, max(260, screenDp - 330))
        root.addView(bottom, LinearLayout.LayoutParams(-1, dp(lowerDp.toFloat())))
        setContentView(root)
    }

    /** Rows of equal-width buttons. */
    private fun tiles(vararg rows: List<Pair<String, () -> Unit>>): LinearLayout {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(8f), dp(4f), dp(8f), dp(6f))
        box.setBackgroundColor(UI.SURFACE)
        for (items in rows) {
            val row = LinearLayout(this)
            for ((label, action) in items) {
                val tile = UI.pill(this, label, false) { action() }
                tile.textSize = 12f
                tile.background = UI.rounded(this, UI.SURFACE2, 10f)
                row.addView(tile, LinearLayout.LayoutParams(0, dp(40f), 1f).also { it.setMargins(dp(3f), dp(3f), dp(3f), dp(3f)) })
            }
            box.addView(row)
        }
        return box
    }

    private fun buildLayerMenu(): LinearLayout = tiles(
        listOf<Pair<String, () -> Unit>>(
            "Trim start" to { if (!engine.trimStartToPlayhead()) toast("Move the playhead inside the layer") },
            "Split" to { engine.splitSelected(); Unit },
            "Trim end" to { if (!engine.trimEndToPlayhead()) toast("Move the playhead inside the layer") }),
        listOf<Pair<String, () -> Unit>>(
            "Move & transform" to { openPanel(PanelTab.TRANSFORM) },
            "Color & blend" to { openPanel(PanelTab.LAYER) },
            "Effects" to { openPanel(PanelTab.EFFECTS) }),
        listOf<Pair<String, () -> Unit>>(
            "Copy" to { if (engine.copySelected()) toast("Layer copied") },
            "Duplicate" to { engine.duplicateSelected() },
            "Move here" to { engine.moveSelectedToPlayhead(); Unit }),
        listOf<Pair<String, () -> Unit>>(
            "Delete" to { engine.deleteSelected() },
            "Ripple delete" to { engine.rippleDelete(); Unit }))

    private fun buildAddSheet(): LinearLayout {
        fun add(action: () -> Unit): () -> Unit = { closeAddSheet(); action() }
        val sheet = tiles(
            listOf("Shape" to add { shapeDialog() }, "Media" to add { pickMedia(false) }, "Audio" to add { pickMedia(true) }),
            listOf("Text" to add { engine.addText(); openPanel(PanelTab.LAYER) }, "Effect layer" to add { effectLayerDialog() },
                "Paste" to add { if (!engine.paste()) toast("Copy a layer from this project first") }),
            listOf("Close" to add {}))
        sheet.visibility = View.GONE
        return sheet
    }

    private fun closeAddSheet() {
        addSheet.visibility = View.GONE
        addButton.visibility = if (engine.selected() == null) View.VISIBLE else View.GONE
    }

    private fun fitPreview() {
        val p = engine.project
        val aw = previewBox.width - dp(16f)
        val ah = previewBox.height - dp(16f)
        if (aw <= 0 || ah <= 0) return
        val aspect = p.width.toFloat() / p.height
        val w: Int
        val h: Int
        if (aw.toFloat() / ah > aspect) { h = ah; w = (h * aspect).roundToInt() } else { w = aw; h = (w / aspect).roundToInt() }
        holder.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        val s = min(1f, 1080f / max(w, h))
        surface.holder.setFixedSize(max(2, (w * s).roundToInt()), max(2, (h * s).roundToInt()))
    }

    // ------------------------------------------------------------------ state sync

    private val listener = object : EditorEngine.Listener {
        override fun onProjectChanged(structural: Boolean) {
            timeline.invalidate(); overlay.invalidate()
            updateTime()
            if (structural && panelOpen) rebuildPanel() else if (panelOpen) panels.refresh()
            if (structural) updateTools()
        }
        override fun onTime(us: Long) {
            updateTime(); timeline.invalidate(); overlay.invalidate()
            if (panelOpen) panels.refresh()
        }
        override fun onSelection() {
            updateTools(); timeline.invalidate(); overlay.invalidate()
            if (panelOpen) { if (engine.selected() == null) closePanel() else rebuildPanel() }
        }
        override fun onPlayState(playing: Boolean) { playBtn.ic = if (playing) Ic.PAUSE else Ic.PLAY; playBtn.invalidate(); timeline.invalidate() }
        override fun onUndoState() { undoBtn.isEnabled = engine.canUndo; redoBtn.isEnabled = engine.canRedo }
        override fun onMessage(text: String) { Toast.makeText(this@EditorActivity, text, Toast.LENGTH_SHORT).show() }
    }

    private fun updateAll() { updateTime(); updateTools(); listener.onUndoState() }

    private fun updateTime() { timeLabel.text = UI.formatTime(engine.playheadUs) + " / " + UI.formatTime(engine.durationUs) }

    private fun updateTools() {
        val has = engine.selected() != null
        toolbar.visibility = if (has && !panelOpen) View.VISIBLE else View.GONE
        engine.marked.retainAll(engine.project.layers.map { it.id }.toSet())
        val multi = engine.marked.isNotEmpty()
        multiMenu.visibility = if (multi) View.VISIBLE else View.GONE
        if (has || multi) addSheet.visibility = View.GONE
        addButton.visibility = if (has || multi || addSheet.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        title.text = if (multi) "${engine.marked.size} layers selected" else engine.project.name
    }

    // ------------------------------------------------------------------ panels

    private fun availableTabs(l: Layer): List<PanelTab> = when (l.type) {
        LayerType.AUDIO -> listOf(PanelTab.LAYER)
        LayerType.EFFECT -> listOf(PanelTab.EFFECTS, PanelTab.LAYER)
        else -> listOf(PanelTab.TRANSFORM, PanelTab.EFFECTS, PanelTab.LAYER)
    }

    private fun openPanel(t: PanelTab) {
        val l = engine.selected() ?: return
        tab = if (t in availableTabs(l)) t else availableTabs(l)[0]
        panelOpen = true
        toolbar.visibility = View.GONE
        panelBox.visibility = View.VISIBLE
        rebuildPanel()
    }

    private fun closePanel() {
        panelOpen = false
        panelBox.visibility = View.GONE
        updateTools()
    }

    private fun rebuildPanel() {
        val l = engine.selected()
        if (l == null) { closePanel(); return }
        val tabs = availableTabs(l)
        if (tab !in tabs) tab = tabs[0]
        tabRow.removeAllViews()
        for (t in tabs) {
            val c = UI.chip(this, t.title, t == tab) { tab = t; rebuildPanel() }
            tabRow.addView(c, LinearLayout.LayoutParams(-2, -2).also { it.rightMargin = dp(8f) })
        }
        val scrollY = panelBody.scrollY
        panelBody.removeAllViews()
        panelBody.addView(panels.build(tab, l))
        panelBody.post { panelBody.scrollTo(0, scrollY) }
    }

    private var effectTarget: String? = null

    override fun pickEffect(layer: Layer) {
        effectTarget = layer.id
        startActivityForResult(Intent(this, EffectsLibraryActivity::class.java), REQ_EFFECT)
    }

    private fun shapeDialog() {
        val names = arrayOf("Rectangle", "Rounded rectangle", "Ellipse")
        AlertDialog.Builder(this).setTitle("Add shape").setItems(names) { _, i ->
            engine.addShape(when (i) { 0 -> ShapeKind.RECT; 1 -> ShapeKind.ROUNDED; else -> ShapeKind.ELLIPSE })
            openPanel(PanelTab.LAYER)
        }.show()
    }

    private fun effectLayerDialog() {
        AlertDialog.Builder(this).setTitle("Effect layer").setMessage("An effect layer applies its effects to every layer below it.")
            .setPositiveButton("Add") { _, _ -> engine.addEffectLayer(null); pickEffect(engine.selected() ?: return@setPositiveButton) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun renameDialog() {
        val et = EditText(this)
        et.setText(engine.project.name); et.setSelectAllOnFocus(true); et.setSingleLine(true)
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        AlertDialog.Builder(this).setTitle("Project name").setView(et)
            .setPositiveButton("Save") { _, _ ->
                val n = et.text.toString().trim()
                if (n.isNotEmpty()) { engine.edit("rename") { it.name = n }; title.text = n }
            }.setNegativeButton("Cancel", null).show()
    }

    // ------------------------------------------------------------------ media import

    private fun pickMedia(audio: Boolean) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        i.putExtra(Intent.EXTRA_MIME_TYPES, if (audio) arrayOf("audio/*") else arrayOf("video/*", "image/*"))
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try { startActivityForResult(i, if (audio) REQ_AUDIO else REQ_MEDIA) } catch (e: Exception) { toast("No file picker available") }
    }

    override fun relink(media: MediaRef) {
        relinkTarget = media
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        i.putExtra(Intent.EXTRA_MIME_TYPES, when (media.kind) { MediaKind.VIDEO -> arrayOf("video/*"); MediaKind.IMAGE -> arrayOf("image/*"); MediaKind.AUDIO -> arrayOf("audio/*") })
        try { startActivityForResult(i, REQ_RELINK) } catch (e: Exception) { toast("No file picker available") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_EFFECT) {
            val def = data?.getStringExtra("effect")?.let { EffectsLibrary.byId(it) } ?: return
            val layer = engine.project.layerById(effectTarget) ?: return
            engine.addEffect(layer, def)
            openPanel(PanelTab.EFFECTS)
            return
        }
        if (resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        if (uris.isEmpty()) return
        if (requestCode == REQ_RELINK) {
            val target = relinkTarget ?: return
            val dlg = busy("Relinking media…")
            Thread {
                try { store.relink(engine.project.id, target, uris[0]); runOnUiThread { dlg.dismiss(); engine.mediaRelinked() } }
                catch (e: Exception) { runOnUiThread { dlg.dismiss(); toast("Could not relink: ${e.message}") } }
            }.start()
            return
        }
        if (requestCode == REQ_MEDIA || requestCode == REQ_AUDIO) importUris(uris)
    }

    private fun importUris(uris: List<Uri>) {
        val dlg = busy("Importing media…")
        Thread {
            val refs = ArrayList<MediaRef>()
            for (u in uris) {
                try { refs.add(store.importMedia(engine.project.id, u)) }
                catch (e: Exception) { runOnUiThread { toast("Skipped: ${e.message}") } }
            }
            runOnUiThread {
                dlg.dismiss()
                val originalHead = engine.playheadUs
                for ((i, r) in refs.withIndex()) {
                    val l = engine.addMedia(r)
                    if (i < refs.size - 1 && l != null) engine.seek(l.endUs)
                }
                if (refs.size > 1) engine.seek(originalHead)
                if (refs.isNotEmpty()) engine.requestThumbnail()
            }
        }.start()
    }

    private fun busy(msg: String): AlertDialog {
        val row = LinearLayout(this)
        row.setGravity(Gravity.CENTER_VERTICAL)
        row.setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
        row.addView(ProgressBar(this), LinearLayout.LayoutParams(dp(36f), dp(36f)))
        row.addView(UI.label(this, msg, 15f, UI.TEXT), LinearLayout.LayoutParams(-2, -2).also { it.leftMargin = dp(16f) })
        return AlertDialog.Builder(this).setView(row).setCancelable(false).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------------ export

    private fun showExportDialog() {
        engine.pause()
        val p = engine.project
        if (p.durationUs <= 0) { toast("Add something to the timeline before exporting"); return }
        var shortSide = 1080
        var customSide = 720
        var custom = false
        var fps = if (p.fps in setOf(24, 30, 60)) p.fps else 30
        var userBitrate = false
        var mbps = 8f

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20f), dp(12f), dp(20f), dp(4f))
        val summary = UI.label(this, "", 13f, UI.GREEN)
        val bitLabel = UI.label(this, "", 13f, UI.TEXT)
        val customBox = EditText(this)
        customBox.inputType = InputType.TYPE_CLASS_NUMBER
        customBox.hint = "Short side in pixels (144–4320)"
        customBox.setTextColor(UI.TEXT); customBox.setHintTextColor(UI.MUTED)
        customBox.visibility = View.GONE
        val seek = SeekBar(this)
        seek.max = 590
        val resRow = LinearLayout(this)
        val fpsRow = LinearLayout(this)

        fun side() = if (custom) customSide else shortSide
        fun size() = ExportCaps.fitSize(p.width, p.height, side())
        fun refreshSummary() {
            val (w, h) = size()
            if (!userBitrate) { mbps = ExportCaps.suggestBitrate(w, h, fps) / 1_000_000f; seek.progress = ((mbps - 1f) * 10f).roundToInt().coerceIn(0, 590) }
            bitLabel.text = "Bitrate: " + String.format(Locale.US, "%.1f Mbps", mbps)
            summary.text = "${w}×$h  •  $fps fps  •  ${UI.formatTime(p.durationUs)}  •  MP4 (H.264 + AAC)"
        }
        fun rebuildChips() {
            resRow.removeAllViews(); fpsRow.removeAllViews()
            for ((label, v) in listOf("480p" to 480, "720p" to 720, "1080p" to 1080)) {
                resRow.addView(UI.chip(this, label, !custom && shortSide == v) { custom = false; shortSide = v; customBox.visibility = View.GONE; rebuildChips(); refreshSummary() },
                    LinearLayout.LayoutParams(-2, -2).also { it.rightMargin = dp(8f) })
            }
            resRow.addView(UI.chip(this, "Custom", custom) { custom = true; customBox.visibility = View.VISIBLE; rebuildChips(); refreshSummary() })
            for (f in listOf(24, 30, 60)) fpsRow.addView(UI.chip(this, "$f fps", fps == f) { fps = f; rebuildChips(); refreshSummary() },
                LinearLayout.LayoutParams(-2, -2).also { it.rightMargin = dp(8f) })
        }
        customBox.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { customSide = (s.toString().toIntOrNull() ?: 720).coerceIn(144, 4320); refreshSummary() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, pr: Int, fromUser: Boolean) {
                if (!fromUser) return
                userBitrate = true; mbps = 1f + pr / 10f
                bitLabel.text = "Bitrate: " + String.format(Locale.US, "%.1f Mbps", mbps)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        col.addView(UI.label(this, "Resolution", 12f, UI.MUTED)); col.addView(resRow); col.addView(customBox)
        col.addView(UI.label(this, "Frame rate", 12f, UI.MUTED).also { it.setPadding(0, dp(12f), 0, 0) }); col.addView(fpsRow)
        col.addView(bitLabel.also { it.setPadding(0, dp(14f), 0, 0) }); col.addView(seek)
        col.addView(summary.also { it.setPadding(0, dp(12f), 0, dp(8f)) })
        rebuildChips(); refreshSummary()
        AlertDialog.Builder(this).setTitle("Export video").setView(ScrollView(this).also { it.addView(col) })
            .setPositiveButton("Export") { _, _ ->
                val (w, h) = size()
                val useFps = min(fps, ExportCaps.maxFps(w, h)).also { if (it < fps) toast("This device cannot encode $fps fps at ${w}×$h; using $it fps") }
                val bitrate = ExportCaps.clampBitrate((mbps * 1_000_000f).toInt())
                val s = ExportSettings(w, h, useFps, bitrate)
                if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    pendingExport = s
                    requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_PERM)
                } else startExport(s)
            }.setNegativeButton("Cancel", null).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) pendingExport?.let { pendingExport = null; startExport(it) }
    }

    private fun startExport(s: ExportSettings) {
        engine.pause(); engine.saveNow()
        val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir, "exports")
        val safe = engine.project.name.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "Ultraflow" }
        val file = File(dir, safe + "_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4")

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(22f), dp(18f), dp(22f), dp(6f))
        val stage = UI.label(this, "Starting…", 14f, UI.TEXT)
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        bar.max = 1000
        bar.progressTintList = android.content.res.ColorStateList.valueOf(UI.GREEN)
        val pct = UI.label(this, "0%", 13f, UI.MUTED)
        col.addView(stage); col.addView(bar, LinearLayout.LayoutParams(-1, dp(24f))); col.addView(pct)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val dlg = AlertDialog.Builder(this).setTitle("Exporting").setView(col).setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> exporter.cancel() }.create()
        exportDialog = dlg
        dlg.show()
        exporter.start(engine.snapshot(), s, file, object : ExportEngine.Listener {
            override fun onProgress(fraction: Float, st: String) { stage.text = st; bar.progress = (fraction * 1000).toInt(); pct.text = "${(fraction * 100).toInt()}%" }
            override fun onFinished(file: File) {
                dlg.dismiss(); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val wait = busy("Saving to gallery…")
                Thread {
                    val (uri, where) = ExportEngine.publish(this@EditorActivity, file)
                    runOnUiThread { wait.dismiss(); exportDone(uri, where) }
                }.start()
            }
            override fun onFailed(message: String) {
                dlg.dismiss(); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                AlertDialog.Builder(this@EditorActivity).setTitle("Export failed").setMessage(message).setPositiveButton("OK", null).show()
            }
            override fun onCancelled() { dlg.dismiss(); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); toast("Export cancelled") }
        })
    }

    private fun exportDone(uri: Uri?, where: String) {
        val b = AlertDialog.Builder(this).setTitle("Export complete").setMessage("Saved to $where")
            .setPositiveButton("Close", null)
        if (uri != null) {
            b.setNeutralButton("Share") { _, _ ->
                val i = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(i, "Share video"))
            }
            b.setNegativeButton("Open") { _, _ ->
                try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (e: Exception) { toast("No video player found") }
            }
        }
        b.show()
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onBackPressed() {
        when {
            panelOpen -> closePanel()
            addSheet.visibility == View.VISIBLE -> closeAddSheet()
            engine.selected() != null -> engine.select(null)
            engine.marked.isNotEmpty() -> engine.clearMarks()
            else -> super.onBackPressed()
        }
    }

    override fun onPause() {
        super.onPause()
        if (this::engine.isInitialized && !isFinishing) {
            engine.pause(); engine.saveNow(); engine.requestThumbnail()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (this::engine.isInitialized) {
            engine.listeners.remove(listener)
            if (exportDialog?.isShowing == true) exporter.cancel()
            try { engine.requestThumbnail(); engine.finish() } catch (e: Exception) { }
            renderer.release()
        }
    }
}
