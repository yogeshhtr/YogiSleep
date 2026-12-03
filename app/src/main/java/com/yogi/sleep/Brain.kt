package com.yogi.sleep

import android.content.Context
import com.yogi.sleep.engine.Analytics
import com.yogi.sleep.engine.Minute
import com.yogi.sleep.engine.NapFinder
import com.yogi.sleep.engine.NightSummary
import com.yogi.sleep.engine.PersonalModel
import com.yogi.sleep.engine.SleepEngine
import com.yogi.sleep.engine.TimeMath
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.Locale

/** A daytime nap: minute of day it started, length, and 0 = suggested, 1 = confirmed, 2 = rejected. */
class NapRec(val start: Int, val len: Int, var status: Int) {
    val end: Int get() = (start + len) % 1440
    override fun toString() = "$start-$len-$status"
    companion object {
        fun parse(s: String): NapRec? {
            val p = s.split('-').mapNotNull { it.toIntOrNull() }
            return if (p.size == 3) NapRec(p[0], p[1], p[2]) else null
        }
    }
}

/** One analysed night as stored on the phone (keyed by the date you woke up). */
class NightRec(val day: Int) {
    var found = false
    var known = true
    var coarse = false
    var onsetIdx = -1; var wakeIdx = -1          // minutes from 18:00 the evening before
    var sleepMin = 0; var inBedMin = 0; var wasoMin = 0; var interruptions = 0
    var efficiency = 0.0
    var score = 0; var confidence = 0
    var confirmed = false; var corrected = false; var done = false; var learned = false
    var freeDay = false
    var preUse = 0                               // minutes of phone use in the hour before falling asleep
    var eveUse = 0                               // minutes of phone use from 21:00 until falling asleep
    var nightUse = 0                             // minutes of phone use between falling asleep and waking up
    var anomaly = ""; var explain = ""
    var states = ""; var post = ""; var use = "" // one character per minute (timeline)
    var unlocks: List<Int> = emptyList()
    var parts: List<IntArray> = emptyList()      // sleep parts [start, end) as window indices
    var naps: MutableList<NapRec> = ArrayList()

    val onset: Int get() = (WINDOW_START_MIN + onsetIdx) % 1440
    val wake: Int get() = (WINDOW_START_MIN + wakeIdx) % 1440
    val split: Boolean get() = parts.size > 1
    val napMin: Int get() = naps.filter { it.status == 1 }.sumOf { it.len }

    fun cal(): Calendar = Calendar.getInstance().apply {
        clear(); set(day / 10000, (day / 100) % 100 - 1, day % 100, 12, 0)
    }
    fun epochDay(): Long {
        val c = cal()
        return (c.timeInMillis + c.timeZone.getOffset(c.timeInMillis)) / 86_400_000L
    }
    fun shortDay(weekday: Boolean): String {
        val c = cal()
        return if (weekday) arrayOf("Su", "Mo", "Tu", "We", "Th", "Fr", "Sa")[c.get(Calendar.DAY_OF_WEEK) - 1]
        else "${day % 100}"
    }
    fun longDay(): String {
        val c = cal()
        val wd = arrayOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")[c.get(Calendar.DAY_OF_WEEK) - 1]
        val mo = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")[c.get(Calendar.MONTH)]
        return "$wd ${day % 100} $mo"
    }
    fun summary(): NightSummary? = if (!found) null else
        NightSummary(epochDay(), onset, wake, sleepMin, interruptions, freeDay, efficiency)

    /** Minutes of phone use between window indices [a, b). */
    fun useIn(a: Int, b: Int): Int {
        var s = 0
        for (i in maxOf(0, a) until minOf(b, use.length)) s += use[i].digitToIntOrNull() ?: 0
        return Math.round(s / 9f)
    }

