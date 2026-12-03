package com.yogi.sleep

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import java.util.Calendar

/**
 * All background work: no service runs all the time. A few alarms wake this receiver,
 * it does a short job (well under a second, or a few seconds for a motion sample) and sleeps again.
 */
object Sched {
    const val TICK = "com.yogi.sleep.TICK"            // every 30 min from 19:00 to 13:00: save events, sample, late-night check
    const val WIND = "com.yogi.sleep.WIND"            // wind-down reminder before bedtime
    const val MORNING = "com.yogi.sleep.MORNING"      // morning summary (+ weekly insight on Sundays)
    const val WAKE = "com.yogi.sleep.WAKE"            // smart wake window check
    const val SNOOZE = "com.yogi.sleep.SNOOZE"

    const val CH_WIND = "wind"; const val CH_MORNING = "morning"; const val CH_LATE = "late"
    const val CH_WEEK = "weekly"; const val CH_WAKE = "wake2"

    fun channels(c: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CH_WIND, "Wind-down reminder", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_MORNING, "Morning sleep summary", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_LATE, "Late-night phone use", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_WEEK, "Weekly insights", NotificationManager.IMPORTANCE_LOW))
        val wake = NotificationChannel(CH_WAKE, "Smart wake alarm", NotificationManager.IMPORTANCE_HIGH)
        wake.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        wake.enableVibration(true)
        nm.createNotificationChannel(wake)
    }

    private fun pi(c: Context, action: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(c, code, Intent(c, Alarms::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Next wall-clock time (epoch ms) at [minuteOfDay], at least [minAheadMs] from now. */
    fun nextAt(minuteOfDay: Int, minAheadMs: Long = 60_000L): Long {
        val m = ((minuteOfDay % 1440) + 1440) % 1440
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, m / 60); cal.set(Calendar.MINUTE, m % 60)
        cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        while (cal.timeInMillis < System.currentTimeMillis() + minAheadMs) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    fun nowMinute(): Int {
        val cal = Calendar.getInstance()
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    }

    private fun inexact(c: Context, at: Long, action: String, code: Int) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi(c, action, code)) } catch (_: Exception) {}
    }

    fun canExact(c: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return am.canScheduleExactAlarms()
    }

    /** Exact alarm for the wake window: shown as an alarm clock, never delayed by battery saving. */
    fun exact(c: Context, at: Long, action: String, code: Int) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val p = pi(c, action, code)
        try {
            if (canExact(c)) {
                val show = PendingIntent.getActivity(c, 7, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), p)
            } else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
        } catch (_: Exception) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p) } catch (_: Exception) {}
        }
    }

    fun inNightTicks(m: Int): Boolean = m >= 19 * 60 || m < 13 * 60

    /**
     * Night (19:00-13:00): every 30 min, or every 15 min while the phone is being used (it is awake then,
     * so this costs nothing extra). Day: hourly if nap suggestions are on, else wait until 19:00.
     */
    fun scheduleTick(c: Context, busy: Boolean = false) {
        val m = nowMinute()
        val now = System.currentTimeMillis()
        val at = when {
            inNightTicks(m) -> now + (if (busy) 15 else 30) * 60_000L
            Store.bool("naps", true) -> now + 60 * 60_000L
            else -> nextAt(19 * 60)
        }
        inexact(c, at, TICK, 1)
    }

    /** (Re)arms every alarm from the current settings and learned times. Safe to call often. */
    fun all(c: Context) {
        Store.init(c)
        channels(c)
        scheduleTick(c)
        val bed = Brain.bedtime(c)
        if (Store.bool("nWind", true)) inexact(c, nextAt(bed - Store.int("windMin", 30)), WIND, 2)
        else cancel(c, WIND, 2)
        inexact(c, nextAt(Brain.wakeTime(c) + 75), MORNING, 3)
        if (Store.bool("smart", false)) {
            val target = Store.int("wakeAt", 7 * 60)
            val win = Store.int("wakeWin", 30)
            if (Store.long("wakeNext", 0L) < System.currentTimeMillis() - 60_000L) {
                val at = nextAt(target - win)
                Store.setLong("wakeNext", at)
                exact(c, at, WAKE, 4)
            }
        } else {
            cancel(c, WAKE, 4); Store.setLong("wakeNext", 0L)
        }
    }

    fun rearmWake(c: Context) { Store.setLong("wakeNext", 0L); all(c) }

    fun cancel(c: Context, action: String, code: Int) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        try { am.cancel(pi(c, action, code)) } catch (_: Exception) {}
    }

    fun canNotify(c: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return Build.VERSION.SDK_INT < 24 || nm.areNotificationsEnabled()
    }

    fun notify(c: Context, id: Int, channel: String, title: String, text: String) {
        if (!canNotify(c)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(c, 10 + id, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(c, channel)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setColor(C.SLEEP)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try { nm.notify(id, n) } catch (_: Exception) {}
    }

    /** Rings the wake alarm: a full-screen alarm page, or a loud notification if full-screen is not allowed. */
    fun ring(c: Context) {
        Store.setLong("wakeNext", 0L)
        Store.setLong("rangAt", System.currentTimeMillis())
        val full = PendingIntent.getActivity(c, 20, Intent(c, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (Build.VERSION.SDK_INT >= 33 &&
            c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            try { c.startActivity(Intent(c, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
            return
        }
        val n = NotificationCompat.Builder(c, CH_WAKE)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Good morning")
            .setContentText("Time to wake up. Tap to stop the alarm.")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .setOngoing(true)
            .build()
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try { nm.notify(99, n) } catch (_: Exception) {}
        all(c)
    }

    fun stopRing(c: Context) {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(99)
    }

    fun snooze(c: Context, min: Int) {
        stopRing(c)
        val at = System.currentTimeMillis() + min * 60_000L
        Store.setLong("wakeNext", at)
        exact(c, at, SNOOZE, 5)
    }
}

class Alarms : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Store.init(c)
        when (i.action) {
            Sched.TICK -> {
                val r = goAsync()
                Sched.scheduleTick(c)   // safety net; replaced below once we know if the phone is in use
                val left = java.util.concurrent.atomic.AtomicInteger(2)
                val doneOne: () -> Unit = { if (left.decrementAndGet() == 0) r.finish() }
                bg {
                    try {
                        Collector.ingest(c)
                        val busy = lateNightCheck(c)
                        Sched.scheduleTick(c, busy)
                        val m = Sched.nowMinute()
                        if (m in 20 * 60..23 * 60 + 59) Brain.findNaps(c, System.currentTimeMillis())
                    } finally { doneOne() }
                }
                Collector.sample(c) { doneOne() }
            }
            Sched.WIND -> {
                val bed = Brain.bedtime(c)
                Sched.notify(c, 2, Sched.CH_WIND, "Time to wind down",
                    "Your usual bedtime is ${hhmm(bed)}. Dim the lights and put the phone aside to fall asleep more easily.")
                Sched.all(c)
            }
            Sched.MORNING -> {
                val r = goAsync()
                bg {
                    try { morning(c) } finally { r.finish() }
                }
            }
            Sched.WAKE -> wakeCheck(c)
            Sched.SNOOZE -> Sched.ring(c)
            else -> Sched.all(c)
        }
    }

    /**
     * Gentle "put the phone down" nudges during your sleep time: at most two a night, at least 45 min apart.
     * Returns true when the phone was used in the last 15 minutes (so the next check comes sooner).
     */
    private fun lateNightCheck(c: Context): Boolean {
        val m = Sched.nowMinute()
        val bed = Brain.bedtime(c)
        val wake = Brain.wakeTime(c)
        // minutes since bedtime+30, around the clock
        val after = ((m - (bed + 30)) % 1440 + 1440) % 1440
        val span = ((wake - 60 - (bed + 30)) % 1440 + 1440) % 1440
        if (after > span) return false
        val busy = Collector.recentUseMinutes(c, 15) >= 2
        if (!Store.bool("nLate", true)) return busy
        val night = Collector.dayKey(System.currentTimeMillis() + 12 * 3600_000L)
        if (Store.int("lateNight", 0) != night) { Store.setInt("lateNight", night); Store.setInt("lateN", 0) }
        val count = Store.int("lateN", 0)
        val now = System.currentTimeMillis()
        if (count >= 2 || now - Store.long("lateAt", 0L) < 45 * 60_000L) return busy
        val used = Collector.recentUseMinutes(c, 30)
        if (used >= Store.int("lateMin", 10)) {
            Store.setInt("lateN", count + 1)
            Store.setLong("lateAt", now)
            Store.setInt("lateCount", Store.int("lateCount", 0) + 1)
            val middle = m < 5 * 60 && after > 90   // woke in the night rather than not yet gone to bed
            val text = when {
                count >= 1 -> "Still awake at ${hhmm(m)}? Put the phone face down, out of reach. A dark, quiet room is the quickest way back to sleep."
                middle -> "It is ${hhmm(m)}. You have been on the phone for about $used minutes. Putting it down now helps you fall asleep again."
                else -> "It is ${hhmm(m)}, past your usual bedtime. You used the phone for about $used minutes in the last half hour. Putting it down now helps you sleep."
            }
            Sched.notify(c, 3, Sched.CH_LATE, if (count >= 1) "Time to rest" else "Phone at night", text)
        }
        return busy
    }

    private fun morning(c: Context) {
        Collector.ingest(c)
        val now = System.currentTimeMillis()
        val n = Brain.process(c, now)
        val m = Sched.nowMinute()
        if (n == null || !n.found || m < n.wake + 20) {
            // not awake yet (or no data): try again a bit later, until early afternoon
            if (m < 13 * 60) {
                val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val p = PendingIntent.getBroadcast(c, 3, Intent(c, Alarms::class.java).setAction(Sched.MORNING),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, now + 45 * 60_000L, p) } catch (_: Exception) {}
                return
            }
        }
        if (n != null && n.found && Store.bool("nMorning", true) && Store.int("summaryDay", 0) != n.day) {
            Store.setInt("summaryDay", n.day)
            Sched.notify(c, 4, Sched.CH_MORNING,
                "Last night: ${dur(n.sleepMin)} of sleep" + (if (n.split) " in ${n.parts.size} parts" else "") + ", score ${n.score}",
                Brain.morningText(n))
        }
        val cal = Calendar.getInstance()
        if (cal.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY && Store.bool("nWeek", true) &&
            Store.int("weekDay", 0) != Collector.dayKey(now)) {
            Store.setInt("weekDay", Collector.dayKey(now))
            val t = Brain.weeklyText(c)
            if (t.isNotEmpty()) Sched.notify(c, 5, Sched.CH_WEEK, "Your sleep this week", t)
        }
        Sched.all(c)
    }

    /**
     * Smart wake: inside the window before your wake time we check the phone's motion for 8 seconds.
     * If you are moving (lighter sleep, phone on the bed) or already using the phone, it rings now;
     * otherwise it checks again in 5 minutes, and always rings at the wake time itself.
     */
    private fun wakeCheck(c: Context) {
        val target = Store.int("wakeAt", 7 * 60)
        val now = System.currentTimeMillis()
        val targetMs = Sched.nextAt(target, -Store.int("wakeWin", 30) * 60_000L - 120_000L)
        if (now >= targetMs - 30_000L) { Sched.ring(c); return }
        if (Collector.recentUseMinutes(c, 5) >= 1) { Store.setLong("wakeNext", 0L); Sched.all(c); return } // already awake
        val sm = c.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val acc = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val again = { ->
            val next = minOf(targetMs, System.currentTimeMillis() + 5 * 60_000L)
            Store.setLong("wakeNext", next)
            Sched.exact(c, next, Sched.WAKE, 4)
        }
        if (sm == null || acc == null) { again(); return }
        val r = goAsync()
        Collector.motion(sm, acc, 8000L) { still ->
            if (still in 0f..0.55f) Sched.ring(c) else again()
            r.finish()
        }
    }
}

/** Boot, app update, clock or time-zone change, exact-alarm permission change: re-arm everything. */
class Boot : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Store.init(c)
        Store.setLong("wakeNext", 0L)
        Sched.all(c)
    }
}
