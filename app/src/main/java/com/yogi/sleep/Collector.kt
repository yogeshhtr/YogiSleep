package com.yogi.sleep

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.io.File
import java.util.Calendar

/** Per-minute phone-usage features for one night window (18:00 -> 14:00 next day = 1200 minutes). */
class Features(val startMs: Long, val n: Int, val startMinute: Int = WINDOW_START_MIN) {
    val interact = FloatArray(n)       // 0..1: how much of the minute the phone was really in use
    val unlock = BooleanArray(n)       // phone unlocked in this minute
    val charging = BooleanArray(n)     // on charge (from sparse samples)
    val still = FloatArray(n) { -1f }  // -1 unknown, else 0..1 how still the phone was
    var known = false                  // we have usage data covering this window
    var coarse = false                 // Android 6-8: only app-switch events, lower confidence
    fun minuteOfDay(i: Int): Int = (startMinute + i) % 1440
}

const val WINDOW_START_MIN = 18 * 60   // window starts 18:00
const val WINDOW_LEN = 20 * 60         // ... and runs 20 hours, to 14:00
const val MIN_MS = 60_000L

/**
 * Collects data without any always-running service:
 *  - Android keeps screen / unlock events for a few days; we copy them into our own file on every check.
 *  - Charging state and (optionally) a 3-second motion sample are recorded at each night check.
 * Nothing ever leaves the phone.
 */
object Collector {
    // Event types (plain numbers so they compile on every API level)
    private const val FG = 1          // MOVE_TO_FOREGROUND / ACTIVITY_RESUMED
    private const val BGD = 2         // MOVE_TO_BACKGROUND / ACTIVITY_PAUSED
    private const val SCREEN_ON = 15
    private const val SCREEN_OFF = 16
    private const val LOCKED = 17
    private const val UNLOCKED = 18
    private const val SHUTDOWN = 26
    private const val STARTUP = 27
    private const val KEEP_DAYS = 70

    private fun evFile(c: Context) = File(c.filesDir, "events.csv")
    private fun smpFile(c: Context) = File(c.filesDir, "samples.csv")

