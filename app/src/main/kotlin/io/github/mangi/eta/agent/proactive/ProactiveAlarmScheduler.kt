package io.github.mangi.eta.agent.proactive

import io.github.mangi.eta.agent.runtime.AgentRuntimeService
import io.github.mangi.eta.data.model.PersonalAssistantSession
import io.github.mangi.eta.data.repository.AssistantScheduleRepository
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.scheduler.ReliableWakeAlarm
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.data.model.ProactiveSettings
import io.github.mangi.eta.data.model.ProactiveTurnOrigin
import io.github.mangi.eta.data.repository.ProactiveGoalRepository
import io.github.mangi.eta.data.repository.ProactiveRunRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 心跳、简报和目标检查共用最近一次系统唤醒。 */
internal object ProactiveAlarmScheduler {
    const val ACTION_FIRE = "io.github.mangi.eta.action.PROACTIVE_ALARM"
    private const val REQUEST_CODE = 3201
    private val lock = Mutex()

    fun nextWakeSnapshot(context: Context) = AssistantScheduleRepository.snapshot(context)

    private fun heartbeatBusy(settings: ProactiveSettings) = !ProactiveRunner.hasCapacity() ||
        settings.heartbeatSkipWhenBusy && ProactiveRunner.hasActiveChecks()

    private data class Wake(val due: Long, val source: HeartbeatWakeSource)

    suspend fun observe(context: Context) {
        ProactiveRunner.recover(context)
        combine(RuntimeConfigRepository.proactiveSettingsFlow().distinctUntilChanged(), ProactiveGoalRepository.observe(context)) { _, _ -> Unit }
            .collect { reconcile(context) }
    }

    suspend fun enqueueNotificationWake(context: Context) {
        val accepted = lock.withLock {
            val prefs = AssistantScheduleRepository.preferences(context)
            val now = System.currentTimeMillis()
            val at = ProactiveEventWakeBridge.queuedAt(now, prefs.getLong("notification_heartbeat_at", 0L),
                prefs.getLong("heartbeat_last_start_at", 0L), RuntimeConfigRepository.proactiveSettings(),
                ProactiveRunner.automaticHeartbeatBlocked(context, now) ||
                    ProactiveRunner.isActive(ProactiveTurnOrigin.HEARTBEAT, "heartbeat")) ?: return@withLock false
            prefs.edit().putLong("notification_heartbeat_at", at).apply()
            true
        }
        if (accepted) reconcile(context)
    }

