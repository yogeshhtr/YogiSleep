package com.yogi.sleep.engine

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * On-device sleep inference engine (pure Kotlin, no Android dependencies).
 *
 * Pipeline:
 *   per-minute phone features -> 2-state HMM (0 = awake, 1 = asleep)
 *   -> Viterbi best path + forward-backward posteriors
 *   -> post-processing (main episode, interruptions, naps)
 *   -> PersonalModel learning (circadian prior + emission params)
 *   -> Analytics over many nights.
 */

const val AWAKE = 0
const val ASLEEP = 1
const val MINUTES_PER_DAY = 1440

/** One minute of phone-derived features. */
data class Minute(
    val interact: Float,    // 0..1 fraction of the minute the screen was on / interactive
    val unlock: Boolean,    // an unlock happened during this minute
    val charging: Boolean,  // phone was on the charger
    val still: Float,       // -1 = unknown, else 0..1 fraction of the minute the phone was motionless
    val minuteOfDay: Int    // 0..1439 local time
)

// ---------------------------------------------------------------------------------------------
// Time helpers (all times are minutes of day, 0..1439, and wrap around midnight)
// ---------------------------------------------------------------------------------------------

object TimeMath {
    /** Wraps any minute count into 0..1439. */
    fun wrap(m: Int): Int = ((m % MINUTES_PER_DAY) + MINUTES_PER_DAY) % MINUTES_PER_DAY

    /** True if [m] lies in the circular interval [start, end). */
    fun inWindow(m: Int, start: Int, end: Int): Boolean {
        val mm = wrap(m); val s = wrap(start); val e = wrap(end)
        return if (s <= e) mm in s until e else (mm >= s || mm < e)
    }

    /** Signed circular difference a - b in -720..719 minutes. */
    fun diff(a: Int, b: Int): Int {
        val d = wrap(a - b)
        return if (d >= 720) d - MINUTES_PER_DAY else d
    }

    /** Circular mean of times of day (23:30 and 00:30 -> 00:00). Null when empty. */
    fun circularMean(mins: List<Int>): Int? {
        if (mins.isEmpty()) return null
        var s = 0.0
        var c = 0.0
        for (m in mins) {
            val a = m.toDouble() * 2.0 * PI / MINUTES_PER_DAY
            s += sin(a); c += cos(a)
        }
        if (abs(s) < 1e-9 && abs(c) < 1e-9) return wrap(mins.first())
        val minutes = atan2(s, c) * MINUTES_PER_DAY / (2.0 * PI)
        return wrap(minutes.roundToInt())
    }

    /** Circular standard deviation in minutes (0 when all times are identical). */
    fun circularSd(mins: List<Int>): Double {
        if (mins.size < 2) return 0.0
        var s = 0.0
        var c = 0.0
        for (m in mins) {
            val a = m.toDouble() * 2.0 * PI / MINUTES_PER_DAY
            s += sin(a); c += cos(a)
        }
        val r = (sqrt(s * s + c * c) / mins.size).coerceIn(1e-12, 1.0)
        if (r >= 1.0 - 1e-12) return 0.0
        return sqrt(-2.0 * ln(r)) * MINUTES_PER_DAY / (2.0 * PI)
    }

    /** "23:05" style label. */
    fun format(m: Int): String {
        val w = wrap(m)
        val h = w / 60
        val mm = w % 60
        return (if (h < 10) "0$h" else "$h") + ":" + (if (mm < 10) "0$mm" else "$mm")
    }

    /** "7 h 10 min" style label. */
    fun formatDuration(minutes: Int): String {
        val m = max(0, minutes)
        return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
    }
}

// ---------------------------------------------------------------------------------------------
// Circadian prior: P(asleep) for each of 96 15-minute slots of the day, learned online.
// ---------------------------------------------------------------------------------------------

class CircadianPrior(values: DoubleArray? = null) {
    val slots: DoubleArray = values?.copyOf() ?: defaultSlots()

    init {
        require(slots.size == SLOTS) { "CircadianPrior needs $SLOTS slots" }
        for (i in slots.indices) slots[i] = slots[i].coerceIn(MIN_Q, MAX_Q)
    }

    /** Prior probability of being asleep at this minute of day. */
    fun at(minuteOfDay: Int): Double = slots[TimeMath.wrap(minuteOfDay) / SLOT_MIN]

    /**
     * Exponential moving average towards the observed asleep fraction of each slot.
     * [asleep] holds P(asleep) (or 0/1 labels) for the minutes listed in [minuteOfDay].
     */
    fun learn(minuteOfDay: IntArray, asleep: DoubleArray, weight: Double) {
        val w = weight.coerceIn(0.0, 1.0)
        val sum = DoubleArray(SLOTS)
        val count = IntArray(SLOTS)
        val n = min(minuteOfDay.size, asleep.size)
        for (t in 0 until n) {
            val k = TimeMath.wrap(minuteOfDay[t]) / SLOT_MIN
            sum[k] += asleep[t].coerceIn(0.0, 1.0)
            count[k]++
        }
        for (k in 0 until SLOTS) {
            if (count[k] < 5) continue // too little data for this slot tonight
            val target = sum[k] / count[k]
            slots[k] = (slots[k] + w * (target - slots[k])).coerceIn(MIN_Q, MAX_Q)
        }
    }

