package com.yogi.sleep

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Home-screen widget: last night's score, hours slept and times, in big text. Tap opens the app. */
class SleepWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        Store.init(c)
        val v = views(c)
        for (id in ids) try { m.updateAppWidget(id, v) } catch (_: Exception) {}
    }

    companion object {
        fun update(c: Context) {
            try {
                val m = AppWidgetManager.getInstance(c) ?: return
                val ids = m.getAppWidgetIds(ComponentName(c, SleepWidget::class.java))
                if (ids.isEmpty()) return
                val v = views(c)
                for (id in ids) m.updateAppWidget(id, v)
            } catch (_: Exception) {}
        }

        private fun views(c: Context): RemoteViews {
            val v = RemoteViews(c.packageName, R.layout.widget_sleep)
            val n = Brain.nights(c).lastOrNull { it.found }
            if (n == null) {
                v.setTextViewText(R.id.w_score, "--")
                v.setTextViewText(R.id.w_dur, "Yogi Sleep")
                v.setTextViewText(R.id.w_times, "No night yet")
            } else {
                v.setTextViewText(R.id.w_score, n.score.toString())
                val total = n.sleepMin + n.napMin
                v.setTextViewText(R.id.w_dur, dur(n.sleepMin) + if (n.napMin > 0) " + nap" else "")
                v.setTextViewText(R.id.w_times,
                    (if (n.split) "${n.parts.size} parts, " else "") + "${hhmm(n.onset)} → ${hhmm(n.wake)}" +
                            if (n.napMin > 0) " · ${dur(total)} in all" else "")
            }
            val open = PendingIntent.getActivity(c, 30, Intent(c, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            v.setOnClickPendingIntent(R.id.w_root, open)
            return v
        }
    }
}
