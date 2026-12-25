package app.ultraflow

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Project list, new-project dialog and Alight Motion import. */
class HomeActivity : Activity() {
    private lateinit var store: ProjectStore
    private lateinit var list: LinearLayout
    private val REQ_IMPORT = 41

    private fun dp(v: Float) = UI.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FontCache.init(this); AudioCache.init(this)
        store = ProjectStore(this)
        window.statusBarColor = UI.BG
        window.navigationBarColor = UI.BG

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(UI.BG)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20f), dp(28f), dp(20f), dp(28f))

        val brand = UI.label(this, "ULTRAFLOW", 28f, UI.GREEN, true)
        brand.letterSpacing = 0.18f
        col.addView(brand)
        col.addView(UI.label(this, "Motion & video editor", 14f, UI.MUTED).also { it.setPadding(0, dp(2f), 0, dp(24f)) })

        val create = UI.pill(this, "＋  Create New Project", true) { newProjectDialog() }
        create.textSize = 16f
        create.setPadding(dp(16f), dp(15f), dp(16f), dp(15f))
        col.addView(create, LinearLayout.LayoutParams(-1, -2))
        val imp = UI.pill(this, "Import Alight Motion Project", false) { pickImport() }
        imp.textSize = 15f
        imp.setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
        imp.background = UI.rounded(this, UI.SURFACE2, 22f, UI.GREEN, 1.5f)
        imp.setTextColor(UI.GREEN)
        col.addView(imp, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12f) })

        col.addView(UI.label(this, "Recent Projects", 18f, UI.TEXT, true).also { it.setPadding(0, dp(30f), 0, dp(10f)) })
        list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        col.addView(list, LinearLayout.LayoutParams(-1, -2))
        scroll.addView(col)
        setContentView(scroll)
    }

    override fun onResume() { super.onResume(); reload() }

    private fun reload() {
        list.removeAllViews()
        val items = store.list()
        if (items.isEmpty()) {
            val empty = LinearLayout(this)
            empty.orientation = LinearLayout.VERTICAL
            empty.setGravity(Gravity.CENTER_HORIZONTAL)
            empty.setPadding(0, dp(36f), 0, dp(36f))
            val ic = IconView(this, Ic.LAYERS, UI.MUTED)
            empty.addView(ic, LinearLayout.LayoutParams(dp(64f), dp(64f)))
            empty.addView(UI.label(this, "No projects yet", 16f, UI.TEXT, true).also { it.setPadding(0, dp(8f), 0, dp(4f)) })
            empty.addView(UI.label(this, "Create a project or import one from Alight Motion.", 13f, UI.MUTED))
            list.addView(empty, LinearLayout.LayoutParams(-1, -2))
            return
        }
        val fmt = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
        for (m in items) list.addView(row(m, fmt))
    }

    private fun row(m: ProjectMeta, fmt: SimpleDateFormat): View {
        val card = LinearLayout(this)
        card.setGravity(Gravity.CENTER_VERTICAL)
        card.setPadding(dp(10f), dp(10f), dp(4f), dp(10f))
        card.background = UI.rounded(this, UI.SURFACE2, 16f)
        card.setOnClickListener { open(m.id) }

        val thumb = ImageView(this)
        thumb.scaleType = ImageView.ScaleType.CENTER_CROP
        thumb.background = UI.rounded(this, UI.SURFACE3, 10f)
        thumb.clipToOutline = true
        val f = store.thumbFile(m.id)
        if (f.exists()) try { thumb.setImageBitmap(BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 2 })) } catch (e: Throwable) { }
        card.addView(thumb, LinearLayout.LayoutParams(dp(76f), dp(76f)))

        val info = LinearLayout(this)
        info.orientation = LinearLayout.VERTICAL
        info.setPadding(dp(14f), 0, dp(6f), 0)
        val name = UI.label(this, m.name, 16f, UI.TEXT, true)
        name.maxLines = 1
        name.ellipsize = android.text.TextUtils.TruncateAt.END
        info.addView(name)
        info.addView(UI.label(this, "${m.width}×${m.height} · ${m.fps} fps · ${UI.formatTime(m.durationUs)}", 12f, UI.MUTED).also { it.setPadding(0, dp(3f), 0, 0) })
        info.addView(UI.label(this, "Created " + fmt.format(Date(m.createdAt)), 12f, UI.MUTED))
        card.addView(info, LinearLayout.LayoutParams(0, -2, 1f))

        val more = UI.iconButton(this, Ic.MORE, 44f, UI.MUTED) {}
        more.setOnClickListener {
            AlertDialog.Builder(this).setTitle(m.name).setItems(arrayOf("Rename", "Delete")) { _, i ->
                if (i == 0) renameDialog(m) else deleteDialog(m)
            }.show()
        }
        card.addView(more)
        val lp = LinearLayout.LayoutParams(-1, -2)
        lp.bottomMargin = dp(10f)
        card.layoutParams = lp
        return card
    }

    private fun open(id: String) {
        startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_ID, id))
    }

    private fun renameDialog(m: ProjectMeta) {
        val et = EditText(this)
        et.setText(m.name); et.setSelectAllOnFocus(true); et.setSingleLine(true)
        et.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        AlertDialog.Builder(this).setTitle("Rename project").setView(et)
            .setPositiveButton("Rename") { _, _ -> val n = et.text.toString().trim(); if (n.isNotEmpty()) { store.rename(m.id, n); reload() } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun deleteDialog(m: ProjectMeta) {
        AlertDialog.Builder(this).setTitle("Delete \"${m.name}\"?").setMessage("The project and its imported media will be removed from this device.")
            .setPositiveButton("Delete") { _, _ -> store.delete(m.id); reload() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun newProjectDialog() {
        var aspect = 0
        var fps = 30
        val sizes = listOf("9:16" to (1080 to 1920), "16:9" to (1920 to 1080), "1:1" to (1080 to 1080), "4:5" to (1080 to 1350))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20f), dp(10f), dp(20f), dp(0f))
        val name = EditText(this)
        name.setText("Project " + SimpleDateFormat("MMM d", Locale.getDefault()).format(Date()))
        name.setSingleLine(true); name.setSelectAllOnFocus(true)
        name.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        col.addView(name)
        val aspectRow = LinearLayout(this)
        val fpsRow = LinearLayout(this)
        fun chips() {
            aspectRow.removeAllViews(); fpsRow.removeAllViews()
            for ((i, s) in sizes.withIndex()) aspectRow.addView(UI.chip(this, s.first, aspect == i) { aspect = i; chips() }, LinearLayout.LayoutParams(-2, -2).also { it.rightMargin = dp(8f) })
            for (f in listOf(24, 30, 60)) fpsRow.addView(UI.chip(this, "$f fps", fps == f) { fps = f; chips() }, LinearLayout.LayoutParams(-2, -2).also { it.rightMargin = dp(8f) })
        }
        chips()
        col.addView(UI.label(this, "Canvas", 12f, UI.MUTED).also { it.setPadding(0, dp(14f), 0, dp(4f)) }); col.addView(aspectRow)
        col.addView(UI.label(this, "Frame rate", 12f, UI.MUTED).also { it.setPadding(0, dp(12f), 0, dp(4f)) }); col.addView(fpsRow)
        AlertDialog.Builder(this).setTitle("New project").setView(col)
            .setPositiveButton("Create") { _, _ ->
                val (w, h) = sizes[aspect].second
                val p = store.create(name.text.toString().trim().ifEmpty { "Untitled" }, w, h, fps)
                open(p.id)
            }.setNegativeButton("Cancel", null).show()
    }

    // ------------------------------------------------------------------ Alight Motion import

    private fun pickImport() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        i.putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/octet-stream", "application/x-zip-compressed", "text/xml", "application/xml", "*/*"))
        try { startActivityForResult(i, REQ_IMPORT) } catch (e: Exception) { Toast.makeText(this, "No file picker available", Toast.LENGTH_LONG).show() }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val row = LinearLayout(this)
        row.setGravity(Gravity.CENTER_VERTICAL)
        row.setPadding(dp(20f), dp(18f), dp(20f), dp(18f))
        row.addView(ProgressBar(this), LinearLayout.LayoutParams(dp(36f), dp(36f)))
        row.addView(UI.label(this, "Reading project…", 15f, UI.TEXT), LinearLayout.LayoutParams(-2, -2).also { it.leftMargin = dp(16f) })
        val dlg = AlertDialog.Builder(this).setView(row).setCancelable(false).show()
        Thread {
            var result: ImportResult? = null
            var error: String? = null
            try { result = AlightImporter.import(this, store, uri) } catch (e: Throwable) { error = e.message ?: e.javaClass.simpleName }
            runOnUiThread {
                dlg.dismiss()
                if (isFinishing) return@runOnUiThread
                if (result != null) {
                    val r = result
                    reload()
                    AlertDialog.Builder(this).setTitle("Imported “${r.project.name}”").setMessage(r.report.summary())
                        .setPositiveButton("Open project") { _, _ -> open(r.project.id) }
                        .setNegativeButton("Later", null).show()
                } else {
                    AlertDialog.Builder(this).setTitle("Import failed").setMessage(error).setPositiveButton("OK", null).show()
                }
            }
        }.start()
    }
}
