package com.yogi.sleep

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import com.yogi.sleep.engine.Analytics

class MainActivity : Activity() {
    private lateinit var content: FrameLayout
    private lateinit var tabBar: LinearLayout
    private var tab = 0
    private var dayIndex = -1        // which night is shown on the first tab (-1 = newest)
    private var monthView = false
    private val exportCode = 41

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Store.init(this)
        Sched.channels(this)
        val root = vbox().apply { setBackgroundColor(C.BG) }
        content = FrameLayout(this)
        root.addView(content.lin(MATCH, 0, 1f))
        tabBar = hbox().apply { setBackgroundColor(C.CARD) }
        root.addView(tabBar.lin(MATCH, WRAP))
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33 && !Store.bool("askedNotif", false) &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            Store.setBool("askedNotif", true)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        show(0)
    }

    override fun onResume() {
        super.onResume()
        Sched.all(this)
        bg {
            Collector.ingest(this)
            Brain.refresh(this)
            ui { if (!isFinishing) show(tab) }
        }
    }

    private fun buildTabs() {
        tabBar.removeAllViews()
        val names = listOf("Last night", "Trends", "Insights", "Settings")
        names.forEachIndexed { i, s ->
            val t = label(s, 16f, if (i == tab) C.ACCENT else C.SUB, true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(64)
                background = ripple(if (i == tab) C.CARD2 else C.CARD, 0f)
                setOnClickListener { show(i) }
            }
            tabBar.addView(t.lin(0, WRAP, 1f))
        }
    }

    fun show(i: Int) {
        tab = i
        buildTabs()
        content.removeAllViews()
        val page = vbox().apply { setPadding(0, dp(8), 0, dp(24)) }
        when (i) {
            0 -> lastNight(page)
            1 -> trends(page)
            2 -> insights(page)
            else -> settings(page)
        }
        val sv = ScrollView(this).apply { isFillViewport = true; addView(page) }
        content.addView(sv)
    }

    private fun title(page: LinearLayout, s: String) {
        page.addView(label(s, 28f, C.TEXT, true).lin(l = dp(18), t = dp(8), b = dp(6)))
    }

    // ---------------- Setup / permissions ----------------

    private fun setupCards(page: LinearLayout) {
        if (!Collector.hasUsageAccess(this)) {
            val c = card(C.CARD2)
            c.addView(label("One step to start", 22f, C.ACCENT, true))
            c.addView(label("Yogi Sleep learns your sleep from when your phone is used and when it rests. " +
                    "Please allow \"Usage access\" for Yogi Sleep on the next screen. Everything stays on this phone.", 18f))
            c.addView(button("Open Usage access") {
                try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }.lin(t = dp(12)))
            c.addView(label("If Yogi Sleep is not shown directly, find it in the list and switch it on.", 15f, C.SUB).lin(t = dp(6)))
            page.addView(c)
        } else if (!Sched.canNotify(this) && !Store.bool("hideNotifCard", false)) {
            val c = card(C.CARD2)
            c.addView(label("Reminders are off", 20f, C.ACCENT, true))
            c.addView(label("Allow notifications to get the bedtime reminder and the morning summary.", 18f))
            c.addView(buttons("Allow" to { openNotifSettings() }, "Not now" to { Store.setBool("hideNotifCard", true); show(tab) }).lin(t = dp(10)))
            page.addView(c)
        }
        val last = Store.long("lastCheck", 0L)
        if (last > 0 && System.currentTimeMillis() - last > 36 * 3600_000L) {
            val c = card(C.CARD2)
            c.addView(label("Background checks are being stopped", 19f, C.USE, true))
            c.addView(label("Your phone's battery saver is stopping Yogi Sleep. Android only keeps phone-use history for a few days, " +
                    "so open the app daily or allow it to run in the background.", 17f))
            c.addView(button("Battery settings", C.CARD, C.ACCENT) { openBattery() }.lin(t = dp(10)))
            page.addView(c)
        }
    }

    private fun buttons(vararg items: Pair<String, () -> Unit>): LinearLayout {
        val r = hbox()
        items.forEachIndexed { i, (s, f) ->
            r.addView(button(s, if (i == 0) C.ACCENT else C.CARD, if (i == 0) C.DARKTEXT else C.TEXT) { f() }
                .lin(0, WRAP, 1f, l = if (i > 0) dp(8) else 0))
        }
        return r
    }

    private fun openNotifSettings() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            && !Store.bool("askedNotif2", false)) {
            Store.setBool("askedNotif2", true)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        } catch (_: Exception) { openAppDetails() }
    }

    private fun openAppDetails() {
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
    }

    private fun openBattery() {
        try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { openAppDetails() }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        show(tab)
    }

    // ---------------- Tab 1: last night ----------------

    private fun lastNight(page: LinearLayout) {
        setupCards(page)
        val nights = Brain.nights(this)
        if (nights.isEmpty()) {
            title(page, "Last night")
            val c = card()
            c.addView(label(if (Collector.hasUsageAccess(this))
                "No night found yet. Android keeps only a few days of phone-use history; after your next night the result shows here." +
                        "\n\nTip: keep using your phone normally. The model learns your own rhythm over the first week."
            else "Waiting for Usage access.", 18f))
            page.addView(c)
            return
        }
        if (dayIndex < 0 || dayIndex >= nights.size) dayIndex = nights.size - 1
        val n = nights[dayIndex]

        // day switcher
        val nav = hbox().apply { setPadding(dp(8), 0, dp(8), 0) }
        nav.addView(button("◀", C.CARD, C.TEXT) { if (dayIndex > 0) { dayIndex--; show(0) } }.lin(dp(64), WRAP))
        nav.addView(label(n.longDay(), 21f, C.TEXT, true).apply { gravity = Gravity.CENTER }.lin(0, WRAP, 1f))
        nav.addView(button("▶", C.CARD, C.TEXT) { if (dayIndex < nights.size - 1) { dayIndex++; show(0) } }.lin(dp(64), WRAP))
        page.addView(nav.lin(t = dp(4), b = dp(4)))

        if (!n.found) {
            val c = card()
            c.addView(label("No main sleep found", 22f, C.ACCENT, true))
            c.addView(label(if (!n.known) "There was not enough phone-use history for this night (the app may not have been running yet)."
            else "The phone was in use through the night, or there was no long quiet period. If you did sleep, enter the times.", 18f))
            c.addView(button("Enter my sleep times") { editParts(n) }.lin(t = dp(12)))
            page.addView(c)
            napCard(page, n)
            return
        }

        val top = card()
        val row = hbox()
        val ring = ScoreRing(this).apply { score = n.score }
        row.addView(ring.lin(dp(150), dp(150)))
        val facts = vbox().apply { setPadding(dp(14), 0, 0, 0) }
        facts.addView(label(if (n.split) "Slept (in ${n.parts.size} parts)" else "Slept", 16f, C.SUB))
        facts.addView(label(dur(n.sleepMin), 30f, C.TEXT, true))
        facts.addView(label("${hhmm(n.onset)}  →  ${hhmm(n.wake)}", 24f, C.ACCENT, true).lin(t = dp(6)))
        facts.addView(label(when {
            n.interruptions == 0 -> "No awakenings"
            n.interruptions == 1 -> "Woke once, ${dur(n.wasoMin)} awake"
            else -> "Woke ${n.interruptions} times, ${dur(n.wasoMin)} awake"
        }, 17f, C.SUB).lin(t = dp(4)))
        row.addView(facts.lin(0, WRAP, 1f))
        top.addView(row)
        top.addView(label(when {
            n.corrected -> "✔ Times entered by you"
            n.confirmed -> "✔ Confirmed by you"
            else -> "Model certainty: ${n.confidence}%" + if (n.coarse) " (older Android: rough estimate)" else ""
        }, 16f, if (n.confirmed || n.corrected) C.GOOD else C.SUB).lin(t = dp(8)))
        page.addView(top)

        // sleep parts, one line each, with the awake time between them
        val pc = card()
        pc.addView(label(if (n.split) "Your sleep in parts" else "Your sleep", 20f, C.TEXT, true).lin(b = dp(4)))
        for (line in n.partLines()) {
            val awake = line.startsWith("Awake")
            pc.addView(label(line, 18f, if (awake) C.USE else C.TEXT, !awake).lin(t = dp(4)))
        }
        val facts2 = ArrayList<String>()
        facts2 += "Time from falling asleep to waking: ${dur(n.inBedMin)}"
        facts2 += "Awake after first falling asleep (WASO): ${dur(n.wasoMin)}"
        facts2 += "Sleep efficiency: ${(n.efficiency * 100).toInt()}%" + if (n.efficiency >= 0.85) " (good)" else " (85% or more is good)"
        facts2 += "Phone use during the night: ${dur(n.nightUse)}"
        if (n.eveUse > 0) facts2 += "Phone use from 21:00 until sleep: ${dur(n.eveUse)}"
        if (n.napMin > 0) facts2 += "With naps, ${dur(n.sleepMin + n.napMin)} of sleep in all"
        for (f in facts2) pc.addView(label(f, 16f, C.SUB).lin(t = dp(3)))
        page.addView(pc)

        val tl = card()
        tl.addView(label("Your night", 20f, C.TEXT, true).lin(b = dp(8)))
        tl.addView(Timeline(this).apply { rec = n }.lin(MATCH, WRAP))
        page.addView(tl)

        if (!n.confirmed && !n.corrected) {
            val q = card(C.CARD2)
            q.addView(label("Is this right?", 21f, C.TEXT, true))
            q.addView(label("Your answer teaches the model your own habits. You can also split or join the sleep parts.", 16f, C.SUB))
            q.addView(buttons("Yes, right" to { Brain.confirm(this, n); toast("Thank you. The model learned from this night."); show(0) },
                "Edit parts" to { editParts(n) }).lin(t = dp(12)))
            page.addView(q)
        } else {
            page.addView(button("Edit sleep parts", C.CARD, C.TEXT) { editParts(n) }.lin(l = dp(12), r = dp(12), t = dp(6), b = dp(6)))
        }

        napCard(page, n)

        if (n.anomaly.isNotEmpty()) {
            val a = card()
            a.addView(label("Unusual night", 20f, C.USE, true))
            a.addView(label(n.anomaly, 18f))
            page.addView(a)
        }
        val ex = card()
        ex.addView(label("Why this score", 20f, C.TEXT, true))
        ex.addView(label(n.explain, 18f, C.SUB).lin(t = dp(4)))
        page.addView(ex)
    }

    /** Naps of the day after this night: suggestions to confirm, confirmed ones, and "add a nap". */
    private fun napCard(page: LinearLayout, n: NightRec) {
        val shown = n.naps.filter { it.status != 2 }
        val c = card()
        c.addView(label("Naps on ${n.longDay()}", 20f, C.TEXT, true))
        if (shown.isEmpty()) c.addView(label("No nap recorded.", 17f, C.SUB).lin(t = dp(4)))
        for (nap in shown) {
            c.addView(label("${hhmm(nap.start)}–${hhmm(nap.end)} (${dur(nap.len)})", 19f, C.TEXT, true).lin(t = dp(8)))
            if (nap.status == 0) {
                c.addView(label("Possible nap: the phone lay still and unused. Did you nap?", 16f, C.SUB))
                c.addView(buttons("Yes, I napped" to { Brain.setNap(this, n, nap, 1); show(0) },
                    "No" to { Brain.setNap(this, n, nap, 2); show(0) }).lin(t = dp(6)))
            } else {
                c.addView(button("Remove this nap", C.CARD2, C.TEXT) { Brain.setNap(this, n, nap, 2); show(0) }.lin(t = dp(6)))
            }
        }
        c.addView(button("Add a nap", C.CARD2, C.ACCENT) {
            pickTime(14 * 60, "Nap: fell asleep") { s ->
                pickTime(s + 30, "Nap: woke up") { e ->
                    toast(if (Brain.addNap(this, n, s, e)) "Nap saved" else "A nap should be 10 minutes to 4 hours")
                    show(0)
                }
            }
        }.lin(t = dp(10)))
        page.addView(c)
    }

    /**
     * Edit the night's sleep parts: change each part's times, remove a part, or add one
     * (for example "asleep 22:30–01:00, then again 02:00–06:30"). Saving retrains the model.
     */
    private fun editParts(n: NightRec, start: List<Pair<Int, Int>>? = null) {
        val list = ArrayList(start ?: if (n.found && n.parts.isNotEmpty())
            n.parts.map { (WINDOW_START_MIN + it[0]) % 1440 to (WINDOW_START_MIN + it[1]) % 1440 }
        else listOf(Brain.bedtime(this) to Brain.wakeTime(this)))
        val box = vbox().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        var dlg: AlertDialog? = null
        fun reopen(l: List<Pair<Int, Int>>) { dlg?.dismiss(); editParts(n, l) }
        box.addView(label("Times between 18:00 and 14:00. Leave a gap where you were awake.", 16f, C.SUB).lin(b = dp(8)))
        list.forEachIndexed { k, (s, e) ->
            box.addView(label("Sleep ${k + 1}: ${hhmm(s)} – ${hhmm(e)}", 20f, C.TEXT, true).lin(t = dp(8)))
            box.addView(buttonsSmall(
                "Change" to {
                    pickTime(s, "Sleep ${k + 1}: fell asleep") { ns ->
                        pickTime(e, "Sleep ${k + 1}: woke up") { ne ->
                            val l = ArrayList(list); l[k] = ns to ne; reopen(l)
                        }
                    }
                },
                "Remove" to { if (list.size > 1) { val l = ArrayList(list); l.removeAt(k); reopen(l) } }
            ).lin(t = dp(4)))
        }
        box.addView(button("+ Add a sleep part", C.CARD2, C.ACCENT) {
            val lastEnd = list.lastOrNull()?.second ?: Brain.bedtime(this)
            pickTime(lastEnd + 60, "New part: fell asleep") { ns ->
                pickTime(ns + 120, "New part: woke up") { ne -> val l = ArrayList(list); l.add(ns to ne); reopen(l) }
            }
        }.lin(t = dp(14)))
        val sv = ScrollView(this).apply { addView(box) }
        dlg = AlertDialog.Builder(this).setTitle("Sleep parts").setView(sv)
            .setPositiveButton("Save") { _, _ ->
                val ok = Brain.correctParts(this, n, list)
                toast(if (ok) "Saved. The model is retrained with your times."
                else "These times do not fit this night (18:00 to 14:00, each part at least 10 minutes).")
                show(0)
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun buttonsSmall(vararg items: Pair<String, () -> Unit>): LinearLayout {
        val r = hbox()
        items.forEachIndexed { i, (s, f) ->
            r.addView(button(s, C.CARD2, C.TEXT) { f() }.apply { minHeight = dp(48); setPadding(dp(8), dp(8), dp(8), dp(8)) }
                .lin(0, WRAP, 1f, l = if (i > 0) dp(8) else 0))
        }
        return r
    }

    // ---------------- Tab 2: trends ----------------

    private fun trends(page: LinearLayout) {
        title(page, "Trends")
        val chips = hbox().apply { setPadding(dp(14), 0, dp(14), 0) }
        chips.addView(chip("Week", !monthView) { monthView = false; show(1) })
        chips.addView(chip("Month", monthView) { monthView = true; show(1) })
        page.addView(chips)
        val days = if (monthView) 30 else 7
        val list = Brain.lastDays(this, days)
        val goal = Store.int("goal", 480)
        val c = card()
        c.addView(label("Hours slept each night", 20f, C.TEXT, true))
        c.addView(label("Dashed line: your goal of ${dur(goal)}", 15f, C.SUB).lin(b = dp(8)))
        c.addView(Bars(this).apply { nights = list; goalMin = goal }.lin(MATCH, WRAP))
        page.addView(c)

        val s = Brain.stats(this, days)
        if (s.nights == 0) {
            page.addView(card().apply { addView(label("Not enough nights yet. Trends appear after a few nights.", 18f)) })
            return
        }
        fun stat(name: String, value: String, note: String) {
            val k = card()
            k.addView(label(name, 17f, C.SUB))
            k.addView(label(value, 26f, C.TEXT, true))
            if (note.isNotEmpty()) k.addView(label(note, 16f, C.SUB))
            page.addView(k)
        }
        stat("Average sleep", dur(s.avgSleep), "over ${s.nights} nights")
        stat("Usual bedtime  →  wake", "${hhmm(s.avgOnset)}  →  ${hhmm(s.avgWake)}",
            "Bedtime varies by about ${s.bedSd} minutes")
        val sri = s.sri
        if (sri != null) stat("Sleep Regularity Index", "$sri / 100",
            "How alike your sleep and wake times are from day to day. Healthy adults: about 60 to 85.")
        else stat("Regularity", "${s.regularity} / 100", "Higher means more regular sleep times")
        stat("Sleep efficiency", "${s.efficiency}%", "Share of the night spent asleep. 85% or more is good.")
        stat("Awakenings", String.format(java.util.Locale.US, "%.1f a night", s.awakenings),
            if (s.splitNights > 0) "Broken into parts on ${s.splitNights} of ${s.nights} nights" else "No split nights")
        stat("Phone use during the night", "${dur(s.nightUse)} a night", "Between falling asleep and waking up")
        if (s.napMin > 0) stat("Naps", dur(s.napMin), "in total over these days")
        val ch = s.chrono
        if (ch != null) stat("Body clock (chronotype)", Analytics.chronotypeLabel(ch).replaceFirstChar { it.uppercase() },
            "Mid-sleep on free days, corrected for catch-up sleep: ${hhmm(ch)}")
        stat("Sleep debt (last 14 days)", dur(s.debt), if (s.debt <= 60) "Well rested" else "Try going to bed a little earlier")
        stat("Social jet lag", String.format(java.util.Locale.US, "%.1f h", s.jetLag),
            "Difference between free days and work days. Under 1 hour is good.")
        if (s.forecastSleep > 0)
            stat("Forecast for tonight", dur(s.forecastSleep), "Likely bedtime about ${hhmm(s.forecastOnset)} (from your recent trend)")
    }

    // ---------------- Tab 3: insights ----------------

    private fun insights(page: LinearLayout) {
        title(page, "Insights")
        val list = Brain.insights(this)
        if (list.isEmpty()) {
            page.addView(card().apply { addView(label("Insights appear after about 5 nights of data.", 18f)) })
        }
        for ((head, body) in list) {
            val c = card()
            c.addView(label(head, 20f, C.ACCENT, true))
            c.addView(label(body, 18f).lin(t = dp(4)))
            page.addView(c)
        }
        val m = card(C.CARD2)
        m.addView(label("How the model works", 20f, C.TEXT, true))
        m.addView(label(Brain.modelText(this), 17f, C.SUB).lin(t = dp(4)))
        page.addView(m)
    }

    // ---------------- Tab 4: settings ----------------

    private fun pickTime(cur: Int, title: String, done: (Int) -> Unit) {
        val t = ((cur % 1440) + 1440) % 1440
        val d = TimePickerDialog(this, { _, h, m -> done(h * 60 + m) }, t / 60, t % 60,
            android.text.format.DateFormat.is24HourFormat(this))
        d.setTitle(title); d.show()
    }

    private fun choose(title: String, items: Array<String>, done: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setItems(items) { _, w -> done(w) }.show()
    }

    private fun settings(page: LinearLayout) {
        title(page, "Settings")
        page.addView(section("Sleep goal"))
        val g = card()
        g.addView(row("Hours of sleep I need", dur(Store.int("goal", 480))) {
            val opts = arrayOf(360, 390, 420, 450, 480, 510, 540)
            choose("Sleep goal", opts.map { dur(it) }.toTypedArray()) { Store.setInt("goal", opts[it]); show(3) }
        })
        g.addView(divider())
        val fd = Store.str("freeDays", "17")   // Calendar day numbers: 1 = Sunday ... 7 = Saturday
        g.addView(label("My free days (no work)", 19f, C.TEXT, true).lin(t = dp(8)))
        val names = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        val wrap = hbox()
        val wrap2 = hbox()
        names.forEachIndexed { i, s ->
            val k = (i + 1).toString()
            val on = fd.contains(k)
            (if (i < 4) wrap else wrap2).addView(chip(s, on) {
                Store.setStr("freeDays", if (on) fd.replace(k, "") else fd + k); show(3)
            })
        }
        g.addView(wrap); g.addView(wrap2)
        page.addView(g)

        page.addView(section("Reminders"))
        val r = card()
        r.addView(toggle("Wind-down reminder", "Before your usual bedtime (${hhmm(Brain.bedtime(this))})", Store.bool("nWind", true)) {
            Store.setBool("nWind", it); Sched.all(this)
        })
        r.addView(row("Remind me before bedtime", dur(Store.int("windMin", 30))) {
            val opts = arrayOf(15, 30, 45, 60, 90)
            choose("Minutes before bedtime", opts.map { dur(it) }.toTypedArray()) { Store.setInt("windMin", opts[it]); Sched.all(this); show(3) }
        })
        r.addView(row("My bedtime", if (Store.int("bedSet", -1) < 0) "Learned automatically" else hhmm(Store.int("bedSet", 0))) {
            choose("Bedtime", arrayOf("Learn it from my sleep", "Set a fixed time")) {
                if (it == 0) { Store.setInt("bedSet", -1); Sched.all(this); show(3) }
                else pickTime(Brain.bedtime(this), "Bedtime") { m -> Store.setInt("bedSet", m); Sched.all(this); show(3) }
            }
        })
        r.addView(divider())
        r.addView(toggle("Morning summary", "How you slept, after you wake up", Store.bool("nMorning", true)) { Store.setBool("nMorning", it) })
        r.addView(divider())
        r.addView(toggle("Night nudges", "A gentle reminder to put the phone down when you use it in your sleep time (at most 2 a night)",
            Store.bool("nLate", true)) { Store.setBool("nLate", it) })
        r.addView(row("Alert after", "${Store.int("lateMin", 10)} minutes of use in half an hour") {
            val opts = arrayOf(5, 10, 15, 20)
            choose("Alert after minutes of use", opts.map { "$it minutes" }.toTypedArray()) { Store.setInt("lateMin", opts[it]); show(3) }
        })
        r.addView(divider())
        r.addView(toggle("Weekly insights", "Sunday morning", Store.bool("nWeek", true)) { Store.setBool("nWeek", it) })
        r.addView(button("Notification settings", C.CARD2, C.TEXT) { openNotifSettings() }.lin(t = dp(8)))
        page.addView(r)

        page.addView(section("Smart wake alarm"))
        val w = card()
        w.addView(toggle("Smart wake", "Rings in a lighter moment before your wake time. Works best with the phone on the bed.",
            Store.bool("smart", false)) {
            Store.setBool("smart", it); Sched.rearmWake(this)
            if (it && !Sched.canExact(this) && Build.VERSION.SDK_INT >= 31) {
                try { startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
            }
            show(3)
        })
        w.addView(row("Wake me by", hhmm(Store.int("wakeAt", 420))) {
            pickTime(Store.int("wakeAt", 420), "Wake me by") { m -> Store.setInt("wakeAt", m); Sched.rearmWake(this); show(3) }
        })
        w.addView(row("Wake window", "${Store.int("wakeWin", 30)} minutes before") {
            val opts = arrayOf(10, 20, 30, 45)
            choose("Wake window", opts.map { "$it minutes" }.toTypedArray()) { Store.setInt("wakeWin", opts[it]); Sched.rearmWake(this); show(3) }
        })
        if (Store.bool("smart", false) && Build.VERSION.SDK_INT >= 34) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (!nm.canUseFullScreenIntent()) w.addView(button("Allow full-screen alarm", C.CARD2, C.ACCENT) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
            }.lin(t = dp(8)))
        }
        w.addView(button("Test the alarm", C.CARD2, C.TEXT) { startActivity(Intent(this, WakeActivity::class.java)) }.lin(t = dp(8)))
        page.addView(w)

        page.addView(section("Sensing"))
        val s = card()
        s.addView(toggle("Motion sensing", "A 3-second motion check every half hour at night. Helps when the phone is untouched.",
            Store.bool("motion", true)) { Store.setBool("motion", it) })
        s.addView(toggle("Nap suggestions", "Suggest a nap when the phone lay still and unused in the daytime (you confirm it). One check an hour.",
            Store.bool("naps", true)) { Store.setBool("naps", it); Sched.all(this) })
        s.addView(button("Usage access", C.CARD2, C.TEXT) {
            try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } catch (_: Exception) {}
        }.lin(t = dp(8)))
        s.addView(button("Battery: let it run in background", C.CARD2, C.TEXT) { openBattery() }.lin(t = dp(8)))
        page.addView(s)

        page.addView(section("Display"))
        val d = card()
        d.addView(row("Text size", arrayOf("Large", "Extra large", "Huge")[Store.int("uitext", 0).coerceIn(0, 2)]) {
            choose("Text size", arrayOf("Large", "Extra large", "Huge")) { Store.setInt("uitext", it); show(3) }
        })
        page.addView(d)

        page.addView(section("Your data"))
        val e = card()
        e.addView(label("All data stays on this phone. The app has no internet permission.", 17f, C.SUB))
        e.addView(button("Export as CSV") { exportCsv() }.lin(t = dp(10)))
        e.addView(button("Share summary as text", C.CARD2, C.TEXT) { shareText(Brain.csv(this), "Yogi Sleep") }.lin(t = dp(8)))
        e.addView(button("Reset the learned model", C.CARD2, C.TEXT) {
            AlertDialog.Builder(this).setMessage("Forget what the model learned about you and start fresh? Your nights stay.")
                .setPositiveButton("Reset") { _, _ -> Brain.resetModel(this); toast("Model reset"); show(3) }
                .setNegativeButton("Cancel", null).show()
        }.lin(t = dp(8)))
        e.addView(button("Delete all data", C.CARD2, C.USE) {
            AlertDialog.Builder(this).setMessage("Delete all nights and the learned model from this phone? This cannot be undone.")
                .setPositiveButton("Delete") { _, _ -> Brain.deleteAll(this); dayIndex = -1; toast("Deleted"); show(3) }
                .setNegativeButton("Cancel", null).show()
        }.lin(t = dp(8)))
        page.addView(e)
        page.addView(label("Yogi Sleep ${versionName()}", 14f, C.SUB).apply { gravity = Gravity.CENTER }.lin(t = dp(16)))
    }

    private fun versionName(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Exception) { "" }

    private fun exportCsv() {
        try {
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/csv")
                .putExtra(Intent.EXTRA_TITLE, "yogi-sleep.csv")
            startActivityForResult(i, exportCode)
        } catch (_: Exception) { shareText(Brain.csv(this), "Yogi Sleep") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val uri = data?.data
        if (req == exportCode && res == RESULT_OK && uri != null) {
            try {
                contentResolver.openOutputStream(uri)?.use { it.write(Brain.csv(this).toByteArray()) }
                toast("Saved")
            } catch (_: Exception) { toast("Could not save") }
        }
    }
}