    /** Learn from an analysed night using its per-minute posteriors. */
    fun learn(result: NightResult, weight: Double) = learn(result.minuteOfDay, result.posterior, weight)

    fun copy(): CircadianPrior = CircadianPrior(slots)

    companion object {
        const val SLOTS = 96
        const val SLOT_MIN = 15
        const val MIN_Q = 0.02
        const val MAX_Q = 0.98

        /** Population default: smooth bump, ~0.5 at 23:00 and 07:00, >0.7 from 23:30 to 06:30. */
        fun defaultSlots(): DoubleArray = DoubleArray(SLOTS) { k ->
            val t = k * SLOT_MIN + SLOT_MIN / 2.0
            val d = (t - 900.0 + MINUTES_PER_DAY) % MINUTES_PER_DAY // minutes since 15:00
            val bump = sigmoid((d - 480.0) / 25.0) * sigmoid((960.0 - d) / 25.0)
            0.03 + 0.92 * bump
        }

        private fun sigmoid(x: Double): Double = 1.0 / (1.0 + exp(-x))
    }
}

// ---------------------------------------------------------------------------------------------
// Personal model: prior + emission probabilities, learnable and serialisable.
// ---------------------------------------------------------------------------------------------

class PersonalModel(
    val prior: CircadianPrior = CircadianPrior(),
    // Index 0 = awake, 1 = asleep.
    val pInteract: DoubleArray = doubleArrayOf(0.15, 0.003),
    val pUnlock: DoubleArray = doubleArrayOf(0.04, 0.002),
    val pCharging: DoubleArray = doubleArrayOf(0.30, 0.60),
    val pStill: DoubleArray = doubleArrayOf(0.50, 0.90),
    var nightsLearned: Int = 0
) {
    init { clampParams() }

    /**
     * Log-likelihood of one minute under a state: product of soft-Bernoulli terms
     * (x*ln p + (1-x)*ln(1-p)). Unknown stillness is skipped. The sum is tempered because
     * neighbouring minutes are strongly correlated and would otherwise be over-counted.
     */
    fun emissionLog(m: Minute, state: Int): Double {
        var ll = soft(m.interact.toDouble(), pInteract[state]) +
            bern(m.unlock, pUnlock[state]) +
            bern(m.charging, pCharging[state])
        if (m.still >= 0f) ll += soft(m.still.toDouble(), pStill[state])
        return TEMPER * ll
    }

    /** Unsupervised Baum-Welch-like update from an analysed night (expected counts). */
    fun learnFromNight(minutes: List<Minute>, result: NightResult, rate: Double = 0.05, priorWeight: Double = 0.1) {
        if (minutes.isEmpty() || minutes.size != result.posterior.size) return
        updateEmissions(minutes, result.posterior, rate)
        prior.learn(result, priorWeight)
        nightsLearned++
    }

    /**
     * Supervised update from a user correction ("I slept 23:10 to 06:40"): builds hard labels
     * for the night's minutes and learns with a higher weight than nightly self-learning.
     */
    fun applyCorrection(minutes: List<Minute>, onsetMinuteOfDay: Int, wakeMinuteOfDay: Int, rate: Double = 0.3) {
        if (minutes.isEmpty()) return
        val labels = DoubleArray(minutes.size) { t ->
            if (TimeMath.inWindow(minutes[t].minuteOfDay, onsetMinuteOfDay, wakeMinuteOfDay)) 1.0 else 0.0
        }
        updateEmissions(minutes, labels, rate)
        prior.learn(IntArray(minutes.size) { minutes[it].minuteOfDay }, labels, rate)
        nightsLearned++
    }

    /** Supervised update from several sleep parts the user entered (minute-of-day pairs, end exclusive). */
    fun applySegments(minutes: List<Minute>, parts: List<Pair<Int, Int>>, rate: Double = 0.3) {
        if (minutes.isEmpty() || parts.isEmpty()) return
        val labels = DoubleArray(minutes.size) { t ->
            if (parts.any { TimeMath.inWindow(minutes[t].minuteOfDay, it.first, it.second) }) 1.0 else 0.0
        }
        updateEmissions(minutes, labels, rate)
        prior.learn(IntArray(minutes.size) { minutes[it].minuteOfDay }, labels, rate)
        nightsLearned++
    }

    private fun updateEmissions(minutes: List<Minute>, pAsleep: DoubleArray, rate: Double) {
        val r = rate.coerceIn(0.0, 1.0)
        for (s in 0..1) {
            var w = 0.0; var sI = 0.0; var sU = 0.0; var sC = 0.0; var wS = 0.0; var sS = 0.0
            for (t in minutes.indices) {
                val g = if (s == ASLEEP) pAsleep[t] else 1.0 - pAsleep[t]
                val m = minutes[t]
                w += g
                sI += g * m.interact.toDouble().coerceIn(0.0, 1.0)
                if (m.unlock) sU += g
                if (m.charging) sC += g
                if (m.still >= 0f) { wS += g; sS += g * m.still.toDouble().coerceIn(0.0, 1.0) }
            }
            if (w >= MIN_EVIDENCE) {
                pInteract[s] += r * (sI / w - pInteract[s])
                pUnlock[s] += r * (sU / w - pUnlock[s])
                pCharging[s] += r * (sC / w - pCharging[s])
            }
            if (wS >= MIN_EVIDENCE) pStill[s] += r * (sS / wS - pStill[s])
        }
        clampParams()
    }

    /** Keeps parameters in sane ranges so one odd night can't break the model. */
    private fun clampParams() {
        pInteract[AWAKE] = pInteract[AWAKE].coerceIn(0.05, 0.40)
        pInteract[ASLEEP] = pInteract[ASLEEP].coerceIn(0.0005, 0.05)
        pUnlock[AWAKE] = pUnlock[AWAKE].coerceIn(0.01, 0.30)
        pUnlock[ASLEEP] = pUnlock[ASLEEP].coerceIn(0.0005, 0.02)
        for (s in 0..1) {
            pCharging[s] = pCharging[s].coerceIn(0.05, 0.95)
            pStill[s] = pStill[s].coerceIn(0.05, 0.98)
        }
    }

    fun copy(): PersonalModel = PersonalModel(
        prior.copy(), pInteract.copyOf(), pUnlock.copyOf(), pCharging.copyOf(), pStill.copyOf(), nightsLearned
    )

    /** Compact text form for SharedPreferences: "YS1;<96 prior>;<8 emission>;<nights>". */
    fun serialize(): String {
        val em = doubleArrayOf(
            pInteract[0], pInteract[1], pUnlock[0], pUnlock[1],
            pCharging[0], pCharging[1], pStill[0], pStill[1]
        )
        return "YS1;" + prior.slots.joinToString(",") + ";" + em.joinToString(",") + ";" + nightsLearned
    }

    companion object {
        const val TEMPER = 0.5
        private const val MIN_EVIDENCE = 30.0

        /** Parses [serialize] output; returns a default model if the text is missing or corrupt. */
        fun deserialize(text: String?): PersonalModel {
            if (text.isNullOrBlank()) return PersonalModel()
            return try {
                val parts = text.split(";")
                require(parts.size == 4 && parts[0] == "YS1")
                val pr = parts[1].split(",").map { it.trim().toDouble() }
                val em = parts[2].split(",").map { it.trim().toDouble() }
                require(pr.size == CircadianPrior.SLOTS && em.size == 8)
                require((pr + em).all { it.isFinite() && it > 0.0 && it < 1.0 })
                PersonalModel(
                    CircadianPrior(pr.toDoubleArray()),
                    doubleArrayOf(em[0], em[1]), doubleArrayOf(em[2], em[3]),
                    doubleArrayOf(em[4], em[5]), doubleArrayOf(em[6], em[7]),
                    parts[3].trim().toInt()
                )
            } catch (e: Exception) {
                PersonalModel()
            }
        }

        private fun soft(x: Double, p: Double): Double {
            val xx = x.coerceIn(0.0, 1.0)
            return xx * ln(p) + (1.0 - xx) * ln(1.0 - p)
        }

        private fun bern(b: Boolean, p: Double): Double = if (b) ln(p) else ln(1.0 - p)
    }
}

