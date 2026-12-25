package app.ultraflow

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.*

/** Full-page effect browser. Returns the chosen effect id in the "effect" extra. */
class EffectsLibraryActivity : Activity() {
    private var category = "All"
    private var query = ""
    private lateinit var chips: LinearLayout
    private lateinit var grid: LinearLayout

    private fun dp(v: Float) = UI.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = UI.BG
        window.navigationBarColor = UI.BG
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UI.BG)
            setPadding(dp(16f), dp(12f), dp(16f), 0)
            fitsSystemWindows = true
        }
        val bar = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        bar.addView(UI.iconButton(this, Ic.BACK) { finish() })
        bar.addView(UI.label(this, "Effects", 24f, UI.TEXT, true))
        root.addView(bar)

        val search = EditText(this).apply {
            hint = "Search effects"
            setSingleLine()
            setTextColor(UI.TEXT)
            setHintTextColor(UI.MUTED)
            background = UI.rounded(context, UI.SURFACE2, 14f)
            setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { query = s.toString().trim(); showGrid() }
        })
        root.addView(search, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8f) })

        chips = LinearLayout(this)
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) },
            LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12f); it.bottomMargin = dp(8f) })

        grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(grid) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        showChips()
        showGrid()
    }

    private fun showChips() {
        chips.removeAllViews()
        for (c in listOf("All") + EffectsLibrary.categories) {
            chips.addView(UI.chip(this, c, c == category) { category = c; showChips(); showGrid() },
                LinearLayout.LayoutParams(-2, -2).also { it.marginEnd = dp(8f) })
        }
    }

    private fun showGrid() {
        grid.removeAllViews()
        val found = EffectsLibrary.all.filter { (category == "All" || it.category == category) && it.name.contains(query, true) }
        if (found.isEmpty()) grid.addView(UI.label(this, "No effects match. Try another name or category.", 14f, UI.MUTED))
        val cardW = (resources.displayMetrics.widthPixels - dp(44f)) / 2
        for (pair in found.chunked(2)) {
            val row = LinearLayout(this)
            pair.forEachIndexed { i, def ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = UI.rounded(context, UI.SURFACE2, 16f)
                    clipToOutline = true
                    setOnClickListener {
                        setResult(RESULT_OK, Intent().putExtra("effect", def.id))
                        finish()
                    }
                }
                val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                runCatching { assets.open(def.thumbnail!!).use { img.setImageBitmap(BitmapFactory.decodeStream(it)) } }
                card.addView(img, LinearLayout.LayoutParams(-1, cardW * 3 / 4))
                card.addView(UI.label(this, def.name, 14f, UI.TEXT, true).apply { setPadding(dp(12f), dp(10f), dp(12f), dp(10f)) })
                row.addView(card, LinearLayout.LayoutParams(cardW, -2).also { if (i == 0) it.marginEnd = dp(12f) })
            }
            grid.addView(row, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(12f) })
        }
    }
}