    /** "Sleep 1: 22:30–01:00 (2 h 30 min) · Awake: 1 h, phone used 50 min · Sleep 2: ..." as lines. */
    fun partLines(): List<String> {
        val out = ArrayList<String>()
        parts.forEachIndexed { k, p ->
            if (k > 0) {
                val a = parts[k - 1][1]; val b = p[0]
                out += "Awake: ${hhmm(WINDOW_START_MIN + a)}–${hhmm(WINDOW_START_MIN + b)}, ${dur(b - a)}" +
                        (useIn(a, b).let { if (it >= 1) ", phone used $it min" else ", phone not used" })
            }
            val slept = states.substring(minOf(p[0], states.length), minOf(p[1], states.length)).count { it == '1' }
            out += "Sleep ${k + 1}: ${hhmm(WINDOW_START_MIN + p[0])}–${hhmm(WINDOW_START_MIN + p[1])} (${dur(if (slept > 0) slept else p[1] - p[0])})"
        }
        return out
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("day", day); put("found", found); put("known", known); put("coarse", coarse)
        put("on", onsetIdx); put("wk", wakeIdx); put("sl", sleepMin); put("bed", inBedMin); put("waso", wasoMin)
        put("int", interruptions); put("eff", efficiency); put("score", score); put("conf", confidence)
        put("ok", confirmed); put("fix", corrected); put("final", done); put("learned", learned); put("free", freeDay)
        put("pre", preUse); put("eve", eveUse); put("nuse", nightUse); put("anom", anomaly); put("why", explain)
        put("st", states); put("post", post); put("use", use); put("unl", unlocks.joinToString(","))
        put("parts", parts.joinToString(",") { "${it[0]}-${it[1]}" })
        put("naps", naps.joinToString(","))
    }

    companion object {
        fun from(o: JSONObject): NightRec = NightRec(o.getInt("day")).apply {
            found = o.optBoolean("found"); known = o.optBoolean("known", true); coarse = o.optBoolean("coarse")
            onsetIdx = o.optInt("on", -1); wakeIdx = o.optInt("wk", -1); sleepMin = o.optInt("sl"); inBedMin = o.optInt("bed")
            wasoMin = o.optInt("waso"); interruptions = o.optInt("int"); efficiency = o.optDouble("eff", 0.0)
            score = o.optInt("score"); confidence = o.optInt("conf"); confirmed = o.optBoolean("ok"); corrected = o.optBoolean("fix")
            done = o.optBoolean("final"); learned = o.optBoolean("learned"); freeDay = o.optBoolean("free")
            preUse = o.optInt("pre"); eveUse = o.optInt("eve"); nightUse = o.optInt("nuse")
            anomaly = o.optString("anom"); explain = o.optString("why")
            states = o.optString("st"); post = o.optString("post"); use = o.optString("use")
            unlocks = o.optString("unl").split(',').mapNotNull { it.toIntOrNull() }
            parts = o.optString("parts").split(',').mapNotNull { s ->
                val p = s.split('-').mapNotNull { it.toIntOrNull() }
                if (p.size == 2) intArrayOf(p[0], p[1]) else null
            }
            if (parts.isEmpty() && found && onsetIdx >= 0) parts = listOf(intArrayOf(onsetIdx, wakeIdx))
            naps = o.optString("naps").split(',').mapNotNull { NapRec.parse(it) }.toMutableList()
        }
    }
}

class Stats {
    var nights = 0; var avgSleep = 0; var avgOnset = 0; var avgWake = 0; var bedSd = 0
    var regularity = 0; var debt = 0; var jetLag = 0.0; var forecastSleep = 0; var forecastOnset = 0
    var efficiency = 0; var sri: Int? = null; var chrono: Int? = null; var awakenings = 0.0
    var nightUse = 0; var splitNights = 0; var napMin = 0
}

/** Connects the collected data, the sleep engine, the stored nights and the screens. */
object Brain {
    private var cache: MutableList<NightRec>? = null
    private fun file(c: Context) = File(c.filesDir, "nights.json")

    private fun model(): PersonalModel = PersonalModel.deserialize(Store.str("model", ""))
    private fun saveModel(m: PersonalModel) = Store.setStr("model", m.serialize())

    @Synchronized
    fun nights(c: Context): List<NightRec> {
        Store.init(c)
        cache?.let { return ArrayList(it) }
        val list = ArrayList<NightRec>()
        try {
            val f = file(c)
            if (f.exists()) {
                val a = JSONArray(f.readText())
                for (i in 0 until a.length()) list.add(NightRec.from(a.getJSONObject(i)))
            }
        } catch (_: Exception) {}
        list.sortBy { it.day }
        cache = list
        return ArrayList(list)
    }