// ---------------------------------------------------------------------------------------------
// Results
// ---------------------------------------------------------------------------------------------

data class Interruption(val startIndex: Int, val startMinuteOfDay: Int, val lengthMin: Int)

data class Nap(val startIndex: Int, val startMinuteOfDay: Int, val lengthMin: Int)

/** One continuous part of the night's sleep, [startIndex, endIndex). Short awakenings stay inside a part. */
data class Segment(val startIndex: Int, val endIndex: Int, val startMinuteOfDay: Int, val endMinuteOfDay: Int, val sleepMin: Int) {
    val lengthMin: Int get() = endIndex - startIndex
}

class NightResult(
    val minuteOfDay: IntArray,       // minute of day of each input index
    val states: IntArray,            // Viterbi path, 0 awake / 1 asleep
    val posterior: DoubleArray,      // P(asleep) per minute from forward-backward
    val found: Boolean,              // false = no main sleep (no block >= 90 min)
    val onsetIndex: Int,             // -1 when not found
    val wakeIndex: Int,              // exclusive end index, -1 when not found
    val onsetMinuteOfDay: Int,       // -1 when not found
    val wakeMinuteOfDay: Int,        // -1 when not found
    val interruptions: List<Interruption>,
    val totalSleepMin: Int,          // asleep minutes inside the main episode
    val timeInBedMin: Int,           // onset..wake span
    val efficiency: Double,          // totalSleep / span, 0..1
    val confidence: Double,          // mean posterior of the decided state inside the episode
    val naps: List<Nap>,
    val segments: List<Segment> = emptyList()  // sleep parts of the night (2+ when sleep was split)
) {
    /** Converts to a compact record for [Analytics]. Null if no main sleep was found. */
    fun toSummary(epochDay: Long, isFreeDay: Boolean): NightSummary? =
        if (!found) null else NightSummary(
            epochDay, onsetMinuteOfDay, wakeMinuteOfDay, totalSleepMin, interruptions.size, isFreeDay, efficiency
        )
}

