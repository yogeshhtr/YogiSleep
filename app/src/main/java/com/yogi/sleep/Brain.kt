package com.yogi.sleep

import android.content.Context
import com.yogi.sleep.engine.Analytics
import com.yogi.sleep.engine.Minute
import com.yogi.sleep.engine.NightSummary
import com.yogi.sleep.engine.PersonalModel
import com.yogi.sleep.engine.SleepEngine
import com.yogi.sleep.engine.TimeMath
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.Locale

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
    var anomaly = ""; var explain = ""
    var states = ""; var post = ""; var use = "" // one character per minute (timeline)
    var unlocks: List<Int> = emptyList()

    val onset: Int get() = (WINDOW_START_MIN + onsetIdx) % 1440
    val wake: Int get() = (WINDOW_START_MIN + wakeIdx) % 1440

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

    fun toJson(): JSONObject = JSONObject().apply {
        put("day", day); put("found", found); put("known", known); put("coarse", coarse)
        put("on", onsetIdx); put("wk", wakeIdx); put("sl", sleepMin); put("bed", inBedMin); put("waso", wasoMin)
        put("int", interruptions); put("eff", efficiency); put("score", score); put("conf", confidence)
        put("ok", confirmed); put("fix", corrected); put("final", done); put("learned", learned); put("free", freeDay)
        put("pre", preUse); put("anom", anomaly); put("why", explain)
        put("st", states); put("post", post); put("use", use); put("unl", unlocks.joinToString(","))
    }

    companion object {
        fun from(o: JSONObject): NightRec = NightRec(o.getInt("day")).apply {
            found = o.optBoolean("found"); known = o.optBoolean("known", true); coarse = o.optBoolean("coarse")
            onsetIdx = o.optInt("on", -1); wakeIdx = o.optInt("wk", -1); sleepMin = o.optInt("sl"); inBedMin = o.optInt("bed")
            wasoMin = o.optInt("waso"); interruptions = o.optInt("int"); efficiency = o.optDouble("eff", 0.0)
            score = o.optInt("score"); confidence = o.optInt("conf"); confirmed = o.optBoolean("ok"); corrected = o.optBoolean("fix")
            done = o.optBoolean("final"); learned = o.optBoolean("learned"); freeDay = o.optBoolean("free")
            preUse = o.optInt("pre"); anomaly = o.optString("anom"); explain = o.optString("why")
            states = o.optString("st"); post = o.optString("post"); use = o.optString("use")
            unlocks = o.optString("unl").split(',').mapNotNull { it.toIntOrNull() }
        }
    }
}

