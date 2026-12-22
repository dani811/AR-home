package io.arhome.app

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

const val INK = 0xFF14202B.toInt()
const val MUTED = 0xFF52616E.toInt()
const val ACCENT = 0xFF0B6E4F.toInt()
const val PAPER = 0xFFF4F6F5.toInt()

fun Activity.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Activity.box(color: Int, radius: Int = 14) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

fun Activity.label(value: String, size: Float = 16f, color: Int = INK, bold: Boolean = false) = TextView(this).apply {
    text = value; textSize = size; setTextColor(color)
    if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
}

fun Activity.action(value: String, primary: Boolean = true, click: () -> Unit) = Button(this).apply {
    text = value; isAllCaps = false; textSize = 17f; minHeight = dp(54); stateListAnimator = null
    setTextColor(if (primary) Color.WHITE else INK)
    background = box(if (primary) ACCENT else 0xFFDDE4E1.toInt())
    setPadding(dp(16), dp(10), dp(16), dp(10))
    setOnClickListener { click() }
}

fun Activity.field(hint: String) = EditText(this).apply {
    this.hint = hint; textSize = 17f; setTextColor(INK); setHintTextColor(MUTED); isSingleLine = true
}

fun Activity.column(padding: Int = 0) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL; setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
}

fun Activity.row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

fun ViewGroup.put(view: View, top: Int = 0, weight: Float = 0f, width: Int = ViewGroup.LayoutParams.MATCH_PARENT): View {
    val d = resources.displayMetrics.density
    addView(view, LinearLayout.LayoutParams(if (weight > 0) 0 else width, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
        topMargin = (top * d).toInt()
    })
    return view
}

/** targetSdk 36 always draws under the system bars, so content must keep clear of them and of the keyboard. */
fun View.keepClearOfBars() {
    val left = paddingLeft; val top = paddingTop; val right = paddingRight; val bottom = paddingBottom
    setOnApplyWindowInsetsListener { v, insets ->
        if (Build.VERSION.SDK_INT >= 30) {
            val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(left + i.left, top + i.top, right + i.right, bottom + i.bottom)
        } else @Suppress("DEPRECATION") {
            v.setPadding(left + insets.systemWindowInsetLeft, top + insets.systemWindowInsetTop,
                right + insets.systemWindowInsetRight, bottom + insets.systemWindowInsetBottom)
        }
        insets
    }
}

fun Activity.lightBars() {
    if (Build.VERSION.SDK_INT >= 30) {
        val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(light, light)
    }
}