// ---------------------------------------------------------------------------------------------
// HMM inference
// ---------------------------------------------------------------------------------------------

class SleepEngine(val model: PersonalModel = PersonalModel()) {

    /** Runs inference on a night window (typically 18:00 -> 14:00, 1200 minutes). */
    fun analyze(minutes: List<Minute>): NightResult {
        val n = minutes.size
        val mod = IntArray(n) { TimeMath.wrap(minutes[it].minuteOfDay) }
        if (n == 0) return emptyResult(mod, IntArray(0), DoubleArray(0))

        val q = DoubleArray(n) { model.prior.at(mod[it]) }
        val logE = Array(n) { t -> doubleArrayOf(model.emissionLog(minutes[t], AWAKE), model.emissionLog(minutes[t], ASLEEP)) }
        val path = viterbi(logE, q)
        val post = forwardBackward(logE, q)
        return postProcess(mod, path, post)
    }

    /**
     * Time-of-day transition matrix [a00, a01, a10, a11]: with probability LAMBDA the state is
     * re-drawn from the circadian prior q, otherwise it persists. So falling asleep is cheap
     * when q is high, and staying asleep is costly when q is low (and vice versa for waking).
     */
    private fun transition(q: Double): DoubleArray = doubleArrayOf(
        1.0 - LAMBDA * q, LAMBDA * q,
        LAMBDA * (1.0 - q), 1.0 - LAMBDA * (1.0 - q)
    )

    /** Log-space Viterbi: most likely state sequence. */
    private fun viterbi(logE: Array<DoubleArray>, q: DoubleArray): IntArray {
        val n = logE.size
        val back = Array(n) { IntArray(2) }
        var v0 = ln(1.0 - q[0]) + logE[0][AWAKE]
        var v1 = ln(q[0]) + logE[0][ASLEEP]
        for (t in 1 until n) {
            val a = transition(q[t])
            val stay0 = v0 + ln(a[0]); val wake0 = v1 + ln(a[2])
            val fall1 = v0 + ln(a[1]); val stay1 = v1 + ln(a[3])
            val n0 = if (stay0 >= wake0) { back[t][AWAKE] = AWAKE; stay0 } else { back[t][AWAKE] = ASLEEP; wake0 }
            val n1 = if (stay1 >= fall1) { back[t][ASLEEP] = ASLEEP; stay1 } else { back[t][ASLEEP] = AWAKE; fall1 }
            v0 = n0 + logE[t][AWAKE]
            v1 = n1 + logE[t][ASLEEP]
        }
        val path = IntArray(n)
        path[n - 1] = if (v1 > v0) ASLEEP else AWAKE
        for (t in n - 1 downTo 1) path[t - 1] = back[t][path[t]]
        return path
    }

    /** Scaled forward-backward: per-minute posterior P(asleep). */
    private fun forwardBackward(logE: Array<DoubleArray>, q: DoubleArray): DoubleArray {
        val n = logE.size
        // Emissions rescaled per minute (only ratios matter) to avoid underflow.
        val e = Array(n) { t ->
            val mx = max(logE[t][0], logE[t][1])
            doubleArrayOf(exp(logE[t][0] - mx), exp(logE[t][1] - mx))
        }
        val alpha = Array(n) { DoubleArray(2) }
        alpha[0][0] = (1.0 - q[0]) * e[0][0]
        alpha[0][1] = q[0] * e[0][1]
        normalize(alpha[0])
        for (t in 1 until n) {
            val a = transition(q[t])
            alpha[t][0] = (alpha[t - 1][0] * a[0] + alpha[t - 1][1] * a[2]) * e[t][0]
            alpha[t][1] = (alpha[t - 1][0] * a[1] + alpha[t - 1][1] * a[3]) * e[t][1]
            normalize(alpha[t])
        }
        val beta = Array(n) { DoubleArray(2) }
        beta[n - 1][0] = 1.0
        beta[n - 1][1] = 1.0
        for (t in n - 2 downTo 0) {
            val a = transition(q[t + 1])
            val b0 = e[t + 1][0] * beta[t + 1][0]
            val b1 = e[t + 1][1] * beta[t + 1][1]
            beta[t][0] = a[0] * b0 + a[1] * b1
            beta[t][1] = a[2] * b0 + a[3] * b1
            normalize(beta[t])
        }
        return DoubleArray(n) { t ->
            val p0 = alpha[t][0] * beta[t][0]
            val p1 = alpha[t][1] * beta[t][1]
            val s = p0 + p1
            if (s > 0.0 && s.isFinite()) (p1 / s).coerceIn(0.0, 1.0) else 0.5
        }
    }

    private fun normalize(v: DoubleArray) {
        val s = v[0] + v[1]
        if (s > 0.0 && s.isFinite()) { v[0] /= s; v[1] /= s } else { v[0] = 0.5; v[1] = 0.5 }
    }