    @Synchronized
    private fun save(c: Context, list: List<NightRec>) {
        val sorted = list.sortedBy { it.day }
        val a = JSONArray()
        val keepTimeline = sorted.size - 90
        sorted.forEachIndexed { i, n ->
            if (i < keepTimeline) { n.states = ""; n.post = ""; n.use = ""; n.unlocks = emptyList() } // keep file small
            a.put(n.toJson())
        }
        val f = file(c)
        val tmp = File(c.filesDir, "nights.tmp")
        tmp.writeText(a.toString())
        if (!tmp.renameTo(f)) { f.writeText(a.toString()); tmp.delete() }
        cache = sorted.toMutableList()
    }

    @Synchronized
    private fun put(c: Context, n: NightRec) {
        val list = nights(c).filter { it.day != n.day }.toMutableList()
        list.add(n)
        save(c, list)
        SleepWidget.update(c)
    }

    fun summaries(c: Context, before: Int = Int.MAX_VALUE): List<NightSummary> =
        nights(c).filter { it.day < before }.mapNotNull { it.summary() }

    fun goal(): Int = Store.int("goal", 480)

    fun isFree(dayMs: Long): Boolean {
        val cal = Calendar.getInstance(); cal.timeInMillis = dayMs
        return Store.str("freeDays", "17").contains(cal.get(Calendar.DAY_OF_WEEK).toString())
    }

    private fun minutes(f: Features, upTo: Int): List<Minute> =
        List(upTo) { i -> Minute(f.interact[i], f.unlock[i], f.charging[i], f.still[i], f.minuteOfDay(i)) }

    private fun useMinutes(f: Features, a: Int, b: Int): Int {
        var s = 0.0
        for (i in maxOf(0, a) until minOf(b, f.n)) s += f.interact[i]
        return s.toInt()
    }

    /** Fills the usage-derived numbers that every night needs (also for user-entered nights). */
    private fun useStats(n: NightRec, f: Features) {
        n.preUse = useMinutes(f, n.onsetIdx - 60, n.onsetIdx)
        n.eveUse = useMinutes(f, 3 * 60, n.onsetIdx)   // index 180 = 21:00
        n.nightUse = useMinutes(f, n.onsetIdx, n.wakeIdx)
    }

    /** Analyses (or re-analyses) the night that ended on the date of [dayMs]. Confirmed nights are kept as they are. */
    @Synchronized
    fun process(c: Context, dayMs: Long): NightRec? {
        Store.init(c)
        val key = Collector.dayKey(dayMs)
        val old = nights(c).firstOrNull { it.day == key }
        if (old != null && (old.confirmed || old.corrected || old.done)) return old
        val f = Collector.features(c, dayMs)
        val now = System.currentTimeMillis()
        val upTo = ((now - f.startMs) / MIN_MS).toInt().coerceIn(0, f.n)
        if (upTo < 6 * 60) return old            // too early in the evening to say anything
        val n = NightRec(key)
        n.known = f.known; n.coarse = f.coarse
        n.freeDay = isFree(dayMs)
        n.done = upTo >= f.n
        n.naps = old?.naps ?: ArrayList()
        n.use = String(CharArray(upTo) { i -> ('0' + Math.round(f.interact[i] * 9f).coerceIn(0, 9)) })
        n.unlocks = (0 until upTo).filter { f.unlock[it] }
        if (!f.known) { put(c, n); return n }
        val mins = minutes(f, upTo)
        val m = model()
        val r = SleepEngine(m).analyze(mins)
        n.states = String(CharArray(upTo) { i -> if (r.states[i] == 1) '1' else '0' })
        n.post = String(CharArray(upTo) { i -> ('0' + Math.round(r.posterior[i] * 9).toInt().coerceIn(0, 9)) })
        if (r.found) {
            n.found = true
            n.onsetIdx = r.onsetIndex; n.wakeIdx = r.wakeIndex
            n.parts = r.segments.map { intArrayOf(it.startIndex, it.endIndex) }
            n.sleepMin = r.totalSleepMin; n.inBedMin = r.timeInBedMin
            n.interruptions = r.interruptions.size; n.wasoMin = r.interruptions.sumOf { it.lengthMin }
            n.efficiency = r.efficiency
            n.confidence = Math.round(r.confidence * 100).toInt().coerceIn(0, 100)
            useStats(n, f)
            scoreNight(c, n)
        }
        // learn once per night, when the whole window is known
        if (n.done && n.found && old?.learned != true) {
            m.learnFromNight(mins, r)
            saveModel(m)
            n.learned = true
        }
        put(c, n)
        return n
    }