class Stats {
    var nights = 0; var avgSleep = 0; var avgOnset = 0; var avgWake = 0; var bedSd = 0
    var regularity = 0; var debt = 0; var jetLag = 0.0; var forecastSleep = 0; var forecastOnset = 0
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
        tmp.renameTo(f)
        cache = sorted.toMutableList()
    }

    @Synchronized
    private fun put(c: Context, n: NightRec) {
        val list = nights(c).filter { it.day != n.day }.toMutableList()
        list.add(n)
        save(c, list)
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
            n.sleepMin = r.totalSleepMin; n.inBedMin = r.timeInBedMin
            n.interruptions = r.interruptions.size; n.wasoMin = r.interruptions.sumOf { it.lengthMin }
            n.efficiency = r.efficiency
            n.confidence = Math.round(r.confidence * 100).toInt().coerceIn(0, 100)
            n.preUse = (maxOf(0, n.onsetIdx - 60) until n.onsetIdx).sumOf { f.interact[it].toDouble() }.toInt()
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
        n.explain = Analytics.explain(s, sc, usual, goal())
        n.anomaly = Analytics.detectAnomalies(hist, s).joinToString(" ") { it.message }
    }

    /** Re-analyses the last three nights (cheap: a few milliseconds each). */
    fun refresh(c: Context) {
        val now = System.currentTimeMillis()
        for (d in 2 downTo 0) {
            try { process(c, now - d * 86_400_000L) } catch (_: Exception) {}
        }
    }

    /** "Yes, that's right": a labelled night, learned with a higher weight. */
    @Synchronized
    fun confirm(c: Context, n: NightRec) {
        if (!n.found) return
        val f = Collector.features(c, n.cal().timeInMillis)
        val mins = minutes(f, minOf(f.n, n.states.length.coerceAtLeast(1)))
        val m = model()
        m.applyCorrection(mins, n.onset, n.wake, 0.15)
        saveModel(m)
        n.confirmed = true; n.done = true
        put(c, n)
    }

    /** The user's own times. Returns false if they do not fit the 18:00-14:00 window. */
    @Synchronized
    fun correct(c: Context, n: NightRec, onsetMin: Int, wakeMin: Int): Boolean {
        val on = ((onsetMin - WINDOW_START_MIN) % 1440 + 1440) % 1440
        val wk = ((wakeMin - WINDOW_START_MIN) % 1440 + 1440) % 1440
        if (on >= WINDOW_LEN || wk > WINDOW_LEN || wk - on < 30) return false
        val f = Collector.features(c, n.cal().timeInMillis)
        val len = maxOf(n.states.length, wk).coerceAtMost(f.n)
        val mins = minutes(f, len)
        val m = model()
        m.applyCorrection(mins, onsetMin, wakeMin, 0.3)
        saveModel(m)
        // rebuild the night from the user's times; minutes of real phone use inside count as awake
        val st = CharArray(len) { i -> if (i in on until wk && f.interact[i] < 0.5f) '1' else '0' }
        var waso = 0; var ints = 0; var i = on
        while (i < wk) {
            if (st[i] == '0') {
                var j = i
                while (j < wk && st[j] == '0') j++
                if (j - i >= 3) { ints++; waso += j - i } else for (k in i until j) st[k] = '1'
                i = j
            } else i++
        }
        n.found = true; n.known = true
        n.onsetIdx = on; n.wakeIdx = wk
        n.inBedMin = wk - on; n.wasoMin = waso; n.interruptions = ints
        n.sleepMin = n.inBedMin - waso
        n.efficiency = if (n.inBedMin > 0) n.sleepMin / n.inBedMin.toDouble() else 0.0
        n.states = String(st)
        n.post = String(CharArray(len) { '9' })
        if (n.use.length < len) n.use = String(CharArray(len) { k -> ('0' + Math.round(f.interact[k] * 9f).coerceIn(0, 9)) })
        n.confidence = 100
        n.corrected = true; n.done = true; n.learned = true
        n.preUse = (maxOf(0, on - 60) until on).sumOf { f.interact[it].toDouble() }.toInt()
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

    fun stats(c: Context, days: Int): Stats {
        val s = Stats()
        val recent = lastDays(c, days).mapNotNull { it.summary() }
        s.nights = recent.size
        if (recent.isEmpty()) return s
        s.avgSleep = recent.map { it.durationMin }.average().toInt()
        s.avgOnset = TimeMath.circularMean(recent.map { it.onsetMin }) ?: 0
        s.avgWake = TimeMath.circularMean(recent.map { it.wakeMin }) ?: 0
        s.bedSd = Analytics.bedtimeSdMin(recent).toInt()
        s.regularity = Analytics.regularityScore(recent) ?: 0
        val all = summaries(c)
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
        // phone use before sleep
        val hi = all.takeLast(30).filter { it.preUse >= 15 }
        val lo = all.takeLast(30).filter { it.preUse < 5 }
        if (hi.size >= 2 && lo.size >= 2) {
            val dSleep = lo.map { it.sleepMin }.average() - hi.map { it.sleepMin }.average()
            val dScore = lo.map { it.score }.average() - hi.map { it.score }.average()
            if (dSleep > 10 || dScore > 3) out += "Phone use before sleep costs you" to
                    "On nights with 15+ minutes of phone use in the hour before sleep, you slept ${dur(dSleep.toInt())} less " +
                    "and scored ${dScore.toInt()} points lower than on calm evenings."
            else out += "Evening phone use" to "Your evening phone use does not seem to change your sleep much. Keep it so."
        }
        // free days vs work days
        val sum = all.takeLast(28).mapNotNull { it.summary() }
        val jl = Analytics.socialJetLagHours(sum)
        if (jl != null) {
            val free = sum.filter { it.isFreeDay }.map { it.durationMin }.average().toInt()
            val work = sum.filter { !it.isFreeDay }.map { it.durationMin }.average().toInt()
            out += (if (jl >= 1.0) "Your free days shift your clock" else "Steady across the week") to
                    String.format(Locale.US, "Social jet lag is %.1f hours. You sleep %s on free days and %s on work days.", jl, dur(free), dur(work)) +
                    if (jl >= 1.0) " Keeping wake time within an hour on free days helps." else ""
        }
        // regularity
        val reg = Analytics.regularityScore(sum.takeLast(14))
        if (reg != null && sum.size >= 5) out += "Regularity: $reg / 100" to
                (if (reg >= 70) "You go to bed at steady times. Regular sleep times are one of the best habits for good sleep."
                else "Your bedtime changes a lot from night to night (about ${Analytics.bedtimeSdMin(sum.takeLast(14)).toInt()} minutes). A fixed bedtime helps your body clock.")
        // interruptions
        val wakes = last7.map { it.interruptions }.average()
        if (wakes >= 1.5) out += "Broken nights" to String.format(Locale.US,
            "You woke and used the phone about %.1f times a night this week. Try keeping the phone out of reach at night.", wakes)
        // unusual nights
        last7.filter { it.anomaly.isNotEmpty() }.takeLast(2).forEach { out += "Unusual: ${it.longDay()}" to it.anomaly }
        val late = Store.int("lateCount", 0)
        if (late > 0) out += "Late-night alerts" to "Yogi Sleep has reminded you $late times about phone use after bedtime."
        return out
    }

    fun morningText(n: NightRec): String =
        "${hhmm(n.onset)} → ${hhmm(n.wake)}. " + n.explain + if (n.anomaly.isNotEmpty()) " " + n.anomaly else ""

    fun weeklyText(c: Context): String {
        val s = stats(c, 7)
        if (s.nights < 3) return ""
        return "Average ${dur(s.avgSleep)} over ${s.nights} nights, usual bedtime ${hhmm(s.avgOnset)}, regularity ${s.regularity}/100" +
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
                "and forward-backward gives the certainty for each minute.\n\n" +
                "Your learned sleep window: $window.\n" +
                String.format(Locale.US, "When you sleep, the phone is touched in %.1f%% of minutes; when awake in the evening, %.0f%%.\n",
                    m.pInteract[1] * 100, m.pInteract[0] * 100) +
                "Nights learned: ${m.nightsLearned}. Nights you confirmed or corrected: $nUser (these count much more).\n\n" +
                "Everything is computed on this phone."
    }

    fun csv(c: Context): String {
        val sb = StringBuilder("date,fell_asleep,woke_up,sleep_minutes,time_in_bed_minutes,awake_minutes,interruptions,score,certainty_percent,free_day,checked_by_you,unusual\n")
        for (n in nights(c)) {
            val d = String.format(Locale.US, "%04d-%02d-%02d", n.day / 10000, (n.day / 100) % 100, n.day % 100)
            if (!n.found) { sb.append("$d,,,,,,,,,${n.freeDay},${n.confirmed || n.corrected},\n"); continue }
            sb.append("$d,${hhmm(n.onset)},${hhmm(n.wake)},${n.sleepMin},${n.inBedMin},${n.wasoMin},${n.interruptions},${n.score},${n.confidence},${n.freeDay},${n.confirmed || n.corrected},\"${n.anomaly.replace("\"", "'")}\"\n")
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
    }
}
