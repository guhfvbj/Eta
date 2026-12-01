package io.github.mangi.eta.agent.scheduler

import org.junit.Assert.assertEquals
import org.junit.Test

class ReliableWakeAlarmTest {
    @Test
    fun alarmClockPrefersExactAndFallsBackWhenPermissionChanges() {
        fun schedule(canExact: Boolean, precise: Boolean, clockDenied: Boolean = false, exactDenied: Boolean = false):
            Pair<ReliableWakeAlarm.Mode, List<String>> {
            val calls = mutableListOf<String>()
            val mode = ReliableWakeAlarm.schedule(canExact, precise, clock = {
                calls += "clock"
                if (clockDenied) throw SecurityException()
            }, exact = {
                calls += "exact"
                if (exactDenied) throw SecurityException()
            }, inexact = { calls += "inexact" })
            return mode to calls
        }
        assertEquals(ReliableWakeAlarm.Mode.ALARM_CLOCK to listOf("clock"), schedule(true, true))
        assertEquals(ReliableWakeAlarm.Mode.EXACT to listOf("exact"), schedule(true, false))
        assertEquals(ReliableWakeAlarm.Mode.INEXACT to listOf("inexact"), schedule(false, true))
        assertEquals(ReliableWakeAlarm.Mode.EXACT to listOf("clock", "exact"), schedule(true, true, clockDenied = true))
        assertEquals(ReliableWakeAlarm.Mode.INEXACT to listOf("clock", "exact", "inexact"),
            schedule(true, true, clockDenied = true, exactDenied = true))
    }
}