    private fun scoreNight(c: Context, n: NightRec) {
        val s = n.summary() ?: return
        val hist = summaries(c, n.day).takeLast(30)
        val usual = Analytics.learnedBedtime(hist)
        val sc = Analytics.nightScore(s, usual, goal())
        n.score = sc.total
        var why = Analytics.explain(s, sc, usual, goal())
        if (n.split) why += " Your sleep was in ${n.parts.size} parts; the awake time between them is not counted as sleep."
        n.explain = why
        n.anomaly = Analytics.detectAnomalies(hist, s).joinToString(" ") { it.message }
    }

    /** Suggests naps for the day of [dayMs] (after 20:00, once the 11:00-20:00 window is over). */
    @Synchronized
    fun findNaps(c: Context, dayMs: Long) {
        if (!Store.bool("naps", true)) return
        val key = Collector.dayKey(dayMs)
        val n = nights(c).firstOrNull { it.day == key } ?: return
        val f = Collector.dayFeatures(c, dayMs)
        val now = System.currentTimeMillis()
        if (now < f.startMs + f.n * MIN_MS || !f.known) return
        var changed = false
        for (nap in NapFinder.find(minutes(f, f.n))) {
            if (n.naps.none { Math.abs(TimeMath.diff(it.start, nap.startMinuteOfDay)) < 30 }) {
                n.naps.add(NapRec(nap.startMinuteOfDay, nap.lengthMin, 0)); changed = true
            }
        }
        if (changed) put(c, n)
    }

    @Synchronized
    fun setNap(c: Context, n: NightRec, nap: NapRec, status: Int) {
        nap.status = status
        put(c, n)
    }

    /** Adds a nap the user remembers. */
    @Synchronized
    fun addNap(c: Context, n: NightRec, start: Int, end: Int): Boolean {
        val len = ((end - start) % 1440 + 1440) % 1440
        if (len < 10 || len > 240) return false
        n.naps.add(NapRec(start, len, 1))
        put(c, n)
        return true
    }

    /** Re-analyses the last three nights and yesterday's / today's naps (cheap: a few milliseconds each). */
    fun refresh(c: Context) {
        val now = System.currentTimeMillis()
        for (d in 2 downTo 0) {
            try { process(c, now - d * 86_400_000L) } catch (_: Exception) {}
        }
        for (d in 1 downTo 0) {
            try { findNaps(c, now - d * 86_400_000L) } catch (_: Exception) {}
        }
    }

    /** "Yes, that's right": a labelled night, learned with a higher weight. */
    @Synchronized
    fun confirm(c: Context, n: NightRec) {
        if (!n.found) return
        val f = Collector.features(c, n.cal().timeInMillis)
        val mins = minutes(f, minOf(f.n, n.states.length.coerceAtLeast(1)))
        val m = model()
        m.applySegments(mins, n.parts.map { (WINDOW_START_MIN + it[0]) % 1440 to (WINDOW_START_MIN + it[1]) % 1440 }, 0.15)
        saveModel(m)
        n.confirmed = true; n.done = true
        put(c, n)
    }

    /** Single-part correction kept for simple use. */
    fun correct(c: Context, n: NightRec, onsetMin: Int, wakeMin: Int): Boolean =
        correctParts(c, n, listOf(onsetMin to wakeMin))

