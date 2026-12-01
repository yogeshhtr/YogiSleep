package com.yogi.sleep

import android.app.Activity
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager

/** Big, simple alarm page: the time, STOP and SNOOZE. Shows over the lock screen. */
class WakeActivity : Activity() {
    private var tone: Ringtone? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Store.init(this)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Sched.stopRing(this)   // the notification's own sound stops; this page plays the looping alarm
        val root = vbox().apply {
            gravity = Gravity.CENTER
            setBackgroundColor(C.BG)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        root.addView(label("Good morning", 30f, C.ACCENT, true).apply { gravity = Gravity.CENTER })
        root.addView(label(hhmm(Sched.nowMinute()), 72f, C.TEXT, true).apply { gravity = Gravity.CENTER }.lin(t = dp(8), b = dp(8)))
        root.addView(label("Yogi Sleep woke you in a lighter moment of your wake window.", 19f, C.SUB).apply { gravity = Gravity.CENTER })
        root.addView(button("STOP") { finish() }.apply { textSize = 28f; minHeight = dp(88) }.lin(t = dp(32)))
        root.addView(button("Snooze 9 minutes", C.CARD2, C.TEXT) { Sched.snooze(this, 9); finish() }.lin(t = dp(14)))
        setContentView(root)
        try {
            val t = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
            if (t != null) {
                t.audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
                if (Build.VERSION.SDK_INT >= 28) t.isLooping = true
                t.play()
                tone = t
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        try { tone?.stop() } catch (_: Exception) {}
        Sched.stopRing(this)
        super.onDestroy()
    }
}