    suspend fun reconcile(context: Context, clockChanged: Boolean = false) = lock.withLock {
        val settings = RuntimeConfigRepository.proactiveSettings()
        val now = System.currentTimeMillis()
        val prefs = AssistantScheduleRepository.preferences(context)
        val feedKey = feedKey(settings)
        val stored = prefs.getLong("feed_at", 0L)
        val pendingFeed = stored.takeIf {
            !clockChanged && it > 0 && prefs.getString("feed_key", null) == feedKey &&
                it >= now - 86_400_000L && ProactiveRunRepository.get("feed-alarm-$it", context) == null
        }
        val feed = if (settings.enabled && settings.feedEnabled)
            pendingFeed ?: ProactiveScheduleCalculator.nextFeed(now, settings) else null
        val heartbeatKey = heartbeatKey(settings)
        val previousHeartbeat = prefs.getLong("heartbeat_last_at", 0L)
        val latestHeartbeat = ProactiveRunRepository.latestFinished(ProactiveTurnOrigin.HEARTBEAT, now, context)
        val lastHeartbeat = latestHeartbeat?.finishedAt ?: previousHeartbeat.takeIf { it in 1..now }
        val savedDue = prefs.getLong("heartbeat_at", 0L)
        val heartbeat = if (settings.periodicHeartbeatEnabled) {
            savedDue.takeIf {
                !clockChanged && it > 0 && prefs.getString("heartbeat_key", null) == heartbeatKey &&
                    previousHeartbeat == (lastHeartbeat ?: 0L) &&
                    ProactiveRunRepository.get("heartbeat-alarm-$it", context) == null
            } ?: ProactiveScheduleCalculator.nextHeartbeat(now, lastHeartbeat, settings)?.let {
                // 时钟回拨后，已消费的时间戳不能阻止新的心跳。
                if (ProactiveRunRepository.get("heartbeat-alarm-$it", context) != null)
                    ProactiveScheduleCalculator.nextHeartbeat(now, null, settings)
                else it
            }
        } else null
        val goals = if (settings.enabled) ProactiveGoalRepository.active(context).mapNotNull { goal ->
            if (ProactiveRunner.isActive(ProactiveTurnOrigin.GOAL_CHECK, goal.id)) return@mapNotNull null
            val next = if (goal.nextCheckAt == null || clockChanged && goal.checkEveryHours == 0)
                ProactiveScheduleCalculator.nextGoalCheck(now, goal, settings)
            else ProactiveScheduleCalculator.deferQuiet(goal.nextCheckAt, settings)
            if (next != goal.nextCheckAt) ProactiveGoalRepository.update(goal.id, context) {
                if (it == goal) it.copy(nextCheckAt = next) else it
            }
            next
        } else emptyList()
        val runnableFeed = feed?.takeUnless { ProactiveRunner.isActive(ProactiveTurnOrigin.FEED, "feed") }
        val lastStart = prefs.getLong("heartbeat_last_start_at", 0L).takeIf { it in 1..now } ?: 0L
        val notification = prefs.getLong("notification_heartbeat_at", 0L).takeIf {
            !clockChanged && HeartbeatWakeSource.NOTIFICATION.enabled(settings) &&
                (lastStart == 0L || lastStart <= it - ProactiveEventWakeBridge.DEBOUNCE_MS) &&
                it in (now - ProactiveEventWakeBridge.NOTIFICATION_MAX_AGE_MS)..(now + ProactiveEventWakeBridge.DEBOUNCE_MS) &&
                !ProactiveScheduleCalculator.isQuiet(maxOf(now, it), settings)
        }
        val chatUntil = ProactiveCadence.chatCooldownUntil(now, AssistantScheduleRepository.lastAssistantHumanActivity(context))
        val chatting = AgentRuntimeService.hasActiveConversationRun(PersonalAssistantSession.CONVERSATION_ID)
        val busyUntil = if (chatting || heartbeatBusy(settings)) now + 5 * 60_000L else now + 1_000L
        val earliest = maxOf(busyUntil, chatUntil ?: 0L)
        val calendar = if (HeartbeatWakeSource.CALENDAR.enabled(settings)) {
            ProactiveEventWakeBridge.calendarLeadTimes(context, now).firstOrNull { lead ->
                lastStart < lead && lead < (heartbeat ?: Long.MAX_VALUE) &&
                    maxOf(earliest, lead) < lead + 30 * 60_000L &&
                    !ProactiveScheduleCalculator.isQuiet(maxOf(earliest, lead), settings) &&
                    ProactiveRunRepository.get("heartbeat-alarm-$lead", context) == null
            }
        } else null
        val nextHeartbeat = listOfNotNull(
            heartbeat?.let { Wake(it, HeartbeatWakeSource.PERIODIC) },
            notification?.let { Wake(it, HeartbeatWakeSource.NOTIFICATION) },
            calendar?.let { Wake(it, HeartbeatWakeSource.CALENDAR) },
        ).mapNotNull { wake ->
            val at = ProactiveScheduleCalculator.deferQuiet(maxOf(wake.due, earliest), settings)
            val usable = when (wake.source) {
                HeartbeatWakeSource.PERIODIC -> true
                HeartbeatWakeSource.NOTIFICATION -> at <= wake.due + ProactiveEventWakeBridge.NOTIFICATION_MAX_AGE_MS
                HeartbeatWakeSource.CALENDAR -> at < wake.due + 30 * 60_000L
            }
            (wake to at).takeIf { usable }
        }.minByOrNull { it.second }
        val heartbeatWake = nextHeartbeat?.second?.takeUnless { ProactiveRunner.isActive(ProactiveTurnOrigin.HEARTBEAT, "heartbeat") }
        val hasCapacity = ProactiveRunner.hasCapacity()
        val pendingAt = (goals + listOfNotNull(runnableFeed)).minOrNull()
        val otherWake = ProactiveScheduleCalculator.nextAlarmTime(now, pendingAt, hasCapacity, settings)
        val wakeAt = listOfNotNull(otherWake, heartbeatWake).minOrNull()
        prefs.edit().putString("feed_key", feedKey).putLong("feed_at", feed ?: 0L)
            .putLong("feed_wake_at", ProactiveScheduleCalculator.nextAlarmTime(now, runnableFeed, hasCapacity, settings) ?: 0L)
            .putLong("goal_at", ProactiveScheduleCalculator.nextAlarmTime(now, goals.minOrNull(), hasCapacity, settings) ?: 0L)
            .putString("heartbeat_key", heartbeatKey)
            .putLong("heartbeat_at", heartbeat ?: 0L).putLong("heartbeat_wake_at", heartbeatWake ?: 0L)
            .putLong("heartbeat_trigger_at", nextHeartbeat?.first?.due ?: 0L)
            .putString("heartbeat_trigger_source", nextHeartbeat?.first?.source?.name)
            .putLong("notification_heartbeat_at", notification ?: 0L)
            .putLong("heartbeat_last_at", lastHeartbeat ?: 0L)
            .putString("heartbeat_last_status", latestHeartbeat?.status
                ?: prefs.getString("heartbeat_last_status", null).takeIf { lastHeartbeat != null })
            .apply()
        val manager = context.getSystemService(AlarmManager::class.java) ?: return@withLock
        val pending = PendingIntent.getBroadcast(context, REQUEST_CODE,
            Intent(context, ProactiveAlarmReceiver::class.java).setAction(ACTION_FIRE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (wakeAt == null) {
            manager.cancel(pending)
            prefs.edit().remove("wake_alarm_mode").apply()
            return@withLock
        }
        val mode = ReliableWakeAlarm.schedule(manager, wakeAt, pending, settings.highPrecisionWake) {
            val show = Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_PERSONAL_ASSISTANT)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            PendingIntent.getActivity(context, REQUEST_CODE, show, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        prefs.edit().putString("wake_alarm_mode", mode.wireValue).apply()
    }

    suspend fun fire(context: Context) {
        AgentNotificationHistoryService.requestRebindIfNeeded(context)
        try {
            val settings = RuntimeConfigRepository.proactiveSettings()
            val now = System.currentTimeMillis()
            if (!settings.enabled || ProactiveScheduleCalculator.isQuiet(now, settings)) return
            val prefs = AssistantScheduleRepository.preferences(context)
            val due = prefs.getLong("feed_at", 0L)
            if (settings.feedEnabled && due in 1..now && prefs.getString("feed_key", null) == feedKey(settings) &&
                ProactiveRunRepository.get("feed-alarm-$due", context) == null
            ) ProactiveRunner.scheduledFeed(context, due)
            for (goal in ProactiveGoalRepository.active(context)) {
                if (!ProactiveRunner.hasCapacity()) break
                if ((goal.nextCheckAt ?: Long.MAX_VALUE) <= now) ProactiveRunner.scheduledGoal(context, goal)
            }
            val heartbeat = prefs.getLong("heartbeat_trigger_at", 0L)
            val actualWake = prefs.getLong("heartbeat_wake_at", 0L)
            val source = HeartbeatWakeSource.entries.firstOrNull { it.name == prefs.getString("heartbeat_trigger_source", null) }
            if (source != null && source.enabled(settings) && heartbeat in 1..now && actualWake in 1..now &&
                prefs.getString("heartbeat_key", null) == heartbeatKey(settings) && !heartbeatBusy(settings) &&
                (source != HeartbeatWakeSource.NOTIFICATION ||
                    now - heartbeat <= ProactiveEventWakeBridge.NOTIFICATION_MAX_AGE_MS &&
                    prefs.getLong("heartbeat_last_start_at", 0L) <= heartbeat - ProactiveEventWakeBridge.DEBOUNCE_MS) &&
                (source != HeartbeatWakeSource.CALENDAR || now - heartbeat < 30 * 60_000L)
            ) ProactiveRunner.scheduledHeartbeat(context, heartbeat, source)
        } finally {
            reconcile(context)
        }
    }

    private fun heartbeatKey(settings: ProactiveSettings) = with(settings) {
        listOf(periodicHeartbeatEnabled, effectiveHeartbeatIntervalMinutes, heartbeatEnabled, notificationWakeEnabled,
            calendarWakeEnabled, quietHoursEnabled, quietStartHour,
            quietStartMinute, quietEndHour, quietEndMinute, java.time.ZoneId.systemDefault().id).joinToString("/")
    }

    private fun feedKey(settings: ProactiveSettings) = with(settings) {
        listOf(enabled, feedEnabled, feedHour, feedMinute, quietHoursEnabled, quietStartHour,
            quietStartMinute, quietEndHour, quietEndMinute, java.time.ZoneId.systemDefault().id).joinToString("/")
    }
}