    /**
     * The user's own sleep parts (minute-of-day pairs). Returns false if one does not fit the
     * 18:00-14:00 window or is shorter than 10 minutes. Overlapping parts are joined.
     */
    @Synchronized
    fun correctParts(c: Context, n: NightRec, list: List<Pair<Int, Int>>): Boolean {
        if (list.isEmpty()) return false
        val idx = ArrayList<IntArray>()
        for ((s, e) in list) {
            val a = ((s - WINDOW_START_MIN) % 1440 + 1440) % 1440
            val b = ((e - WINDOW_START_MIN) % 1440 + 1440) % 1440
            if (a >= WINDOW_LEN || b > WINDOW_LEN || b - a < 10) return false
            idx.add(intArrayOf(a, b))
        }
        idx.sortBy { it[0] }
        val merged = ArrayList<IntArray>()
        for (p in idx) {
            val last = merged.lastOrNull()
            if (last != null && p[0] <= last[1]) last[1] = maxOf(last[1], p[1]) else merged.add(p)
        }
        val on = merged.first()[0]; val wk = merged.last()[1]
        if (merged.sumOf { it[1] - it[0] } < 30) return false
        val f = Collector.features(c, n.cal().timeInMillis)
        val len = maxOf(n.states.length, wk).coerceAtMost(f.n)
        val mins = minutes(f, len)
        val m = model()
        m.applySegments(mins, merged.map { (WINDOW_START_MIN + it[0]) % 1440 to (WINDOW_START_MIN + it[1]) % 1440 }, 0.3)
        saveModel(m)
        // rebuild the night from the user's parts; minutes of real phone use inside a part count as awake
        val st = CharArray(len) { i -> if (merged.any { i >= it[0] && i < it[1] } && f.interact[i] < 0.5f) '1' else '0' }
        var waso = 0; var ints = 0; var i = on
        while (i < wk) {
            if (st[i] == '0') {
                var j = i
                while (j < wk && st[j] == '0') j++
                val inPart = merged.any { i >= it[0] && i < it[1] }
                if (j - i >= 3 || !inPart) { ints++; waso += j - i } else for (k in i until j) st[k] = '1'
                i = j
            } else i++
        }
        n.found = true; n.known = true
        n.onsetIdx = on; n.wakeIdx = wk
        n.parts = merged
        n.inBedMin = wk - on; n.wasoMin = waso; n.interruptions = ints
        n.sleepMin = n.inBedMin - waso
        n.efficiency = if (n.inBedMin > 0) n.sleepMin / n.inBedMin.toDouble() else 0.0
        n.states = String(st)
        n.post = String(CharArray(len) { '9' })
        if (n.use.length < len) n.use = String(CharArray(len) { k -> ('0' + Math.round(f.interact[k] * 9f).coerceIn(0, 9)) })
        n.confidence = 100
        n.corrected = true; n.done = true; n.learned = true
        useStats(n, f)
        scoreNight(c, n)
        put(c, n)
        Sched.all(c)
        return true
    }

    // ---------------- learned times ----------------

    fun bedtime(c: Context): Int {
        Store.init(c)
        val set = Store.int("bedSet", -1)
        if (set >= 0) return set
        return Analytics.learnedBedtime(summaries(c)) ?: 23 * 60
    }

    fun wakeTime(c: Context): Int =
        TimeMath.circularMean(summaries(c).takeLast(14).map { it.wakeMin }) ?: (6 * 60 + 30)

    // ---------------- trends ----------------

    /** One record per calendar day for the last [days] days (empty ones for missing nights). */
    fun lastDays(c: Context, days: Int): List<NightRec> {
        val by = nights(c).associateBy { it.day }
        val out = ArrayList<NightRec>()
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -(days - 1))
        for (i in 0 until days) {
            val k = Collector.dayKey(cal.timeInMillis)
            out.add(by[k] ?: NightRec(k).apply { known = false })
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return out
    }

    /** Per-minute states of the last [days] days for the Sleep Regularity Index (null = no data). */
    private fun stateDays(c: Context, days: Int): List<IntArray?> = lastDays(c, days).map { n ->
        if (!n.known || n.states.length < WINDOW_LEN - 60) null
        else IntArray(n.states.length) { if (n.states[it] == '1') 1 else 0 }
    }

