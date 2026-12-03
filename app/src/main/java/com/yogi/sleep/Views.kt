package com.yogi.sleep

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

private fun Context.textPaint(sp: Float, color: Int, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textSize = sp * textScale * resources.displayMetrics.scaledDensity
    this.color = color
    isFakeBoldText = bold
}

/** Big round score: 0..100 drawn as a ring with the number in the middle. */
class ScoreRing(c: Context) : View(c) {
    var score = 0
    var caption = "sleep score"
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = C.CARD2 }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val big = c.textPaint(48f, C.TEXT, true).apply { textAlign = Paint.Align.CENTER }
    private val small = c.textPaint(15f, C.SUB).apply { textAlign = Paint.Align.CENTER }

    override fun onDraw(cv: Canvas) {
        val s = minOf(width, height).toFloat()
        val sw = s * 0.09f
        track.strokeWidth = sw; arc.strokeWidth = sw
        arc.color = when { score >= 75 -> C.GOOD; score >= 50 -> C.ACCENT; else -> C.USE }
        val r = RectF((width - s) / 2 + sw, (height - s) / 2 + sw, (width + s) / 2 - sw, (height + s) / 2 - sw)
        cv.drawArc(r, 0f, 360f, false, track)
        cv.drawArc(r, -90f, 360f * score.coerceIn(0, 100) / 100f, false, arc)
        cv.drawText("$score", width / 2f, height / 2f + big.textSize * 0.3f, big)
        cv.drawText(caption, width / 2f, height / 2f + big.textSize * 0.3f + small.textSize * 1.3f, small)
    }
}

/**
 * The night as a strip from 18:00 to 14:00:
 *  - blue blocks = asleep (as decided by the model), lighter = less sure
 *  - orange ticks above = phone in use, with a dot for each unlock
 *  - amber lines = bedtime and wake time
 */
class Timeline(c: Context) : View(c) {
    var rec: NightRec? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val axis = c.textPaint(14f, C.SUB).apply { textAlign = Paint.Align.CENTER }
    private val legend = c.textPaint(14f, C.SUB)
    private val partLabel = c.textPaint(13f, C.TEXT, true).apply { textAlign = Paint.Align.CENTER }
    private val partNum = c.textPaint(12f, C.DARKTEXT, true).apply { textAlign = Paint.Align.CENTER }

    override fun onMeasure(w: Int, h: Int) {
        val hh = (resources.displayMetrics.density * 150 * textScale).toInt()
        setMeasuredDimension(MeasureSpec.getSize(w), hh)
    }

