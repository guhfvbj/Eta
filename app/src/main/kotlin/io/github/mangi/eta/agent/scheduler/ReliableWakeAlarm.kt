package io.github.mangi.eta.agent.scheduler

import android.app.AlarmManager
import android.app.PendingIntent

/** 两种调度共用权限竞态下的精确闹钟降级顺序。 */
internal object ReliableWakeAlarm {
    enum class Mode(val wireValue: String) {
        ALARM_CLOCK("alarm_clock"), EXACT("exact"), DEFERRED_EXACT("deferred_exact"), INEXACT("inexact")
    }

    fun schedule(
        manager: AlarmManager, whenMillis: Long, operation: PendingIntent, alarmClock: Boolean,
        allowWhileIdle: Boolean = true,
        showIntent: () -> PendingIntent,
    ): Mode = schedule(
        canExact = runCatching { manager.canScheduleExactAlarms() }.getOrDefault(false),
        alarmClock = alarmClock,
        allowWhileIdle = allowWhileIdle,
        clock = { manager.setAlarmClock(AlarmManager.AlarmClockInfo(whenMillis, showIntent()), operation) },
        exact = {
            if (allowWhileIdle) manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMillis, operation)
            else manager.setExact(AlarmManager.RTC_WAKEUP, whenMillis, operation)
        },
        inexact = {
            if (allowWhileIdle) manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMillis, operation)
            else manager.set(AlarmManager.RTC_WAKEUP, whenMillis, operation)
        },
    )

    internal fun schedule(
        canExact: Boolean, alarmClock: Boolean, clock: () -> Unit, exact: () -> Unit, inexact: () -> Unit,
        allowWhileIdle: Boolean = true,
    ): Mode {
        if (canExact) {
            if (alarmClock && allowWhileIdle) try {
                clock()
                return Mode.ALARM_CLOCK
            } catch (_: SecurityException) {
                // 授权可能在检查后撤销。
            }
            try {
                exact()
                return if (allowWhileIdle) Mode.EXACT else Mode.DEFERRED_EXACT
            } catch (_: SecurityException) {
                // 最终使用仍可登记的唤醒方式。
            }
        }
        inexact()
        return Mode.INEXACT
    }
}
