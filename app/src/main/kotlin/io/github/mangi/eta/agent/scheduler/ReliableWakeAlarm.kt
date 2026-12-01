package io.github.mangi.eta.agent.scheduler

import android.app.AlarmManager
import android.app.PendingIntent

/** 两种调度共用权限竞态下的精确闹钟降级顺序。 */
internal object ReliableWakeAlarm {
    enum class Mode(val wireValue: String) { ALARM_CLOCK("alarm_clock"), EXACT("exact"), INEXACT("inexact") }

    fun schedule(
        manager: AlarmManager, whenMillis: Long, operation: PendingIntent, alarmClock: Boolean,
        showIntent: () -> PendingIntent,
    ): Mode = schedule(
        canExact = runCatching { manager.canScheduleExactAlarms() }.getOrDefault(false),
        alarmClock = alarmClock,
        clock = { manager.setAlarmClock(AlarmManager.AlarmClockInfo(whenMillis, showIntent()), operation) },
        exact = { manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMillis, operation) },
        inexact = { manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMillis, operation) },
    )

    internal fun schedule(
        canExact: Boolean, alarmClock: Boolean, clock: () -> Unit, exact: () -> Unit, inexact: () -> Unit,
    ): Mode {
        if (canExact) {
            if (alarmClock) try {
                clock()
                return Mode.ALARM_CLOCK
            } catch (_: SecurityException) {
                // 授权可能在检查后撤销。
            }
            try {
                exact()
                return Mode.EXACT
            } catch (_: SecurityException) {
                // 最终使用仍可登记的唤醒方式。
            }
        }
        inexact()
        return Mode.INEXACT
    }
}