    /** Builds episode, interruptions, naps and confidence from the decoded path. */
    private fun postProcess(mod: IntArray, path: IntArray, post: DoubleArray): NightResult {
        val n = path.size
        val sleepRuns = runs(path, ASLEEP, 0, n)
        // 1. Sleep parts: asleep runs joined across short awakenings (< SEGMENT_GAP_MIN).
        val parts = ArrayList<IntArray>()
        for (r in sleepRuns) {
            val last = parts.lastOrNull()
            if (last != null && r[0] - last[1] < SEGMENT_GAP_MIN) last[1] = r[1] else parts.add(intArrayOf(r[0], r[1]))
        }
        val real = parts.filter { it[1] - it[0] >= MIN_SEGMENT_MIN }
        // 2. A night = parts chained across awake gaps up to MAX_SPLIT_GAP_MIN (e.g. 1 h on the phone at 1 am).
        val chains = ArrayList<MutableList<IntArray>>()
        for (p in real) {
            val last = chains.lastOrNull()
            if (last != null && p[0] - last.last()[1] <= MAX_SPLIT_GAP_MIN) last.add(p) else chains.add(mutableListOf(p))
        }
        fun asleepIn(a: Int, b: Int): Int { var k = 0; for (t in a until b) if (path[t] == ASLEEP) k++; return k }
        val main = chains.maxByOrNull { ch -> ch.sumOf { asleepIn(it[0], it[1]) } }
        val naps = ArrayList<Nap>()
        if (main == null || main.sumOf { asleepIn(it[0], it[1]) } < MIN_MAIN_SLEEP_MIN) {
            collectNaps(sleepRuns, mod, -1, -1, naps)
            return emptyResult(mod, path, post, naps)
        }
        val start = main.first()[0]
        val end = main.last()[1]
        val segments = main.map { Segment(it[0], it[1], mod[it[0]], TimeMath.wrap(mod[it[1] - 1] + 1), asleepIn(it[0], it[1])) }
        val interruptions = runs(path, AWAKE, start, end)
            .filter { it[1] - it[0] >= MIN_INTERRUPTION_MIN }
            .map { Interruption(it[0], mod[it[0]], it[1] - it[0]) }
        var asleep = 0
        var conf = 0.0
        for (t in start until end) {
            if (path[t] == ASLEEP) asleep++
            conf += if (path[t] == ASLEEP) post[t] else 1.0 - post[t]
        }
        val span = end - start
        collectNaps(sleepRuns, mod, start, end, naps)
        return NightResult(
            mod, path, post, true, start, end, mod[start], TimeMath.wrap(mod[end - 1] + 1),
            interruptions, asleep, span, asleep.toDouble() / span, conf / span, naps, segments
        )
    }

    /** Daytime asleep runs of 20-90 min outside the main episode. */
    private fun collectNaps(sleepRuns: List<IntArray>, mod: IntArray, epStart: Int, epEnd: Int, out: MutableList<Nap>) {
        for (r in sleepRuns) {
            val len = r[1] - r[0]
            val outside = epStart < 0 || r[1] <= epStart || r[0] >= epEnd
            if (outside && len in NAP_MIN_MIN..MIN_MAIN_SLEEP_MIN && TimeMath.inWindow(mod[r[0]], 9 * 60, 21 * 60)) {
                out.add(Nap(r[0], mod[r[0]], len))
            }
        }
    }

    /** Runs of [value] in path[from, to) as [start, endExclusive]. */
    private fun runs(path: IntArray, value: Int, from: Int, to: Int): List<IntArray> {
        val out = ArrayList<IntArray>()
        var i = from
        while (i < to) {
            if (path[i] == value) {
                var j = i
                while (j < to && path[j] == value) j++
                out.add(intArrayOf(i, j))
                i = j
            } else {
                i++
            }
        }
        return out
    }

    private fun emptyResult(mod: IntArray, path: IntArray, post: DoubleArray, naps: List<Nap> = emptyList()) =
        NightResult(mod, path, post, false, -1, -1, -1, -1, emptyList(), 0, 0, 0.0, 0.0, naps)

    companion object {
        const val LAMBDA = 0.3
        const val SEGMENT_GAP_MIN = 30       // awake shorter than this = brief awakening inside a sleep part
        const val MIN_SEGMENT_MIN = 30       // shorter asleep blocks are not counted as their own part
        const val MAX_SPLIT_GAP_MIN = 240    // awake up to 4 h between parts still belongs to the same night
        const val MIN_MAIN_SLEEP_MIN = 90
        const val MIN_INTERRUPTION_MIN = 3
        const val NAP_MIN_MIN = 20

        /** Standard window: 18:00 today -> 14:00 tomorrow. */
        const val WINDOW_START_MIN = 18 * 60
        const val WINDOW_LENGTH_MIN = 1200
    }
}

// ---------------------------------------------------------------------------------------------
// Analytics over many nights
// ---------------------------------------------------------------------------------------------