    fun stats(c: Context, days: Int): Stats {
        val s = Stats()
        val recs = lastDays(c, days).filter { it.found }
        val recent = recs.mapNotNull { it.summary() }
        s.nights = recent.size
        if (recent.isEmpty()) return s
        s.avgSleep = recent.map { it.durationMin }.average().toInt()
        s.avgOnset = TimeMath.circularMean(recent.map { it.onsetMin }) ?: 0
        s.avgWake = TimeMath.circularMean(recent.map { it.wakeMin }) ?: 0
        s.bedSd = Analytics.bedtimeSdMin(recent).toInt()
        s.regularity = Analytics.regularityScore(recent) ?: 0
        s.efficiency = (recs.map { it.efficiency }.average() * 100).toInt()
        s.awakenings = recs.map { it.interruptions }.average()
        s.nightUse = recs.map { it.nightUse }.average().toInt()
        s.splitNights = recs.count { it.split }
        s.napMin = lastDays(c, days).sumOf { it.napMin }
        s.sri = Analytics.sleepRegularityIndex(stateDays(c, days))
        val all = summaries(c)
        s.chrono = Analytics.chronotypeMsfSc(all.takeLast(28))
        s.debt = Analytics.sleepDebtMin(lastDays(c, 14).mapNotNull { it.summary() }, goal(), 14)
        s.jetLag = Analytics.socialJetLagHours(all.takeLast(28)) ?: 0.0
        Analytics.forecast(all)?.let { s.forecastSleep = it.durationMin.toInt(); s.forecastOnset = it.onsetMin }
        return s
    }

