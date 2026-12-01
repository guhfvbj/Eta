package io.github.mangi.eta.agent.proactive

import android.content.Context
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ProactivePatrolCheckpointTest {
    @Test
    fun localQuietAdvancesCoverageWithoutMovingTheFullCheckFallback() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("patrol_checkpoint_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val date = LocalDate.parse("2026-12-02")
        val full = ProactivePatrolSnapshot.Delta(100L, 200L, null, date, HeartbeatWakeSource.MORNING_FIRST_WAVE)
        ProactivePatrolSnapshot.recordCompletion(prefs, full, 220L, fullPatrol = true)

        val next = ProactivePatrolSnapshot.Delta(200L, 300L, 220L, date, HeartbeatWakeSource.PERIODIC)
        assertTrue(next.shouldSkip(true, ProactivePatrolSnapshot.checkpoint(prefs, 300L)))
        ProactivePatrolSnapshot.recordCompletion(prefs, next, 301L, fullPatrol = false)

        val restored = ProactivePatrolSnapshot.checkpoint(
            context.getSharedPreferences("patrol_checkpoint_test", Context.MODE_PRIVATE), 320L)
        assertEquals(301L, restored.completedAt)
        assertEquals(300L, restored.coveredThrough)
        assertEquals(220L, restored.fullPatrolAt)
        assertEquals(next.settledFingerprint, restored.baseline)
        assertEquals(next.signalFingerprint, prefs.getString("heartbeat_precheck_fingerprint", null))

        ProactivePatrolSnapshot.recordCompletion(prefs, next.copy(through = 340L, complete = false), 350L, fullPatrol = true)
        val partial = ProactivePatrolSnapshot.checkpoint(prefs, 360L)
        assertEquals(350L, partial.completedAt)
        assertEquals(300L, partial.coveredThrough)
        assertEquals(350L, partial.fullPatrolAt)
    }
}