    override fun onDraw(cv: Canvas) {
        val n = rec ?: return
        val d = resources.displayMetrics.density
        val left = 6 * d; val right = width - 6 * d
        val w = right - left
        val useTop = 6 * d; val useBot = 30 * d
        val slTop = 36 * d; val slBot = 86 * d
        val total = WINDOW_LEN.toFloat()
        fun x(i: Int) = left + w * i / total
        // background
        p.color = C.CARD2; p.style = Paint.Style.FILL
        cv.drawRoundRect(RectF(left, slTop, right, slBot), 8 * d, 8 * d, p)
        // asleep minutes, opacity from confidence
        val st = n.states; val post = n.post
        var i = 0
        while (i < st.length) {
            if (st[i] == '1') {
                var j = i
                while (j < st.length && st[j] == '1') j++
                for (k in i until j step 5) {
                    val conf = (post.getOrNull(k)?.digitToIntOrNull() ?: 9) / 9f
                    p.color = C.SLEEP
                    p.alpha = (110 + 145 * conf).toInt().coerceIn(0, 255)
                    cv.drawRect(x(k), slTop, x(minOf(j, k + 5)), slBot, p)
                }
                i = j
            } else i++
        }
        p.alpha = 255
        // phone use
        p.color = C.USE
        for (k in n.use.indices) {
            val u = n.use[k].digitToIntOrNull() ?: 0
            if (u > 0) {
                val top = useBot - (useBot - useTop) * u / 9f
                cv.drawRect(x(k), top, x(k + 1) + d * 0.6f, useBot, p)
            }
        }
        for (k in n.unlocks) cv.drawCircle(x(k), useTop - 1 * d + 3 * d, 2.5f * d, p)
        // onset and wake lines
        if (n.found) {
            val parts = if (n.parts.isEmpty()) listOf(intArrayOf(n.onsetIdx, n.wakeIdx)) else n.parts
            // awake gaps between sleep parts: hatched orange with the word "awake"
            for (k in 1 until parts.size) {
                val a = x(parts[k - 1][1]); val b = x(parts[k][0])
                p.color = C.USE; p.alpha = 70
                cv.drawRect(a, slTop, b, slBot, p)
                p.alpha = 255
                if (b - a > partLabel.measureText("awake") + 4 * d)
                    cv.drawText("awake", (a + b) / 2, (slTop + slBot) / 2 + partLabel.textSize * 0.35f, partLabel)
            }
            p.color = C.ACCENT; p.strokeWidth = 3 * d
            for ((k, pt) in parts.withIndex()) {
                cv.drawLine(x(pt[0]), slTop - 4 * d, x(pt[0]), slBot + 4 * d, p)
                cv.drawLine(x(pt[1]), slTop - 4 * d, x(pt[1]), slBot + 4 * d, p)
                if (parts.size > 1) {
                    val cx = (x(pt[0]) + x(pt[1])) / 2
                    cv.drawCircle(cx, slTop + 12 * d, 9 * d, p)
                    cv.drawText("${k + 1}", cx, slTop + 12 * d + partNum.textSize * 0.35f, partNum)
                }
            }
        }
        // hour labels every 4 hours (18, 22, 02, 06, 10, 14)
        p.color = C.LINE; p.strokeWidth = 1 * d
        val ly = slBot + 22 * d
        for (h in 0..20 step 4) {
            val xi = x(h * 60)
            cv.drawLine(xi, slTop, xi, slBot, p)
            val label = hhmm(WINDOW_START_MIN + h * 60)
            axis.textAlign = when (h) { 0 -> Paint.Align.LEFT; 20 -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
            cv.drawText(label, xi, ly, axis)
        }
        val ly2 = ly + 24 * d
        p.color = C.SLEEP; cv.drawRect(left, ly2 - 11 * d, left + 14 * d, ly2, p)
        cv.drawText("asleep", left + 20 * d, ly2, legend)
        val x2 = left + 20 * d + legend.measureText("asleep") + 18 * d
        p.color = C.USE; cv.drawRect(x2, ly2 - 11 * d, x2 + 14 * d, ly2, p)
        cv.drawText("phone in use", x2 + 20 * d, ly2, legend)
    }
}

/** Hours slept per night as bars, with a dashed goal line and the value printed (not colour-only). */
class Bars(c: Context) : View(c) {
    var nights: List<NightRec> = emptyList()
    var goalMin = 480
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = c.textPaint(12f, C.TEXT, true).apply { textAlign = Paint.Align.CENTER }
    private val ax = c.textPaint(12f, C.SUB).apply { textAlign = Paint.Align.CENTER }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = C.ACCENT; style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), (resources.displayMetrics.density * 220 * textScale).toInt())
    }

    override fun onDraw(cv: Canvas) {
        val d = resources.displayMetrics.density
        val list = nights
        val top = 20 * d; val bot = height - 24 * d
        val maxMin = maxOf(600, (list.maxOfOrNull { it.sleepMin } ?: 0) + 30, goalMin + 60)
        fun y(m: Int) = bot - (bot - top) * m / maxMin.toFloat()
        dash.strokeWidth = 2 * d
        cv.drawLine(0f, y(goalMin), width.toFloat(), y(goalMin), dash)
        if (list.isEmpty()) return
        val slot = width / list.size.toFloat()
        val bw = slot * 0.66f
        val showVals = list.size <= 10
        for ((i, n) in list.withIndex()) {
            val cx = slot * i + slot / 2
            if (n.found) {
                p.color = if (n.sleepMin >= goalMin - 30) C.SLEEP else C.USE
                cv.drawRoundRect(RectF(cx - bw / 2, y(n.sleepMin), cx + bw / 2, bot), 4 * d, 4 * d, p)
                if (showVals) cv.drawText(String.format(java.util.Locale.US, "%.1f", n.sleepMin / 60f), cx, y(n.sleepMin) - 4 * d, txt)
            }
            val every = if (list.size <= 10) 1 else 5
            if (i % every == 0) cv.drawText(n.shortDay(list.size <= 10), cx, height - 6 * d, ax)
        }
    }
}