    /** Plain-language findings from your own data: (headline, explanation). */
    fun insights(c: Context): List<Pair<String, String>> {
        val all = nights(c).filter { it.found }
        if (all.size < 3) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        val last7 = all.takeLast(7)
        val prev7 = all.dropLast(7).takeLast(7)
        val g = goal()
        val avg = last7.map { it.sleepMin }.average().toInt()
        out += (if (avg >= g - 20) "You are meeting your sleep goal" else "You sleep less than your goal") to
                "Over your last ${last7.size} nights you slept ${dur(avg)} on average. Your goal is ${dur(g)}."
        if (prev7.size >= 3) {
            val d = avg - prev7.map { it.sleepMin }.average().toInt()
            if (Math.abs(d) >= 15) out += (if (d > 0) "Sleeping more than last week" else "Sleeping less than last week") to
                    "That is ${dur(Math.abs(d))} ${if (d > 0) "more" else "less"} per night than the week before."
        }
        // split nights
        val splits = last7.filter { it.split }
        if (splits.isNotEmpty()) {
            val gaps = splits.map { r -> (1 until r.parts.size).sumOf { r.parts[it][0] - r.parts[it - 1][1] } }
            val gapUse = splits.map { r -> (1 until r.parts.size).sumOf { r.useIn(r.parts[it - 1][1], r.parts[it][0]) } }
            val starts = splits.map { r -> (WINDOW_START_MIN + r.parts[0][1]) % 1440 }
            out += "Broken sleep on ${splits.size} of ${last7.size} nights" to
                    "You were awake for about ${dur(gaps.average().toInt())} in the middle of the night, usually around " +
                    "${hhmm(TimeMath.circularMean(starts) ?: starts[0])}, and used the phone for about ${dur(gapUse.average().toInt())} of it. " +
                    "If you wake up, try not to pick up the phone: bright screens make it harder to fall asleep again."
        }
        // night-time phone use trend
        val nu7 = last7.map { it.nightUse }.average()
        if (prev7.size >= 3) {
            val nuPrev = prev7.map { it.nightUse }.average()
            if (Math.abs(nu7 - nuPrev) >= 5) out += (if (nu7 < nuPrev) "Less phone use at night" else "More phone use at night") to
                    "During your sleep time you used the phone about ${nu7.toInt()} min a night, compared with ${nuPrev.toInt()} min the week before."
        } else if (nu7 >= 10) out += "Phone use during the night" to
                "Between falling asleep and waking you used the phone about ${nu7.toInt()} min a night."
        // late screen time vs falling asleep
        val recent = all.takeLast(30).filter { it.eveUse >= 0 }
        if (recent.size >= 7) {
            val usual = TimeMath.circularMean(recent.map { it.onset }) ?: 0
            val x = recent.map { it.eveUse.toDouble() }
            val y = recent.map { TimeMath.diff(it.onset, usual).toDouble() }
            val r = Analytics.correlation(x, y)
            val sl = Analytics.slope(x, y)
            if (r != null && sl != null && r > 0.3 && sl > 0.2)
                out += "Late screen time delays your sleep" to
                        "For every 30 minutes of phone use after 21:00 you fell asleep about ${(sl * 30).toInt()} minutes later " +
                        String.format(Locale.US, "(correlation %.2f over %d nights).", r, recent.size)
            else if (r != null) out += "Evening screen time" to
                    "Your phone use after 21:00 does not clearly delay your sleep" +
                    String.format(Locale.US, " (correlation %.2f over %d nights).", r, recent.size)
        }
        // phone use right before sleep vs duration and score
        val hi = all.takeLast(30).filter { it.preUse >= 15 }
        val lo = all.takeLast(30).filter { it.preUse < 5 }
        if (hi.size >= 2 && lo.size >= 2) {
            val dSleep = lo.map { it.sleepMin }.average() - hi.map { it.sleepMin }.average()
            val dScore = lo.map { it.score }.average() - hi.map { it.score }.average()
            if (dSleep > 10 || dScore > 3) out += "Phone use before sleep costs you" to
                    "On nights with 15+ minutes of phone use in the hour before sleep, you slept ${dur(dSleep.toInt())} less " +
                    "and scored ${dScore.toInt()} points lower than on calm evenings."
        }
        // free days vs work days, chronotype
        val sum = all.takeLast(28).mapNotNull { it.summary() }
        val jl = Analytics.socialJetLagHours(sum)
        if (jl != null) {
            val free = sum.filter { it.isFreeDay }.map { it.durationMin }.average().toInt()
            val work = sum.filter { !it.isFreeDay }.map { it.durationMin }.average().toInt()
            out += (if (jl >= 1.0) "Your free days shift your clock" else "Steady across the week") to
                    String.format(Locale.US, "Social jet lag is %.1f hours. You sleep %s on free days and %s on work days.", jl, dur(free), dur(work)) +
                    if (jl >= 1.0) " Keeping wake time within an hour on free days helps." else ""
        }
        val ms = Analytics.chronotypeMsfSc(sum)
        if (ms != null) out += "Your body clock: ${Analytics.chronotypeLabel(ms)}" to
                "On free days, corrected for catch-up sleep, the middle of your sleep is at ${hhmm(ms)}. " +
                "Most adults are between 03:30 and 04:30."
        // regularity
        val sri = Analytics.sleepRegularityIndex(stateDays(c, 14))
        if (sri != null) out += "Sleep Regularity Index: $sri" to
                (if (sri >= 75) "Your sleep and wake times repeat well from day to day. Regular sleep is one of the best habits for health."
                else "Your sleep times change a lot from day to day. Going to bed and getting up at the same times helps your body clock. " +
                        "(100 = identical every day; most healthy adults score 60 to 85.)")
        // efficiency
        val eff = last7.map { it.efficiency }.average()
        if (eff < 0.85) out += String.format(Locale.US, "Sleep efficiency %.0f%%", eff * 100) to
                "Of the time from falling asleep to waking, ${(100 - eff * 100).toInt()}% was spent awake. Above 85% is considered good."
        // unusual nights
        last7.filter { it.anomaly.isNotEmpty() }.takeLast(2).forEach { out += "Unusual: ${it.longDay()}" to it.anomaly }
        val napDays = last7.filter { it.napMin > 0 }
        if (napDays.isNotEmpty()) out += "Naps" to
                "You napped on ${napDays.size} of the last ${last7.size} days, about ${dur(napDays.map { it.napMin }.average().toInt())} each. " +
                "Short naps (under 30 min) before 15:00 disturb night sleep least."
        val late = Store.int("lateCount", 0)
        if (late > 0) out += "Night nudges" to "Yogi Sleep has reminded you $late times to put the phone down at night."
        return out
    }