/** One analysed night, as stored by the app. Times are minutes of day. */
data class NightSummary(
    val epochDay: Long,        // date the night started (LocalDate.toEpochDay())
    val onsetMin: Int,
    val wakeMin: Int,
    val durationMin: Int,      // actual sleep minutes (excludes interruptions)
    val interruptions: Int,
    val isFreeDay: Boolean,    // next day is a weekend / holiday
    val efficiency: Double = 0.9
) {
    /** Middle of the onset..wake span, minute of day. */
    val midpointMin: Int get() = TimeMath.wrap(onsetMin + TimeMath.wrap(wakeMin - onsetMin) / 2)
}

data class SleepScore(
    val total: Int,               // 0..100
    val durationPoints: Double,   // of 40
    val efficiencyPoints: Double, // of 25
    val interruptionPoints: Double, // of 15
    val timingPoints: Double      // of 20
)

data class Anomaly(val metric: String, val z: Double, val message: String)

data class Forecast(val durationMin: Double, val onsetMin: Int)

object Analytics {
    const val DEFAULT_GOAL_MIN = 480

    private fun sorted(nights: List<NightSummary>) = nights.sortedBy { it.epochDay }

    fun averageDurationMin(nights: List<NightSummary>): Double? =
        if (nights.isEmpty()) null else nights.map { it.durationMin }.average()

    /** Circular SD of bedtimes in minutes. */
    fun bedtimeSdMin(nights: List<NightSummary>): Double = TimeMath.circularSd(nights.map { it.onsetMin })

    /** 0..100: 100 = same bed and wake time every night. Null with fewer than 3 nights. */
    fun regularityScore(nights: List<NightSummary>): Int? {
        if (nights.size < 3) return null
        val sd = (TimeMath.circularSd(nights.map { it.onsetMin }) + TimeMath.circularSd(nights.map { it.wakeMin })) / 2.0
        return (100.0 * exp(-sd / 60.0)).roundToInt().coerceIn(0, 100)
    }

    /**
     * Accumulated sleep debt (minutes) over the last [days] nights vs [goalMin].
     * Extra sleep repays debt, but at most [maxRecoveryPerNight] minutes per night.
     */
    fun sleepDebtMin(
        nights: List<NightSummary>, goalMin: Int = DEFAULT_GOAL_MIN, days: Int = 14, maxRecoveryPerNight: Int = 120
    ): Int {
        var debt = 0
        for (n in sorted(nights).takeLast(days)) {
            val delta = goalMin - n.durationMin
            debt = if (delta >= 0) debt + delta else max(0, debt - min(-delta, maxRecoveryPerNight))
        }
        return debt
    }

    /** Roenneberg social jet lag in hours: |mid-sleep free days - mid-sleep work days|. */
    fun socialJetLagHours(nights: List<NightSummary>): Double? {
        val free = TimeMath.circularMean(nights.filter { it.isFreeDay }.map { it.midpointMin }) ?: return null
        val work = TimeMath.circularMean(nights.filter { !it.isFreeDay }.map { it.midpointMin }) ?: return null
        return abs(TimeMath.diff(free, work)) / 60.0
    }

    /** Score for one night. [usualOnsetMin] = learned bedtime (null skips the timing check). */
    fun nightScore(night: NightSummary, usualOnsetMin: Int?, goalMin: Int = DEFAULT_GOAL_MIN): SleepScore {
        val dev = if (night.durationMin < goalMin) goalMin - night.durationMin else max(0, night.durationMin - goalMin - 60)
        val dur = (40.0 * (1.0 - dev / 240.0)).coerceIn(0.0, 40.0)
        val eff = (25.0 * (night.efficiency - 0.70) / 0.25).coerceIn(0.0, 25.0)
        val intr = (15.0 * (1.0 - night.interruptions / 4.0)).coerceIn(0.0, 15.0)
        val timing = if (usualOnsetMin == null) 20.0 else {
            val off = max(0, abs(TimeMath.diff(night.onsetMin, usualOnsetMin)) - 30)
            (20.0 * (1.0 - off / 120.0)).coerceIn(0.0, 20.0)
        }
        val total = (dur + eff + intr + timing).roundToInt().coerceIn(0, 100)
        return SleepScore(total, dur, eff, intr, timing)
    }

    /** 2-4 short plain sentences explaining a night's score (written for elders). */
    fun explain(night: NightSummary, score: SleepScore, usualOnsetMin: Int?, goalMin: Int = DEFAULT_GOAL_MIN): String {
        val s = ArrayList<String>()
        val slept = TimeMath.formatDuration(night.durationMin)
        val goal = TimeMath.formatDuration(goalMin)
        s += when {
            night.durationMin >= goalMin - 30 -> "You slept $slept, which meets your goal of $goal."
            night.durationMin >= goalMin - 90 -> "You slept $slept, a little less than your goal of $goal."
            else -> "You slept $slept, which is well short of your goal of $goal."
        }
        s += when (night.interruptions) {
            0 -> "Your sleep was not broken."
            1 -> "You woke up once in the night."
            else -> "You woke up ${night.interruptions} times in the night."
        }
        if (usualOnsetMin != null) {
            val d = TimeMath.diff(night.onsetMin, usualOnsetMin)
            s += when {
                d > 45 -> "You went to bed ${TimeMath.formatDuration(d)} later than usual."
                d < -45 -> "You went to bed ${TimeMath.formatDuration(-d)} earlier than usual."
                else -> "You went to bed close to your usual time."
            }
        }
        s += when {
            score.total >= 80 -> "Overall, this was a good night."
            score.total >= 60 -> "Overall, this was a fair night."
            else -> "Overall, try to rest a bit more tonight."
        }
        return s.take(4).joinToString(" ")
    }

