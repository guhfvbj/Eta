package io.github.mangi.eta.agent.proactive

import android.app.Notification
import android.app.NotificationManager
import io.github.mangi.eta.data.db.ProactiveRunEntity
import io.github.mangi.eta.data.model.ProactiveSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ProactiveCadenceAndEventWakeTest {
    private val now = LocalDateTime.of(2026, 12, 1, 12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val enabled = ProactiveSettings(patrolNotificationsEnabled = true, notificationWakeEnabled = true, quietHoursEnabled = false)

    @Test
    fun dedupNormalizesCaseWhitespaceAndPunctuationAndLetsUserReopenTopic() {
        val prior = ProactiveRunEntity("prior", "heartbeat", "heartbeat", "Heartbeat", status = "delivered",
            summary = "Meeting moved to Ｒoom 3.", startedAt = now - 5_000L, finishedAt = now - 1_000L)
        fun duplicate(lastHuman: Long = 0L, attention: Boolean = false, manual: Boolean = false,
                      startedAt: Long = now, text: String = "**meeting moved to room 3!**") =
            ProactiveCadence.isDuplicate(text, listOf(prior), startedAt, lastHuman, attention, manual)
        assertTrue(duplicate())
        assertFalse(duplicate(lastHuman = now))
        assertFalse(duplicate(attention = true))
        assertFalse(duplicate(manual = true))
        assertFalse(duplicate(startedAt = now + ProactiveCadence.DEDUP_WINDOW_MS))
        assertFalse(duplicate(text = "Meeting moved to room 8."))
    }

    @Test
    fun recentHumanMessageOnlyDefersAutomaticWake() {
        val last = now - 30_000L
        assertEquals(last + ProactiveCadence.CHAT_COOLDOWN_MS, ProactiveCadence.chatCooldownUntil(now, last))
        assertNull(ProactiveCadence.chatCooldownUntil(now, last, manual = true))
        assertNull(ProactiveCadence.chatCooldownUntil(last + ProactiveCadence.CHAT_COOLDOWN_MS, last))
    }

    @Test
    fun filtersSelfOngoingSummaryProgressMediaSilentStaleAndOtp() {
        val signal = ProactiveEventWakeBridge.Signal("mail", now, 0, Notification.CATEGORY_EMAIL,
            NotificationManager.IMPORTANCE_HIGH, ambient = false, media = false, titleAndText = "Your appointment moved")
        assertTrue(ProactiveEventWakeBridge.highSignal(signal, "eta", now))
        val filtered = listOf(signal.copy(packageName = "eta"),
            signal.copy(flags = Notification.FLAG_ONGOING_EVENT), signal.copy(flags = Notification.FLAG_GROUP_SUMMARY),
            signal.copy(category = Notification.CATEGORY_PROGRESS), signal.copy(media = true), signal.copy(ambient = true),
            signal.copy(importance = NotificationManager.IMPORTANCE_LOW), signal.copy(silent = true),
            signal.copy(titleAndText = "Verification code: 123456"), signal.copy(titleAndText = "验证码：123456"),
            signal.copy(postedAt = now - ProactiveEventWakeBridge.NOTIFICATION_MAX_AGE_MS - 1))
        filtered.forEach { assertFalse(it.toString(), ProactiveEventWakeBridge.highSignal(it, "eta", now)) }
    }

    @Test
    fun batchesOnceAndHonorsCooldownQuietHoursBusyAndOptIn() {
        val first = now + ProactiveEventWakeBridge.DEBOUNCE_MS
        assertEquals(first, ProactiveEventWakeBridge.queuedAt(now, 0, 0, enabled, false))
        assertNull(ProactiveEventWakeBridge.queuedAt(now + 1_000, first, 0, enabled, false))
        assertNull(ProactiveEventWakeBridge.queuedAt(now, 0, now - 30_000, enabled, false))
        assertNull(ProactiveEventWakeBridge.queuedAt(now, 0, 0, enabled, true))
        assertNull(ProactiveEventWakeBridge.queuedAt(now, 0, 0, enabled.copy(notificationWakeEnabled = false), false))
        assertNull(ProactiveEventWakeBridge.queuedAt(now, 0, 0, enabled.copy(patrolNotificationsEnabled = false), false))
        assertNull(ProactiveEventWakeBridge.queuedAt(now, 0, 0,
            enabled.copy(quietHoursEnabled = true, quietStartHour = 11, quietEndHour = 13), false))
        assertEquals(first, ProactiveEventWakeBridge.queuedAt(now, 0, now - ProactiveEventWakeBridge.WAKE_COOLDOWN_MS,
            enabled, false))
    }
}