    fun hasUsageAccess(c: Context): Boolean = try {
        val ops = c.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29)
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        else @Suppress("DEPRECATION") ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) { false }

    private val modern get() = Build.VERSION.SDK_INT >= 28

    /** Copy new usage events into events.csv. Returns false if Android would not give them (locked or no access). */
    @Synchronized
    fun ingest(c: Context): Boolean {
        if (!hasUsageAccess(c)) return false
        val now = System.currentTimeMillis()
        val last = Store.long("ingested", 0L)
        val from = if (last == 0L) now - 10L * 24 * 3600_000 else last + 1
        val usm = c.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val ev: UsageEvents = try { usm.queryEvents(from, now) } catch (_: Exception) { null } ?: return false
        val sb = StringBuilder()
        val e = UsageEvents.Event()
        var lastTs = last
        var count = 0
        val wanted = if (modern) setOf(SCREEN_ON, SCREEN_OFF, LOCKED, UNLOCKED, SHUTDOWN, STARTUP) else setOf(FG, BGD)
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            val t = e.eventType
            if (t in wanted) {
                // on old phones skip our own app and the launcher-ish system UI noise is still "use", keep it
                sb.append(e.timeStamp).append(',').append(t).append('\n')
                count++
            }
            if (e.timeStamp > lastTs) lastTs = e.timeStamp
        }
        if (count > 0) evFile(c).appendText(sb.toString())
        if (Store.long("firstData", 0L) == 0L) Store.setLong("firstData", if (count > 0) from else now)
        Store.setLong("ingested", maxOf(lastTs, now - 60_000))
        Store.setLong("lastCheck", now)
        prune(c)
        return true
    }

    private fun prune(c: Context) {
        if (now() - Store.long("pruned", 0L) < 24 * 3600_000L) return
        Store.setLong("pruned", now())
        val cut = now() - KEEP_DAYS * 24L * 3600_000
        for (f in listOf(evFile(c), smpFile(c))) {
            if (!f.exists()) continue
            val keep = f.readLines().filter { (it.substringBefore(',').toLongOrNull() ?: 0L) >= cut }
            f.writeText(if (keep.isEmpty()) "" else keep.joinToString("\n", postfix = "\n"))
        }
    }

    private fun now() = System.currentTimeMillis()

    /** Record charging state and an optional 3-second motion sample. [done] runs when finished. */
    fun sample(c: Context, done: () -> Unit) {
        val b = try { c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) } catch (_: Exception) { null }
        val charging = (b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val sm = c.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val acc = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (!Store.bool("motion", true) || sm == null || acc == null) {
            writeSample(c, charging, -1f); done(); return
        }
        motion(sm, acc, 3000L) { still ->
            writeSample(c, charging, still); done()
        }
    }

    /**
     * Measures how still the phone is for [ms]: 1 = completely still, 0 = moving.
     * Uses the spread of acceleration magnitude, so it does not matter how the phone lies.
     */
    fun motion(sm: SensorManager, acc: Sensor, ms: Long, result: (Float) -> Unit) {
        val vals = ArrayList<Float>()
        val h = Handler(Looper.getMainLooper())
        var finished = false
        val l = object : SensorEventListener {
            override fun onSensorChanged(ev: SensorEvent) {
                val x = ev.values[0]; val y = ev.values[1]; val z = ev.values[2]
                vals.add(Math.sqrt((x * x + y * y + z * z).toDouble()).toFloat())
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        val finish = Runnable {
            if (!finished) {
                finished = true
                try { sm.unregisterListener(l) } catch (_: Exception) {}
                if (vals.size < 5) result(-1f) else {
                    val mean = vals.average()
                    var v = 0.0
                    for (x in vals) v += (x - mean) * (x - mean)
                    val sd = Math.sqrt(v / vals.size)
                    // sd ~0.01-0.03 on a table, ~0.05 on a bed with a sleeper, >0.15 when handled
                    result((1.0 - ((sd - 0.03) / 0.15)).coerceIn(0.0, 1.0).toFloat())
                }
            }
        }
        try { sm.registerListener(l, acc, SensorManager.SENSOR_DELAY_NORMAL, h) } catch (_: Exception) { result(-1f); return }
        h.postDelayed(finish, ms)
    }

    private fun writeSample(c: Context, charging: Boolean, still: Float) {
        try {
            smpFile(c).appendText("${now()},${if (charging) 1 else 0},${"%.2f".format(java.util.Locale.US, still)}\n")
        } catch (_: Exception) {}
    }

    /** Start (epoch ms) of the night window whose 18:00 is on the day before [wakeDayMs]'s date. */
    fun windowStart(wakeDayMs: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = wakeDayMs
        cal.add(Calendar.DAY_OF_YEAR, -1)
        cal.set(Calendar.HOUR_OF_DAY, 18); cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** Key for a night: the wake-up date as yyyymmdd. */
    fun dayKey(ms: Long): Int {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ms
        return cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)
    }

    /** Builds per-minute features for the night that ends on the date of [wakeDayMs]. */
    fun features(c: Context, wakeDayMs: Long): Features = featuresAt(c, windowStart(wakeDayMs), WINDOW_LEN, WINDOW_START_MIN)

    /** Daytime window 11:00 -> 20:00 on the date of [dayMs], used to suggest naps. */
    fun dayFeatures(c: Context, dayMs: Long): Features {
        val cal = Calendar.getInstance()
        cal.timeInMillis = dayMs
        cal.set(Calendar.HOUR_OF_DAY, 11); cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        return featuresAt(c, cal.timeInMillis, 9 * 60, 11 * 60)
    }

    fun featuresAt(c: Context, ws: Long, len: Int, startMinute: Int): Features {
        val f = Features(ws, len, startMinute)
        val we = ws + len * MIN_MS
        val events = ArrayList<LongArray>()
        val ef = evFile(c)
        if (ef.exists()) ef.forEachLine { line ->
            val p = line.split(',')
            if (p.size == 2) {
                val t = p[0].toLongOrNull(); val ty = p[1].toIntOrNull()
                if (t != null && ty != null && t >= ws - 12 * 3600_000L && t < we) events.add(longArrayOf(t, ty.toLong()))
            }
        }
        events.sortBy { it[0] }
        val firstData = Store.long("firstData", Long.MAX_VALUE)
        f.known = firstData <= ws + 4 * 3600_000L && Store.long("ingested", 0L) >= minOf(we, now()) - 3600_000L
        f.coarse = events.none { it[1] >= 15 } && events.isNotEmpty()
        if (f.coarse) coarseUse(f, events, ws, we) else screenUse(f, events, ws, we)
        samples(c, f, ws, we)
        return f
    }

    /** Android 9+: screen on/off and unlock events. A glance without unlocking counts only a little. */
    private fun screenUse(f: Features, ev: List<LongArray>, ws: Long, we: Long) {
        var on = -1L
        var unlockedAt = -1L
        fun addSpan(a: Long, b: Long, w: Float) {
            if (b <= ws || a >= we || b <= a) return
            var t = maxOf(a, ws)
            val end = minOf(b, we)
            while (t < end) {
                val i = ((t - ws) / MIN_MS).toInt()
                val mEnd = ws + (i + 1) * MIN_MS
                val seg = minOf(end, mEnd) - t
                if (i in 0 until f.n) f.interact[i] = minOf(1f, f.interact[i] + w * seg / MIN_MS.toFloat())
                t = mEnd
            }
        }
        fun closeSession(t: Long) {
            if (on >= 0) {
                if (unlockedAt >= 0) {
                    addSpan(on, unlockedAt, 0.25f)
                    addSpan(unlockedAt, t, 1f)
                } else if (t - on >= 30_000L) {
                    addSpan(on, t, 0.25f)   // screen lit (notification, clock check) but never unlocked
                }
            }
            on = -1L; unlockedAt = -1L
        }
        for (e in ev) {
            val t = e[0]
            when (e[1].toInt()) {
                SCREEN_ON -> { if (on < 0) on = t }
                UNLOCKED -> {
                    if (on < 0) on = t
                    if (unlockedAt < 0) unlockedAt = t
                    val i = ((t - ws) / MIN_MS).toInt()
                    if (i in 0 until f.n) f.unlock[i] = true
                }
                SCREEN_OFF, SHUTDOWN -> closeSession(t)
                LOCKED -> { /* keyguard shown again: the use part ends here but screen may still be on */
                    if (on >= 0 && unlockedAt >= 0) { addSpan(unlockedAt, t, 1f); unlockedAt = -1L; on = t }
                }
            }
        }
        if (on >= 0) closeSession(minOf(now(), we))
    }

    /** Android 6-8: only app switches are known. Time between an app opening and closing counts as use. */
    private fun coarseUse(f: Features, ev: List<LongArray>, ws: Long, we: Long) {
        var open = -1L
        var lastClose = 0L
        for (e in ev) {
            val t = e[0]
            if (e[1].toInt() == FG) {
                if (open < 0) open = t
                if (t - lastClose > 5 * MIN_MS) {
                    val i = ((t - ws) / MIN_MS).toInt()
                    if (i in 0 until f.n) f.unlock[i] = true
                }
            } else if (open >= 0) {
                var m = maxOf(open, ws)
                val end = minOf(t, we)
                while (m < end) {
                    val i = ((m - ws) / MIN_MS).toInt()
                    if (i in 0 until f.n) f.interact[i] = 1f
                    m += MIN_MS
                }
                // a single event inside a minute still marks it
                val i = ((t - ws) / MIN_MS).toInt()
                if (i in 0 until f.n && t >= ws) f.interact[i] = maxOf(f.interact[i], 0.5f)
                open = -1L; lastClose = t
            }
        }
    }

    /** Spread sparse charging / motion samples over the minutes around them. */
    private fun samples(c: Context, f: Features, ws: Long, we: Long) {
        val sf = smpFile(c)
        if (!sf.exists()) return
        val list = ArrayList<Triple<Long, Boolean, Float>>()
        sf.forEachLine { line ->
            val p = line.split(',')
            if (p.size == 3) {
                val t = p[0].toLongOrNull()
                if (t != null && t >= ws - 3600_000L && t < we + 3600_000L)
                    list.add(Triple(t, p[1] == "1", p[2].toFloatOrNull() ?: -1f))
            }
        }
        list.sortBy { it.first }
        for (i in 0 until f.n) {
            val t = ws + i * MIN_MS + 30_000L
            var bestC: Triple<Long, Boolean, Float>? = null
            var bestS: Triple<Long, Boolean, Float>? = null
            for (s in list) {
                val d = Math.abs(s.first - t)
                if (d <= 40 * MIN_MS && (bestC == null || d < Math.abs(bestC.first - t))) bestC = s
                if (s.third >= 0f && d <= 20 * MIN_MS && (bestS == null || d < Math.abs(bestS.first - t))) bestS = s
            }
            if (bestC != null) f.charging[i] = bestC.second
            if (bestS != null) f.still[i] = bestS.third
        }
    }

    /** Minutes the phone was unlocked and in use during the last [minutes]. */
    fun recentUseMinutes(c: Context, minutes: Int): Int {
        val now = now()
        val ws = now - minutes * MIN_MS
        val ev = ArrayList<LongArray>()
        val ef = evFile(c)
        if (ef.exists()) ef.forEachLine { line ->
            val p = line.split(',')
            val t = p.getOrNull(0)?.toLongOrNull(); val ty = p.getOrNull(1)?.toIntOrNull()
            if (t != null && ty != null && t >= ws - 6 * 3600_000L) ev.add(longArrayOf(t, ty.toLong()))
        }
        ev.sortBy { it[0] }
        val f = Features(ws, minutes)
        if (ev.none { it[1] >= 15 } && ev.isNotEmpty()) coarseUse(f, ev, ws, now) else screenUse(f, ev, ws, now)
        return f.interact.sum().toInt()
    }

    fun clearAll(c: Context) {
        evFile(c).delete(); smpFile(c).delete()
        Store.setLong("ingested", 0L); Store.setLong("firstData", 0L)
    }
}