    fun morningText(n: NightRec): String {
        val head = if (n.split) n.partLines().joinToString(". ") + "." else "${hhmm(n.onset)} → ${hhmm(n.wake)}."
        return head + " " + n.explain + if (n.anomaly.isNotEmpty()) " " + n.anomaly else ""
    }

    fun weeklyText(c: Context): String {
        val s = stats(c, 7)
        if (s.nights < 3) return ""
        return "Average ${dur(s.avgSleep)} over ${s.nights} nights, usual bedtime ${hhmm(s.avgOnset)}, efficiency ${s.efficiency}%" +
                (if (s.splitNights > 0) ", broken sleep on ${s.splitNights} nights" else "") +
                (if (s.debt > 60) ", sleep debt ${dur(s.debt)}." else ".") +
                (insights(c).getOrNull(2)?.let { " " + it.second } ?: "")
    }

    /** Explains what the personal model has learned, in plain words. */
    fun modelText(c: Context): String {
        val m = model()
        val slots = m.prior.slots
        var best = -1; var bestLen = 0; var i = 0
        // longest run of 15-minute slots where sleep is more likely than not (around the clock)
        while (i < slots.size) {
            if (slots[i] > 0.5) {
                var j = i
                while (j < i + slots.size && slots[j % slots.size] > 0.5) j++
                if (j - i > bestLen) { bestLen = j - i; best = i }
                i = j
            } else i++
        }
        val window = if (best >= 0) "${hhmm(best * 15)} to ${hhmm((best + bestLen) * 15)}" else "not learned yet"
        val nUser = nights(c).count { it.confirmed || it.corrected }
        return "A hidden Markov model looks at every minute of the night and decides \"awake\" or \"asleep\" " +
                "from phone use, unlocking, charging and stillness. The Viterbi algorithm finds the most likely night, " +
                "and forward-backward gives the certainty for each minute. Awake spells under 30 minutes are counted as " +
                "brief awakenings; longer ones (up to 4 hours) split the night into separate sleep parts.\n\n" +
                "Your learned sleep window: $window.\n" +
                String.format(Locale.US, "When you sleep, the phone is touched in %.1f%% of minutes; when awake in the evening, %.0f%%.\n",
                    m.pInteract[1] * 100, m.pInteract[0] * 100) +
                "Nights learned: ${m.nightsLearned}. Nights you confirmed or corrected: $nUser (these count much more).\n\n" +
                "Everything is computed on this phone."
    }

    fun csv(c: Context): String {
        val sb = StringBuilder("date,fell_asleep,woke_up,sleep_minutes,time_in_bed_minutes,awake_minutes_waso,awakenings," +
                "efficiency_percent,sleep_parts,phone_use_during_night_min,phone_use_after_21h_min,naps,score,certainty_percent,free_day,checked_by_you,unusual\n")
        for (n in nights(c)) {
            val d = String.format(Locale.US, "%04d-%02d-%02d", n.day / 10000, (n.day / 100) % 100, n.day % 100)
            val naps = n.naps.filter { it.status == 1 }.joinToString(" ") { "${hhmm(it.start)}-${hhmm(it.end)}" }
            if (!n.found) { sb.append("$d,,,,,,,,,,,$naps,,,${n.freeDay},${n.confirmed || n.corrected},\n"); continue }
            val parts = n.parts.joinToString(" ") { "${hhmm(WINDOW_START_MIN + it[0])}-${hhmm(WINDOW_START_MIN + it[1])}" }
            sb.append("$d,${hhmm(n.onset)},${hhmm(n.wake)},${n.sleepMin},${n.inBedMin},${n.wasoMin},${n.interruptions}," +
                    "${(n.efficiency * 100).toInt()},$parts,${n.nightUse},${n.eveUse},$naps,${n.score},${n.confidence},${n.freeDay}," +
                    "${n.confirmed || n.corrected},\"${n.anomaly.replace("\"", "'")}\"\n")
        }
        return sb.toString()
    }

    fun resetModel(c: Context) { Store.setStr("model", "") }

    @Synchronized
    fun deleteAll(c: Context) {
        file(c).delete(); cache = null
        Store.setStr("model", "")
        Store.setInt("lateCount", 0)
        Collector.clearAll(c)
        SleepWidget.update(c)
    }
}
