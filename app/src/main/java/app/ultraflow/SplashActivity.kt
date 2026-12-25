package app.ultraflow

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Lightweight branded launch screen. Hands over to [HomeActivity] exactly once. */
class SplashActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launched = savedInstanceState?.getBoolean("launched") ?: false
        window.statusBarColor = UI.BG
        window.navigationBarColor = UI.BG

        val root = FrameLayout(this)
        root.setBackgroundColor(UI.BG)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setGravity(Gravity.CENTER_HORIZONTAL)
        val word = TextView(this)
        word.text = "ULTRAFLOW"
        word.setTextColor(UI.TEXT)
        word.textSize = 34f
        word.letterSpacing = 0.22f
        word.setTypeface(word.typeface, android.graphics.Typeface.BOLD)
        word.alpha = 0f
        word.translationY = UI.dpf(this, 14f)
        val bar = View(this)
        bar.setBackgroundColor(UI.GREEN)
        bar.pivotX = 0f
        bar.scaleX = 0f
        col.addView(word)
        col.addView(bar, LinearLayout.LayoutParams(UI.dp(this, 120f), UI.dp(this, 3f)).also { it.topMargin = UI.dp(this, 10f) })
        root.addView(col, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        setContentView(root)

        word.animate().alpha(1f).translationY(0f).setDuration(500).setInterpolator(DecelerateInterpolator()).start()
        bar.animate().scaleX(1f).setStartDelay(250).setDuration(600).setInterpolator(DecelerateInterpolator()).start()
        if (!launched) handler.postDelayed({ goHome() }, 1100)
    }

    private fun goHome() {
        if (launched || isFinishing) return
        launched = true
        startActivity(Intent(this, HomeActivity::class.java))
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putBoolean("launched", launched) }

    override fun onDestroy() { handler.removeCallbacksAndMessages(null); super.onDestroy() }
}
