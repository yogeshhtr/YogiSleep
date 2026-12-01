package com.yogi.sleep

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** Night-blue, high-contrast colours (text on background is about 16:1). */
object C {
    const val BG = 0xFF0B1426.toInt()
    const val CARD = 0xFF16233F.toInt()
    const val CARD2 = 0xFF22325A.toInt()
    const val TEXT = 0xFFF2F5FA.toInt()
    const val SUB = 0xFFB8C4DA.toInt()
    const val LINE = 0xFF2E3F66.toInt()
    const val ACCENT = 0xFFFFC94D.toInt()   // amber
    const val SLEEP = 0xFF4F8CFF.toInt()    // asleep blocks
    const val USE = 0xFFFF8A65.toInt()      // phone use / warnings
    const val GOOD = 0xFF5EE6A8.toInt()
    const val DARKTEXT = 0xFF0B1426.toInt()
}

object Store {
    private lateinit var sp: SharedPreferences
    fun init(ctx: Context) {
        if (!::sp.isInitialized) sp = ctx.applicationContext.getSharedPreferences("yogisleep", Context.MODE_PRIVATE)
    }
    fun str(k: String, d: String = ""): String = sp.getString(k, d) ?: d
    fun setStr(k: String, v: String) { sp.edit().putString(k, v).apply() }
    fun bool(k: String, d: Boolean): Boolean = sp.getBoolean(k, d)
    fun setBool(k: String, v: Boolean) { sp.edit().putBoolean(k, v).apply() }
    fun int(k: String, d: Int): Int = sp.getInt(k, d)
    fun setInt(k: String, v: Int) { sp.edit().putInt(k, v).apply() }
    fun long(k: String, d: Long): Long = sp.getLong(k, d)
    fun setLong(k: String, v: Long) { sp.edit().putLong(k, v).apply() }
}

/** Text size multiplier: Large (default) / Extra large / Huge, for elders. */
val textScale: Float get() = when (Store.int("uitext", 0)) { 1 -> 1.15f; 2 -> 1.3f; else -> 1f }

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

fun rounded(color: Int, radius: Float, strokeW: Int = 0, strokeColor: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (strokeW > 0) setStroke(strokeW, strokeColor)
    }

fun Context.ripple(color: Int, radiusDp: Float): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), rounded(color, dpf(radiusDp)), null)

fun Context.label(s: CharSequence, size: Float = 19f, color: Int = C.TEXT, bold: Boolean = false): TextView =
    TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size * textScale)
        setTextColor(color)
        setLineSpacing(0f, 1.1f)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

fun Context.vbox(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
fun Context.hbox(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
}

fun <T : View> T.lin(w: Int = MATCH, h: Int = WRAP, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): T {
    layoutParams = LinearLayout.LayoutParams(w, h, weight).also { it.setMargins(l, t, r, b) }
    return this
}

fun Context.card(color: Int = C.CARD): LinearLayout = vbox().apply {
    background = rounded(color, dpf(18f))
    setPadding(dp(16), dp(14), dp(16), dp(14))
    layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).also { it.setMargins(dp(12), dp(6), dp(12), dp(6)) }
}

fun Context.chip(s: String, selected: Boolean, onClick: () -> Unit): TextView =
    label(s, 18f, if (selected) C.DARKTEXT else C.TEXT, true).apply {
        gravity = Gravity.CENTER
        background = ripple(if (selected) C.ACCENT else C.CARD2, 22f)
        setPadding(dp(18), dp(12), dp(18), dp(12))
        minHeight = dp(52)
        setOnClickListener { onClick() }
    }.lin(WRAP, WRAP, r = dp(8), b = dp(6))

fun Context.button(s: String, color: Int = C.ACCENT, textColor: Int = C.DARKTEXT, onClick: () -> Unit): TextView =
    label(s, 19f, textColor, true).apply {
        gravity = Gravity.CENTER
        background = ripple(color, 16f)
        setPadding(dp(14), dp(14), dp(14), dp(14))
        minHeight = dp(60)
        setOnClickListener { onClick() }
    }

/** A big on/off row: title, explanation, and an ON/OFF pill (words, not only colour). */
fun Context.toggle(title: String, sub: String, value: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
    var v = value
    val row = hbox()
    row.setPadding(0, dp(10), 0, dp(10))
    val texts = vbox()
    texts.addView(label(title, 19f, C.TEXT, true))
    if (sub.isNotEmpty()) texts.addView(label(sub, 16f, C.SUB))
    row.addView(texts.lin(0, WRAP, 1f))
    val pill = label("", 17f, C.DARKTEXT, true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(10), dp(14), dp(10))
    }
    fun paint() {
        pill.text = if (v) "ON" else "OFF"
        pill.setTextColor(if (v) C.DARKTEXT else C.TEXT)
        pill.background = rounded(if (v) C.GOOD else C.CARD2, dpf(18f))
    }
    paint()
    row.addView(pill.lin(dp(80), WRAP, l = dp(8)))
    row.setOnClickListener { v = !v; paint(); onChange(v) }
    row.background = ripple(Color.TRANSPARENT, 8f)
    return row
}

/** A tappable settings row: title on top, current value below in amber. */
fun Context.row(title: String, value: String, onClick: () -> Unit): LinearLayout {
    val r = vbox()
    r.setPadding(dp(4), dp(12), dp(4), dp(12))
    r.addView(label(title, 19f, C.TEXT, true))
    if (value.isNotEmpty()) r.addView(label(value, 17f, C.ACCENT))
    r.background = ripple(Color.TRANSPARENT, 8f)
    r.setOnClickListener { onClick() }
    return r
}

fun Context.section(s: String): TextView =
    label(s.uppercase(Locale.getDefault()), 15f, C.SUB, true).lin(t = dp(16), b = dp(4), l = dp(18))

fun Context.divider(): View = View(this).apply { setBackgroundColor(C.LINE) }.lin(MATCH, 1, t = dp(2), b = dp(2))

fun Context.toast(s: String) { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }

fun Context.shareText(s: String, subject: String = "") {
    try {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s)
        if (subject.isNotEmpty()) i.putExtra(Intent.EXTRA_SUBJECT, subject)
        startActivity(Intent.createChooser(i, "Share"))
    } catch (_: Exception) { toast("No app to share with") }
}

private val mainH = Handler(Looper.getMainLooper())
fun ui(f: () -> Unit) { mainH.post(f) }
fun bg(f: () -> Unit) { Thread { try { f() } catch (_: Throwable) {} }.start() }

/** Minute of day (may be >= 1440 or negative) as "23:05". */
fun hhmm(minuteOfDay: Int): String {
    val m = ((minuteOfDay % 1440) + 1440) % 1440
    return String.format(Locale.US, "%02d:%02d", m / 60, m % 60)
}

/** Minutes as "7 h 25 min". */
fun dur(min: Int): String {
    val m = if (min < 0) 0 else min
    return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
}
