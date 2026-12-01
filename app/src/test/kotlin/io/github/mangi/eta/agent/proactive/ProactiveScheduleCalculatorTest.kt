package io.github.mangi.eta.agent.proactive

import io.github.mangi.eta.data.model.ProactiveRunStatus
import io.github.mangi.eta.data.model.ProactiveGoalStatus
import io.github.mangi.eta.data.db.ProactiveGoalEntity
import io.github.mangi.eta.data.model.ProactiveSettings
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProactiveScheduleCalculatorTest {
    private val settings = ProactiveSettings()
    private val zone = ZoneOffset.UTC
    private fun at(value: String) = Instant.parse(value).toEpochMilli()

    @Test
    fun quietHoursSpanMidnightAndUseExclusiveEnd() {
        assertTrue(ProactiveScheduleCalculator.isQuiet(at("2026-12-01T23:00:00Z"), settings, zone))
        assertTrue(ProactiveScheduleCalculator.isQuiet(at("2026-12-02T07:29:59Z"), settings, zone))
        assertFalse(ProactiveScheduleCalculator.isQuiet(at("2026-12-02T07:30:00Z"), settings, zone))
        assertFalse(ProactiveScheduleCalculator.isQuiet(at("2026-12-02T02:00:00Z"), settings.copy(quietHoursEnabled = false), zone))
        assertEquals(at("2026-12-02T07:30:00Z"),
            ProactiveScheduleCalculator.deferQuiet(at("2026-12-01T23:10:00Z"), settings, zone))
        val daytime = settings.copy(quietStartHour = 12, quietEndHour = 13, quietEndMinute = 0)
        assertTrue(ProactiveScheduleCalculator.isQuiet(at("2026-12-02T12:15:00Z"), daytime, zone))
        assertFalse(ProactiveScheduleCalculator.isQuiet(at("2026-12-02T13:00:00Z"), daytime, zone))
    }

    @Test
    fun automaticAlarmsAndRunBudgetsStopDuringQuietHours() {
        val night = at("2026-12-02T01:00:00Z")
        val quietEnd = at("2026-12-02T07:30:00Z")
        for (due in listOf(night - 60_000L, night, night + 3 * 60 * 60_000L)) {
            for (capacity in listOf(true, false)) {
                assertEquals(quietEnd, ProactiveScheduleCalculator.nextAlarmTime(night, due, capacity, settings, zone))
            }
        }
        assertEquals(0L, ProactiveScheduleCalculator.awakeBudget(night, 360_000L, settings, zone))
        assertEquals(30_000L, ProactiveScheduleCalculator.awakeBudget(at("2026-12-01T22:59:30Z"), 360_000L, settings, zone))
    }

    @Test
    fun morningWavePrecedesLongIntervalCatchesRebootAndRunsOnlyOncePerDate() {
        val evening = at("2026-12-01T22:30:00Z")
        val morning = at("2026-12-02T07:30:00Z")
        val longInterval = settings.copy(heartbeatIntervalMinutes = 720)
        assertEquals(at("2026-12-02T10:30:00Z"),
            ProactiveScheduleCalculator.nextHeartbeat(evening, evening, longInterval, zone))
        for (now in listOf(evening, at("2026-12-02T02:00:00Z"), at("2026-12-02T07:32:00Z"))) {
            val wave = checkNotNull(ProactiveScheduleCalculator.morningFirstWave(now, null, longInterval, zone))
            assertEquals(morning, wave.at)
            assertEquals("2026-12-02", wave.date.toString())
        }
        val nextMorning = at("2026-12-03T07:30:00Z")
        assertEquals(nextMorning, ProactiveScheduleCalculator.morningFirstWave(
            morning, "2026-12-02", longInterval, zone)?.at)
        assertEquals(nextMorning, ProactiveScheduleCalculator.morningFirstWave(
            morning + ProactiveScheduleCalculator.MORNING_GRACE_MS + 1, null, longInterval, zone)?.at)
        assertEquals(at("2026-12-02T19:30:00Z"),
            ProactiveScheduleCalculator.nextHeartbeat(morning, morning, longInterval, zone))
        assertNull(ProactiveScheduleCalculator.morningFirstWave(morning, null,
            longInterval.copy(quietHoursEnabled = false), zone))
        assertNull(ProactiveScheduleCalculator.morningFirstWave(morning, null,
            longInterval.copy(heartbeatIntervalMinutes = 0), zone))
    }

    @Test
    fun earlierFlexibleAlarmCannotReplaceThePreciseMorningAlarm() {
        val morning = ProactiveAlarmScheduler.Alarm(at("2026-12-02T07:30:00Z"), timeCritical = true)
        val evening = ProactiveAlarmScheduler.Alarm(at("2026-12-01T22:30:00Z"), timeCritical = false)
        val afterMorning = ProactiveAlarmScheduler.Alarm(at("2026-12-02T09:00:00Z"), timeCritical = false)
        val both = ProactiveAlarmScheduler.planAlarms(listOf(morning, evening, afterMorning))
        assertEquals(morning, both.precise)
        assertEquals(evening, both.flexible)
        val one = ProactiveAlarmScheduler.planAlarms(listOf(morning, morning.copy(timeCritical = false), afterMorning))
        assertEquals(morning, one.precise)
        assertNull(one.flexible)
    }

    @Test
    fun computesFeedCalendarTimeAndGoalInterval() {
        val now = at("2026-12-01T18:00:00Z")
        assertEquals(at("2026-12-02T08:00:00Z"), ProactiveScheduleCalculator.nextFeed(now, settings, zone))
        assertEquals(at("2026-12-02T07:30:00Z"),
            ProactiveScheduleCalculator.nextFeed(now, settings.copy(feedHour = 1), zone))
        assertNull(ProactiveScheduleCalculator.nextFeed(now, settings.copy(feedEnabled = false), zone))
        val goal = ProactiveGoalEntity("g", "Goal", createdAt = now, updatedAt = now)
        assertEquals(at("2026-12-02T09:00:00Z"), ProactiveScheduleCalculator.nextGoalCheck(now, goal, settings, zone))
        assertEquals(at("2026-12-01T21:00:00Z"), ProactiveScheduleCalculator.nextGoalCheck(now,
            goal.copy(checkEveryHours = 4, lastCheckedAt = at("2026-12-01T17:00:00Z")), settings, zone))
        assertEquals(at("2026-12-02T07:30:00Z"),
            ProactiveScheduleCalculator.nextGoalCheck(now, goal.copy(checkEveryHours = 6), settings, zone))
        assertNull(ProactiveScheduleCalculator.nextGoalCheck(now, goal.copy(status = "paused"), settings, zone))
        assertNull(ProactiveScheduleCalculator.nextGoalCheck(now, goal, settings.copy(enabled = false), zone))
    }

    @Test
    fun attentionRemainsScheduledAndFailedDailyChecksRetryInFifteenMinutes() {
        val now = at("2026-12-02T09:00:00Z")
        val goal = ProactiveGoalEntity("g", "Goal", status = ProactiveGoalStatus.ATTENTION, createdAt = now, updatedAt = now)
        for (result in listOf(ProactiveRunStatus.FAILED, ProactiveRunStatus.TIMEOUT)) {
            assertEquals(at("2026-12-02T09:15:00Z"), ProactiveScheduleCalculator.afterGoalRun(now, goal, settings, result, zone))
        }
        assertEquals(at("2026-12-03T09:00:00Z"),
            ProactiveScheduleCalculator.afterGoalRun(now, goal, settings, ProactiveRunStatus.QUIET, zone))
        assertNull(ProactiveScheduleCalculator.afterGoalRun(now, goal.copy(status = "paused"), settings, ProactiveRunStatus.FAILED, zone))
    }

    @Test
    fun pendingAlarmSurvivesFullCapacityAndMovesForwardWhenASlotFrees() {
        val now = at("2026-12-01T18:00:00Z")
        val due = now - 1_000L
        assertEquals(now + 60_000L, ProactiveScheduleCalculator.nextAlarmTime(now, due, false, settings, zone))
        assertEquals(now + 1_000L, ProactiveScheduleCalculator.nextAlarmTime(now, due, true, settings, zone))
        val future = now + 3_600_000L
        assertEquals(future, ProactiveScheduleCalculator.nextAlarmTime(now, future, false, settings, zone))
        assertNull(ProactiveScheduleCalculator.nextAlarmTime(now, null, false, settings, zone))

        val beforeQuiet = at("2026-12-01T22:59:30Z")
        assertEquals(at("2026-12-02T07:30:00Z"),
            ProactiveScheduleCalculator.nextAlarmTime(beforeQuiet, beforeQuiet, false, settings, zone))
    }

    @Test
    fun heartbeatUsesLastRunClampsIntervalAndDefersAcrossQuietHours() {
        val now = at("2026-12-01T18:00:00Z")
        assertEquals(now + 30 * 60_000L, ProactiveScheduleCalculator.nextHeartbeat(now, null, settings, zone))
        assertEquals(now + 20 * 60_000L, ProactiveScheduleCalculator.nextHeartbeat(now, now - 10 * 60_000L, settings, zone))
        assertEquals(now + 5 * 60_000L, ProactiveScheduleCalculator.nextHeartbeat(now, null,
            settings.copy(heartbeatIntervalMinutes = 1), zone))
        assertEquals(now + 24 * 60 * 60_000L, ProactiveScheduleCalculator.nextHeartbeat(now, null,
            settings.copy(heartbeatIntervalMinutes = 2000), zone))
        val evening = at("2026-12-01T22:45:00Z")
        assertEquals(at("2026-12-02T07:30:00Z"), ProactiveScheduleCalculator.nextHeartbeat(evening, null, settings, zone))
        assertNull(ProactiveScheduleCalculator.nextHeartbeat(now, null, settings.copy(heartbeatIntervalMinutes = 0), zone))
        assertNull(ProactiveScheduleCalculator.nextHeartbeat(now, null, settings.copy(heartbeatEnabled = false), zone))
        assertNull(ProactiveScheduleCalculator.nextHeartbeat(now, null, settings.copy(enabled = false), zone))
    }

    @Test
    fun dailyClockSurvivesGapAndQuietEndUsesCorrectOverlapOffset() {
        val ny = ZoneId.of("America/New_York")
        assertEquals(at("2026-03-08T07:30:00Z"), ProactiveScheduleCalculator.nextFeed(at("2026-03-08T05:00:00Z"),
            settings.copy(quietHoursEnabled = false, feedHour = 2, feedMinute = 30), ny))
        val overlap = settings.copy(quietStartHour = 1, quietEndHour = 1, quietEndMinute = 50)
        assertEquals(at("2026-11-01T06:50:00Z"),
            ProactiveScheduleCalculator.deferQuiet(at("2026-11-01T06:40:00Z"), overlap, ny))
    }
}