    /**
     * Robust z-scores (median / MAD) of [night] against [history] for duration, bedtime and
     * interruptions. Returns metrics with |z| > [threshold]. Needs at least 5 history nights.
     */
    fun detectAnomalies(history: List<NightSummary>, night: NightSummary, threshold: Double = 3.0): List<Anomaly> {
        if (history.size < 5) return emptyList()
        val out = ArrayList<Anomaly>()

        val durs = history.map { it.durationMin.toDouble() }
        val zDur = robustZ(night.durationMin.toDouble(), durs, 20.0)
        if (abs(zDur) > threshold) {
            val usual = TimeMath.formatDuration(median(durs).roundToInt())
            val word = if (zDur < 0) "much shorter" else "much longer"
            out += Anomaly("duration", zDur, "Sleep was $word than usual (${TimeMath.formatDuration(night.durationMin)} vs about $usual).")
        }

        val center = TimeMath.circularMean(history.map { it.onsetMin }) ?: night.onsetMin
        val onsets = history.map { TimeMath.diff(it.onsetMin, center).toDouble() }
        val zOn = robustZ(TimeMath.diff(night.onsetMin, center).toDouble(), onsets, 15.0)
        if (abs(zOn) > threshold) {
            val word = if (zOn > 0) "much later" else "much earlier"
            out += Anomaly("onset", zOn, "Bedtime ${TimeMath.format(night.onsetMin)} was $word than usual (about ${TimeMath.format(center)}).")
        }

        val ints = history.map { it.interruptions.toDouble() }
        val zInt = robustZ(night.interruptions.toDouble(), ints, 0.75)
        if (zInt > threshold) {
            out += Anomaly("interruptions", zInt, "You woke up ${night.interruptions} times, more than usual.")
        }
        return out
    }

    /** Next night's predicted duration and onset (Holt's linear smoothing over last [days]). */
    fun forecast(nights: List<NightSummary>, days: Int = 14, alpha: Double = 0.5, beta: Double = 0.3): Forecast? {
        val recent = sorted(nights).takeLast(days)
        if (recent.size < 3) return null
        val dur = holt(recent.map { it.durationMin.toDouble() }, alpha, beta)
        val center = TimeMath.circularMean(recent.map { it.onsetMin }) ?: return null
        val on = holt(recent.map { TimeMath.diff(it.onsetMin, center).toDouble() }, alpha, beta)
        return Forecast(max(0.0, dur), TimeMath.wrap(center + on.roundToInt()))
    }

    /** Learned bedtime = circular mean of the last [n] onsets (for wind-down reminders). */
    fun learnedBedtime(nights: List<NightSummary>, n: Int = 14): Int? =
        TimeMath.circularMean(sorted(nights).takeLast(n).map { it.onsetMin })

    /** Wind-down reminder time: learned bedtime minus [leadMin]. */
    fun windDownTime(nights: List<NightSummary>, leadMin: Int = 30): Int? =
        learnedBedtime(nights)?.let { TimeMath.wrap(it - leadMin) }

    /**
     * Smart alarm helper: the latest end of a ~90-min sleep cycle inside
     * [targetWakeMin - windowMin, targetWakeMin]; falls back to the target time.
     */
    fun smartWakeTime(
        targetWakeMin: Int, windowMin: Int, expectedOnsetMin: Int, cycleMin: Int = 90, latencyMin: Int = 15
    ): Int {
        val earliest = TimeMath.wrap(targetWakeMin - windowMin)
        val start = expectedOnsetMin + latencyMin
        var best = -1
        var bestOffset = -1
        for (k in 1..12) {
            val t = TimeMath.wrap(start + k * cycleMin)
            val off = TimeMath.wrap(t - earliest)
            if (off <= windowMin && off > bestOffset) { best = t; bestOffset = off }
        }
        return if (best >= 0) best else TimeMath.wrap(targetWakeMin)
    }

    /**
     * Sleep Regularity Index (Phillips et al. 2017): the chance of being in the same state
     * (asleep/awake) at the same clock minute on consecutive days, scaled to -100..100.
     * [days] are per-minute states (0/1) of consecutive nights on the same clock window; null = missing.
     * Returns null when fewer than 2 consecutive pairs with data exist.
     */
    fun sleepRegularityIndex(days: List<IntArray?>): Int? {
        var same = 0L
        var total = 0L
        var pairs = 0
        for (d in 0 until days.size - 1) {
            val a = days[d] ?: continue
            val b = days[d + 1] ?: continue
            val n = min(a.size, b.size)
            if (n == 0) continue
            pairs++
            for (t in 0 until n) { total++; if (a[t] == b[t]) same++ }
        }
        if (pairs < 2 || total == 0L) return null
        return (200.0 * same / total - 100.0).roundToInt().coerceIn(-100, 100)
    }

