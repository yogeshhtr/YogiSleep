package com.yogi.sleep.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class EngineTest {

    // ---- synthetic data -------------------------------------------------------------------

    private fun inWin(m: Int, a: Int, b: Int) = TimeMath.inWindow(m, a, b)

    /**
     * 1200-minute window 18:00 -> 14:00. Asleep between [onset, wake): phone idle and charging.
     * Awake: each minute used with probability [use]. [sessions] = (startMinuteOfDay, length)
     * phone sessions during the night. [quietFrom]: phone untouched from then until onset.
     */
    private fun night(
        seed: Int,
        onset: Int = 23 * 60,
        wake: Int = 7 * 60,
        use: Double = 0.25,
        sessions: List<Pair<Int, Int>> = emptyList(),
        quietFrom: Int? = null,
        allAwake: Boolean = false,
        chargeAsleep: Boolean = true
    ): List<Minute> {
        val rnd = Random(seed)
        val out = ArrayList<Minute>()
        for (i in 0 until SleepEngine.WINDOW_LENGTH_MIN) {
            val mod = TimeMath.wrap(SleepEngine.WINDOW_START_MIN + i)
            val asleep = !allAwake && inWin(mod, onset, wake)
            val session = sessions.firstOrNull { inWin(mod, it.first, it.first + it.second) }
            val quiet = !allAwake && quietFrom != null && inWin(mod, quietFrom, onset)
            val m = when {
                session != null -> Minute(
                    (0.5 + 0.5 * rnd.nextDouble()).toFloat(),
                    mod == session.first || rnd.nextDouble() < 0.1, false, -1f, mod
                )
                asleep -> Minute(if (rnd.nextDouble() < 0.003) 0.05f else 0f, false, chargeAsleep, -1f, mod)
                quiet -> Minute(0f, false, false, -1f, mod)
                rnd.nextDouble() < use -> Minute(
                    (0.2 + 0.8 * rnd.nextDouble()).toFloat(), rnd.nextDouble() < 0.2, false, -1f, mod
                )
                else -> Minute(0f, false, false, -1f, mod)
            }
            out.add(m)
        }
        return out
    }

    private fun assertNear(expected: Int, actual: Int, tol: Int, what: String) {
        val d = TimeMath.diff(actual, expected)
        assertTrue("$what: expected ${TimeMath.format(expected)} got ${TimeMath.format(actual)}", abs(d) <= tol)
    }

    private fun summary(day: Long, onset: Int, wake: Int, dur: Int, ints: Int = 0, free: Boolean = false, eff: Double = 0.93) =
        NightSummary(day, onset, wake, dur, ints, free, eff)

    // ---- HMM inference --------------------------------------------------------------------

    @Test
    fun normalNightOnsetAndWakeDetected() {
        for (seed in 1..5) {
            val r = SleepEngine().analyze(night(seed))
            assertTrue("main sleep found (seed $seed)", r.found)
            assertNear(23 * 60, r.onsetMinuteOfDay, 20, "onset")
            assertNear(7 * 60, r.wakeMinuteOfDay, 20, "wake")
            assertEquals(0, r.interruptions.size)
            assertTrue(r.totalSleepMin in 440..520)
            assertTrue(r.efficiency in 0.9..1.0)
        }
    }

    @Test
    fun phoneSessionAt3amIsOneInterruption() {
        val r = SleepEngine().analyze(night(7, sessions = listOf(3 * 60 to 15)))
        assertTrue(r.found)
        assertEquals(1, r.interruptions.size)
        val i = r.interruptions[0]
        assertNear(3 * 60, i.startMinuteOfDay, 5, "interruption start")
        assertTrue("length ${i.lengthMin}", i.lengthMin in 10..25)
        // Still one main episode spanning the whole night.
        assertNear(23 * 60, r.onsetMinuteOfDay, 20, "onset")
        assertNear(7 * 60, r.wakeMinuteOfDay, 20, "wake")
    }

    @Test
    fun splitNightWithAnHourOnThePhoneAt1amGivesTwoSleepParts() {
        for (seed in 1..5) {
            // asleep 22:30, awake on the phone 01:00-02:00, asleep again until 06:30
            val r = SleepEngine().analyze(night(seed, onset = 22 * 60 + 30, wake = 6 * 60 + 30, sessions = listOf(60 to 60)))
            assertTrue("found (seed $seed)", r.found)
            assertEquals("two sleep parts (seed $seed)", 2, r.segments.size)
            val (a, b) = r.segments
            assertNear(22 * 60 + 30, a.startMinuteOfDay, 20, "part 1 start")
            assertNear(60, a.endMinuteOfDay, 5, "part 1 end")
            assertNear(2 * 60, b.startMinuteOfDay, 5, "part 2 start")
            assertNear(6 * 60 + 30, b.endMinuteOfDay, 20, "part 2 end")
            // the night spans both parts, but the hour on the phone is not counted as sleep
            assertEquals(a.startMinuteOfDay, r.onsetMinuteOfDay)
            assertEquals(b.endMinuteOfDay, r.wakeMinuteOfDay)
            assertTrue("total ${r.totalSleepMin}", r.totalSleepMin in 380..460)
            assertTrue("time in bed ${r.timeInBedMin}", r.timeInBedMin >= r.totalSleepMin + 55)
            assertTrue("long awakening reported", r.interruptions.any { it.lengthMin in 55..70 && abs(TimeMath.diff(it.startMinuteOfDay, 60)) <= 5 })
            assertEquals(a.sleepMin + b.sleepMin, r.totalSleepMin)
        }
    }

    @Test
    fun shortFiveMinuteCheckStaysOnePart() {
        for (seed in 1..5) {
            val r = SleepEngine().analyze(night(seed, sessions = listOf(2 * 60 to 5)))
            assertTrue(r.found)
            assertEquals("one part (seed $seed)", 1, r.segments.size)
            assertTrue("interruptions ${r.interruptions.size}", r.interruptions.size <= 1)
            assertNear(23 * 60, r.onsetMinuteOfDay, 20, "onset")
            assertNear(7 * 60, r.wakeMinuteOfDay, 20, "wake")
        }
    }

    @Test
    fun fifteenMinuteSessionIsAnAwakeningNotASplit() {
        val r = SleepEngine().analyze(night(7, sessions = listOf(3 * 60 to 15)))
        assertEquals(1, r.segments.size)
        assertEquals(r.totalSleepMin, r.segments[0].sleepMin)
    }

    /** A day 11:00-20:00: phone used now and then, moving when idle, except an optional still nap. */
    private fun day(seed: Int, nap: Pair<Int, Int>?, napStill: Float = 0.95f): List<Minute> {
        val rnd = Random(seed)
        return (0 until 9 * 60).map { i ->
            val mod = 11 * 60 + i
            when {
                nap != null && inWin(mod, nap.first, nap.second) -> Minute(0f, false, false, napStill, mod)
                i % 20 < 4 -> Minute(0.8f, i % 20 == 0, false, -1f, mod)            // short use every 20 min
                else -> Minute(0f, false, false, (0.1 + 0.3 * rnd.nextDouble()).toFloat(), mod) // carried around
            }
        }
    }

    @Test
    fun stillIdleAfternoonIsSuggestedAsNap() {
        val naps = NapFinder.find(day(1, 14 * 60 to 15 * 60))
        assertEquals(1, naps.size)
        assertNear(14 * 60, naps[0].startMinuteOfDay, 2, "nap start")
        assertTrue("len ${naps[0].lengthMin}", naps[0].lengthMin in 58..62)
    }

    @Test
    fun noNapWithoutStillnessEvidence() {
        assertTrue(NapFinder.find(day(2, null)).isEmpty())
        assertTrue("unknown motion is not a nap", NapFinder.find(day(3, 14 * 60 to 15 * 60, napStill = -1f)).isEmpty())
        assertTrue("moving phone is not a nap", NapFinder.find(day(4, 14 * 60 to 15 * 60, napStill = 0.3f)).isEmpty())
    }

    @Test
    fun correctionWithTwoPartsLowersPriorInTheGap() {
        val model = PersonalModel()
        val at0130 = model.prior.at(90)
        val at0400 = model.prior.at(4 * 60)
        model.applySegments(night(5), listOf((22 * 60 + 30) to 60, (2 * 60) to (6 * 60 + 30)))
        assertTrue("01:30 prior should fall", model.prior.at(90) < at0130 - 0.2)
        assertTrue("04:00 prior stays high", model.prior.at(4 * 60) >= at0400 - 0.05)
    }

    @Test
    fun sleepRegularityIndex() {
        val a = IntArray(1200) { if (it in 300..780) 1 else 0 }
        assertEquals(100, Analytics.sleepRegularityIndex(listOf(a, a.copyOf(), a.copyOf())))
        val shifted = IntArray(1200) { if (it in 420..900) 1 else 0 }   // 2 h later
        val sri = Analytics.sleepRegularityIndex(listOf(a, shifted, a, shifted))!!
        assertTrue("sri $sri", sri in 50..90)
        assertEquals(null, Analytics.sleepRegularityIndex(listOf(a, null, a)))
    }

    @Test
    fun chronotypeFromFreeDays() {
        val nights = (0L until 5L).map { summary(it, 23 * 60, 6 * 60, 420) } +
            (5L until 7L).map { summary(it, 0, 9 * 60, 540, free = true) }   // free-day mid-sleep 04:30
        val msf = Analytics.chronotypeMsfSc(nights)!!
        // corrected for oversleep on free days: 04:30 - (540 - 454)/2 = about 03:47
        assertNear(3 * 60 + 47, msf, 3, "MSFsc")
        assertEquals("in between", Analytics.chronotypeLabel(msf))
        assertEquals("night owl", Analytics.chronotypeLabel(7 * 60))
        assertEquals(null, Analytics.chronotypeMsfSc(nights.filter { !it.isFreeDay }))
        assertEquals(1.0, Analytics.correlation(listOf(1.0, 2.0, 3.0, 4.0), listOf(2.0, 4.0, 6.0, 8.0))!!, 1e-9)
        assertEquals(2.0, Analytics.slope(listOf(1.0, 2.0, 3.0), listOf(1.0, 3.0, 5.0))!!, 1e-9)
    }

    @Test
    fun allAwakeDayUseHasNoMainSleep() {
        for (seed in 1..3) {
            val r = SleepEngine().analyze(night(seed, use = 0.3, allAwake = true))
            assertFalse("seed $seed", r.found)
            assertEquals(-1, r.onsetMinuteOfDay)
        }
    }

    @Test
    fun untouchedPhoneFrom8pmKeepsOnsetNearUsual() {
        // Phone left alone from 20:00 and never charged: only the circadian prior can place onset.
        val r = SleepEngine().analyze(night(11, quietFrom = 20 * 60, chargeAsleep = false))
        assertTrue(r.found)
        assertNear(23 * 60, r.onsetMinuteOfDay, 60, "onset")
        assertNear(7 * 60, r.wakeMinuteOfDay, 60, "wake")
    }

    @Test
    fun posteriorsAreProbabilities() {
        val r = SleepEngine().analyze(night(3))
        assertEquals(SleepEngine.WINDOW_LENGTH_MIN, r.posterior.size)
        assertTrue(r.posterior.all { it in 0.0..1.0 && !it.isNaN() })
        assertTrue("03:00 asleep", r.posterior[540] > 0.9)   // index 540 = 03:00
        assertTrue("20:00 awake", r.posterior[120] < 0.2)    // index 120 = 20:00
        assertTrue("confidence ${r.confidence}", r.confidence in 0.8..1.0)
    }

    @Test
    fun emptyInputIsHandled() {
        val r = SleepEngine().analyze(emptyList())
        assertFalse(r.found)
        assertEquals(0, r.posterior.size)
    }

    // ---- personal learning ----------------------------------------------------------------

    @Test
    fun correctionShiftsPrior() {
        val model = PersonalModel()
        val at0800 = model.prior.at(8 * 60)
        val at2300 = model.prior.at(23 * 60)
        model.applyCorrection(night(5), onsetMinuteOfDay = 60, wakeMinuteOfDay = 9 * 60)
        assertTrue("08:00 prior should rise", model.prior.at(8 * 60) > at0800 + 0.2)
        assertTrue("23:00 prior should fall", model.prior.at(23 * 60) < at2300 - 0.1)
        assertEquals(1, model.nightsLearned)
    }

    @Test
    fun serializationRoundTrip() {
        val model = PersonalModel()
        val minutes = night(9)
        val engine = SleepEngine(model)
        model.learnFromNight(minutes, engine.analyze(minutes))
        model.applyCorrection(minutes, 23 * 60 + 10, 6 * 60 + 40)
        val text = model.serialize()
        val back = PersonalModel.deserialize(text)
        assertEquals(text, back.serialize())
        for (k in 0 until CircadianPrior.SLOTS) assertEquals(model.prior.slots[k], back.prior.slots[k], 1e-12)
        assertEquals(model.pInteract[0], back.pInteract[0], 1e-12)
        assertEquals(2, back.nightsLearned)
        // Corrupt text falls back to defaults.
        val def = PersonalModel.deserialize("not a model")
        assertEquals(CircadianPrior.defaultSlots()[10], def.prior.slots[10], 1e-12)
        assertEquals(0, PersonalModel.deserialize(null).nightsLearned)
    }

    // ---- analytics ------------------------------------------------------------------------

    @Test
    fun circularMeanAcrossMidnight() {
        assertEquals(0, TimeMath.circularMean(listOf(23 * 60 + 30, 30)))
        assertEquals(23 * 60 + 45, TimeMath.circularMean(listOf(23 * 60 + 30, 0)))
        val sd = TimeMath.circularSd(listOf(23 * 60 + 30, 30))
        assertTrue("sd $sd", sd in 25.0..35.0)
        assertEquals(-60, TimeMath.diff(23 * 60, 0))
    }

    @Test
    fun socialJetLag() {
        val nights = ArrayList<NightSummary>()
        for (d in 0L until 5L) nights += summary(d, 23 * 60, 7 * 60, 480)          // mid 03:00
        for (d in 5L until 7L) nights += summary(d, 60, 10 * 60, 540, free = true) // mid 05:30
        val sjl = Analytics.socialJetLagHours(nights)
        assertNotNull(sjl)
        assertEquals(2.5, sjl!!, 0.05)
    }

    @Test
    fun sleepDebtWithCappedRecovery() {
        val short = (0L until 14L).map { summary(it, 23 * 60, 6 * 60, 420) }
        assertEquals(14 * 60, Analytics.sleepDebtMin(short))
        val mixed = (0L until 7L).map { summary(it, 0, 6 * 60, 360) } +
            (7L until 10L).map { summary(it, 22 * 60, 9 * 60, 660) }
        // 7 x 120 = 840 debt, then 3 nights repay at most 120 each.
        assertEquals(840 - 360, Analytics.sleepDebtMin(mixed))
    }

    @Test
    fun shortNightIsFlaggedAsAnomaly() {
        val rnd = Random(42)
        val history = (0L until 12L).map {
            summary(it, TimeMath.wrap(23 * 60 + rnd.nextInt(-15, 16)), 7 * 60, 420 + rnd.nextInt(0, 61), rnd.nextInt(0, 2))
        }
        val bad = summary(12, 23 * 60, 2 * 60, 180)
        val flagged = Analytics.detectAnomalies(history, bad)
        assertTrue(flagged.any { it.metric == "duration" && it.z < -3.0 })
        assertTrue(flagged.first { it.metric == "duration" }.message.isNotEmpty())
        val ok = summary(12, 23 * 60, 7 * 60, 450)
        assertTrue(Analytics.detectAnomalies(history, ok).none { it.metric == "duration" })
    }

    @Test
    fun scoreAndExplanation() {
        val good = summary(1, 23 * 60, 7 * 60, 480, 0, eff = 0.96)
        val gs = Analytics.nightScore(good, 23 * 60)
        assertTrue("good ${gs.total}", gs.total >= 90)
        val bad = summary(2, 1 * 60, 5 * 60 + 30, 240, 3, eff = 0.75)
        val bs = Analytics.nightScore(bad, 23 * 60)
        assertTrue("bad ${bs.total}", bs.total < 50)
        val text = Analytics.explain(bad, bs, 23 * 60)
        val sentences = text.count { it == '.' }
        assertTrue(text, sentences in 2..4)
        assertTrue(text.contains("later than usual"))
    }

    @Test
    fun forecastBedtimeAndSmartWake() {
        val nights = (0L until 10L).map { summary(it, 23 * 60, 7 * 60, 400 + 5 * it.toInt()) }
        val f = Analytics.forecast(nights)
        assertNotNull(f)
        assertEquals(450.0, f!!.durationMin, 1.0)
        assertNear(23 * 60, f.onsetMin, 2, "forecast onset")
        assertEquals(23 * 60, Analytics.learnedBedtime(nights))
        assertEquals(22 * 60 + 30, Analytics.windDownTime(nights))
        // Onset 23:00 + 15 min latency + 5 cycles of 90 min = 06:45, inside 06:30-07:00.
        assertEquals(6 * 60 + 45, Analytics.smartWakeTime(7 * 60, 30, 23 * 60))
        assertEquals(TimeMath.circularMean(listOf(23 * 60)), 23 * 60)
        assertTrue(Analytics.regularityScore(nights)!! >= 99)
    }
}
