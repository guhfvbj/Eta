package io.github.mangi.eta.agent.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import io.github.mangi.eta.ui.MainActivity

/**
 * 单一主闹钟调度器。
 *
 * 始终只向系统 [AlarmManager] 注册最近一个即将到期的任务时间点，避免多任务抢占
 * Doze 配额（实测 Android 17 `allow_while_idle_quota=72/h`）。进程被杀或重启后，
 * 由闹钟冷启动或系统广播重新同步。
 */
internal object ScheduledTaskAlarmScheduler {
    const val ACTION_ALARM_FIRE = "io.github.mangi.eta.action.SCHEDULED_TASK_ALARM"
    private const val REQUEST_CODE = 20401
    /** 系统 AlarmManager 的最小提前量，确保刚过期的待执行点也能立即触发。 */
    private const val MIN_FUTURITY_MS = 5_000L

    suspend fun syncNextAlarm(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val appContext = context.applicationContext
        val alarmManager = appContext.getSystemService(AlarmManager::class.java) ?: return
        val nextTask = ScheduledTaskRepository.nextEnabledTask(appContext)
        val pendingIntent = buildAlarmPendingIntent(appContext)

        if (nextTask == null || nextTask.nextRunAt == null) {
            runCatching { alarmManager.cancel(pendingIntent) }
            return
        }

        val triggerAt = maxOf(nextTask.nextRunAt, nowMs + MIN_FUTURITY_MS)
        try {
            val mode = ReliableWakeAlarm.schedule(alarmManager, triggerAt, pendingIntent, alarmClock = true) {
                val show = Intent(appContext, MainActivity::class.java)
                    .setAction(MainActivity.ACTION_OPEN_SCHEDULED_TASK_DETAIL)
                    .putExtra(MainActivity.EXTRA_SCHEDULED_TASK_ID, nextTask.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                PendingIntent.getActivity(appContext, REQUEST_CODE, show,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
            AndroidAgentLogger.debug { "Scheduled task alarm synced: mode=${mode.wireValue} delta_ms=${triggerAt - nowMs}" }
        } catch (failure: RuntimeException) {
            AndroidAgentLogger.warn("Scheduled task alarm sync failed: type=${failure.safeLogType()}")
        }
    }

    private fun buildAlarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, ScheduledTaskAlarmReceiver::class.java).apply {
            action = ACTION_ALARM_FIRE
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