    /**
     * Chronotype after the Munich ChronoType Questionnaire (Roenneberg 2004): mid-sleep on free
     * days, corrected for sleep debt built up on work days. Minute of day, or null without
     * both free and work nights.
     */
    fun chronotypeMsfSc(nights: List<NightSummary>): Int? {
        val free = nights.filter { it.isFreeDay }
        val work = nights.filter { !it.isFreeDay }
        if (free.isEmpty() || work.isEmpty()) return null
        val msf = TimeMath.circularMean(free.map { it.midpointMin }) ?: return null
        val sdf = free.map { it.durationMin }.average()
        val sdw = work.map { it.durationMin }.average()
        val week = (5.0 * sdw + 2.0 * sdf) / 7.0
        val corr = if (sdf > sdw) (sdf - week) / 2.0 else 0.0
        return TimeMath.wrap(msf - corr.roundToInt())
    }

    /** Plain label for a corrected mid-sleep time. */
    fun chronotypeLabel(msfScMin: Int): String {
        val h = TimeMath.diff(msfScMin, 0) / 60.0   // hours after midnight (negative = before)
        return when {
            h < 2.5 -> "early bird"
            h < 3.5 -> "slightly early"
            h <= 4.5 -> "in between"
            h <= 5.5 -> "slightly late"
            else -> "night owl"
        }
    }

    /** Pearson correlation of two equal-length series; null if too short or flat. */
    fun correlation(x: List<Double>, y: List<Double>): Double? {
        val n = min(x.size, y.size)
        if (n < 4) return null
        val mx = x.take(n).average(); val my = y.take(n).average()
        var sxy = 0.0; var sxx = 0.0; var syy = 0.0
        for (i in 0 until n) {
            val dx = x[i] - mx; val dy = y[i] - my
            sxy += dx * dy; sxx += dx * dx; syy += dy * dy
        }
        if (sxx <= 1e-9 || syy <= 1e-9) return null
        return sxy / sqrt(sxx * syy)
    }

    /** Least-squares slope of y against x (y units per x unit); null if x is flat. */
    fun slope(x: List<Double>, y: List<Double>): Double? {
        val n = min(x.size, y.size)
        if (n < 3) return null
        val mx = x.take(n).average(); val my = y.take(n).average()
        var sxy = 0.0; var sxx = 0.0
        for (i in 0 until n) { sxy += (x[i] - mx) * (y[i] - my); sxx += (x[i] - mx) * (x[i] - mx) }
        return if (sxx <= 1e-9) null else sxy / sxx
    }

    // --- helpers ---

    private fun holt(xs: List<Double>, alpha: Double, beta: Double): Double {
        if (xs.size == 1) return xs[0]
        var level = xs[0]
        var trend = xs[1] - xs[0]
        for (i in 1 until xs.size) {
            val prev = level
            level = alpha * xs[i] + (1.0 - alpha) * (level + trend)
            trend = beta * (level - prev) + (1.0 - beta) * trend
        }
        return level + trend
    }

    fun median(xs: List<Double>): Double {
        if (xs.isEmpty()) return 0.0
        val s = xs.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }

    private fun robustZ(x: Double, values: List<Double>, floor: Double): Double {
        val med = median(values)
        val mad = median(values.map { abs(it - med) }) * 1.4826
        return (x - med) / max(mad, floor)
    }
}

// ---------------------------------------------------------------------------------------------
// Daytime naps. The phone alone cannot tell a nap from a phone left on a table, so this only
// SUGGESTS naps (the user confirms): an idle phone for 30-180 min in the daytime with motion
// samples showing it lay completely still, or on charge and still.
// ---------------------------------------------------------------------------------------------

object NapFinder {
    /** Possible naps in [minutes] between [fromMin] and [toMin] (minute of day). */
    fun find(
        minutes: List<Minute>, fromMin: Int = 11 * 60, toMin: Int = 20 * 60,
        minLen: Int = 30, maxLen: Int = 180
    ): List<Nap> {
        val out = ArrayList<Nap>()
        var i = 0
        val n = minutes.size
        // idle = not used, not unlocked, and not measured as moving (unknown motion is allowed inside a run)
        fun idle(m: Minute) = m.interact < 0.05f && !m.unlock && !(m.still >= 0f && m.still < 0.5f) &&
            TimeMath.inWindow(m.minuteOfDay, fromMin, toMin)
        while (i < n) {
            if (!idle(minutes[i])) { i++; continue }
            var j = i
            while (j < n && idle(minutes[j])) j++
            val len = j - i
            if (len in minLen..maxLen) {
                var known = 0; var still = 0; var moving = 0
                for (t in i until j) {
                    val s = minutes[t].still
                    if (s >= 0f) { known++; if (s >= 0.8f) still++; if (s < 0.5f) moving++ }
                }
                if (known >= 5 && moving == 0 && still >= known * 0.9) out.add(Nap(i, minutes[i].minuteOfDay, len))
            }
            i = j
        }
        return out
    }
}
