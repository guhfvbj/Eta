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

/** 准点唤醒与允许系统合并的巡检分开登记，避免省电闹钟拖延晨间巡检。 */
internal object ProactiveAlarmScheduler {
    const val ACTION_FIRE = "io.github.mangi.eta.action.PROACTIVE_ALARM"
    const val ACTION_FLEXIBLE = "io.github.mangi.eta.action.PROACTIVE_FLEXIBLE_ALARM"
    private const val REQUEST_CODE = 3201
    private const val FLEXIBLE_REQUEST_CODE = 3202
    private val lock = Mutex()

    fun nextWakeSnapshot(context: Context) = AssistantScheduleRepository.snapshot(context)

    private fun heartbeatBusy(settings: ProactiveSettings) = !ProactiveRunner.hasCapacity() ||
        settings.heartbeatSkipWhenBusy && ProactiveRunner.hasActiveChecks()

    private data class Wake(val due: Long, val source: HeartbeatWakeSource)
    internal data class Alarm(val at: Long, val timeCritical: Boolean)
    internal data class AlarmPlan(val precise: Alarm?, val flexible: Alarm?)

    internal fun planAlarms(wakes: List<Alarm>): AlarmPlan {
        val precise = wakes.filter { it.timeCritical }.minByOrNull { it.at }
        val flexible = wakes.filterNot { it.timeCritical }.minByOrNull { it.at }
            ?.takeIf { precise == null || it.at < precise.at }
        return AlarmPlan(precise, flexible)
    }

    suspend fun observe(context: Context) {
        ProactiveRunner.recover(context)
        combine(RuntimeConfigRepository.proactiveSettingsFlow().distinctUntilChanged(), ProactiveGoalRepository.observe(context)) { _, _ -> Unit }
            .collect { reconcile(context) }
    }

    suspend fun enqueueNotificationWake(context: Context, postedAt: Long) {
        val accepted = lock.withLock {
            val prefs = AssistantScheduleRepository.preferences(context)
            val now = System.currentTimeMillis()
            val at = ProactiveEventWakeBridge.queuedAt(now, prefs.getLong("notification_heartbeat_at", 0L),
                prefs.getLong("heartbeat_last_start_at", 0L), RuntimeConfigRepository.proactiveSettings(),
                ProactiveRunner.automaticHeartbeatBlocked(context, now) ||
                    ProactiveRunner.isActive(ProactiveTurnOrigin.HEARTBEAT, "heartbeat")) ?: return@withLock false
            prefs.edit().putLong("notification_heartbeat_at", at)
                .putLong("notification_window_since", minOf(postedAt, now) - 1L).apply()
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
            next?.let { it to (goal.checkEveryHours == 0) }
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
                lastStart < lead &&
                    maxOf(earliest, lead) < lead + 30 * 60_000L &&
                    !ProactiveScheduleCalculator.isQuiet(maxOf(earliest, lead), settings) &&
                    ProactiveRunRepository.get("heartbeat-alarm-$lead", context) == null
            }
        } else null
        val scheduledMorning = ProactiveScheduleCalculator.morningFirstWave(now,
            prefs.getString("morning_first_wave_date", null), settings)
        val morning = if (scheduledMorning != null && scheduledMorning.at <= now &&
            ProactiveRunRepository.get(ProactiveRunner.morningRunId(scheduledMorning.date.toString()), context) != null
        ) ProactiveScheduleCalculator.morningFirstWave(now, scheduledMorning.date.toString(), settings) else scheduledMorning
        val heartbeatActive = ProactiveRunner.isActive(ProactiveTurnOrigin.HEARTBEAT, "heartbeat")
        fun usableWakeAt(due: Long) = ProactiveScheduleCalculator.deferQuiet(maxOf(due, earliest), settings)
        val morningWake = morning?.let { wave ->
            usableWakeAt(wave.at).takeIf { it <= wave.at + ProactiveScheduleCalculator.MORNING_GRACE_MS }
                ?: ProactiveScheduleCalculator.morningFirstWave(now, wave.date.toString(), settings)?.at
        }
        val eventWake = if (heartbeatActive) null else listOfNotNull(
            notification?.let { Wake(it, HeartbeatWakeSource.NOTIFICATION) },
            calendar?.let { Wake(it, HeartbeatWakeSource.CALENDAR) },
        ).mapNotNull { wake ->
            val at = usableWakeAt(wake.due)
            val usable = when (wake.source) {
                HeartbeatWakeSource.NOTIFICATION -> at <= wake.due + ProactiveEventWakeBridge.NOTIFICATION_MAX_AGE_MS
                HeartbeatWakeSource.CALENDAR -> at < wake.due + 30 * 60_000L
                HeartbeatWakeSource.MANUAL, HeartbeatWakeSource.PERIODIC, HeartbeatWakeSource.MORNING_FIRST_WAVE -> false
            }
            (wake to at).takeIf { usable }
        }.minByOrNull { it.second }
        val periodicWake = heartbeat?.takeUnless { heartbeatActive }?.let(::usableWakeAt)
        val heartbeatWake = listOfNotNull(morningWake, eventWake?.second, periodicWake).minOrNull()
        val hasCapacity = ProactiveRunner.hasCapacity()
        val feedWake = ProactiveScheduleCalculator.nextAlarmTime(now, runnableFeed, hasCapacity, settings)
        val goalWakes = goals.mapNotNull { (due, fixedTime) ->
            ProactiveScheduleCalculator.nextAlarmTime(now, due, hasCapacity, settings)
                ?.let { Alarm(it, fixedTime && (hasCapacity || due > now)) }
        }
        val wakes = goalWakes + listOfNotNull(
            feedWake?.let { Alarm(it, hasCapacity || (runnableFeed ?: 0L) > now) },
            morningWake?.let { Alarm(it, true) }, eventWake?.second?.let { Alarm(it, true) },
            periodicWake?.let { Alarm(it, false) },
        )
        val alarms = planAlarms(wakes)
        prefs.edit().putString("feed_key", feedKey).putLong("feed_at", feed ?: 0L)
            .putLong("feed_wake_at", feedWake ?: 0L)
            .putLong("goal_at", goalWakes.minOfOrNull { it.at } ?: 0L)
            .putString("heartbeat_key", heartbeatKey)
            .putLong("heartbeat_at", heartbeat ?: 0L).putLong("heartbeat_wake_at", heartbeatWake ?: 0L)
            .putLong("heartbeat_periodic_wake_at", periodicWake ?: 0L)
            .putLong("heartbeat_event_wake_at", eventWake?.second ?: 0L)
            .putLong("heartbeat_event_due_at", eventWake?.first?.due ?: 0L)
            .putString("heartbeat_event_source", eventWake?.first?.source?.name)
            .putLong("morning_first_wave_wake_at", morningWake ?: 0L)
            .putLong("notification_heartbeat_at", notification ?: 0L)
            .apply { if (notification == null) remove("notification_window_since") }
            .putLong("heartbeat_last_at", lastHeartbeat ?: 0L)
            .putString("heartbeat_last_status", latestHeartbeat?.status
                ?: prefs.getString("heartbeat_last_status", null).takeIf { lastHeartbeat != null })
            .apply()
        val manager = context.getSystemService(AlarmManager::class.java) ?: return@withLock
        fun schedule(wake: Alarm?, action: String, code: Int): ReliableWakeAlarm.Mode? {
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val pending = PendingIntent.getBroadcast(context, code,
                Intent(context, ProactiveAlarmReceiver::class.java).setAction(action), flags)
            if (wake == null) {
                manager.cancel(pending)
                return null
            }
            return ReliableWakeAlarm.schedule(manager, wake.at, pending,
                alarmClock = settings.highPrecisionWake && wake.timeCritical, allowWhileIdle = wake.timeCritical) {
                val show = Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_PERSONAL_ASSISTANT)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                PendingIntent.getActivity(context, code, show, flags)
            }
        }
        val preciseMode = schedule(alarms.precise, ACTION_FIRE, REQUEST_CODE)
        val flexibleMode = schedule(alarms.flexible, ACTION_FLEXIBLE, FLEXIBLE_REQUEST_CODE)
        prefs.edit().putString("wake_alarm_mode", (flexibleMode ?: preciseMode)?.wireValue).apply()
    }

    suspend fun fire(context: Context) {
        try {
            val settings = RuntimeConfigRepository.proactiveSettings()
            val now = System.currentTimeMillis()
            if (!settings.enabled || ProactiveScheduleCalculator.isQuiet(now, settings)) return
            AgentNotificationHistoryService.requestRebindIfNeeded(context)
            val prefs = AssistantScheduleRepository.preferences(context)
            if (prefs.getString("heartbeat_key", null) == heartbeatKey(settings) && !heartbeatBusy(settings)) {
                val morning = ProactiveScheduleCalculator.morningFirstWave(now,
                    prefs.getString("morning_first_wave_date", null), settings)
                    ?.takeIf { it.at <= now && prefs.getLong("morning_first_wave_wake_at", 0L) in it.at..now }
                val event = HeartbeatWakeSource.entries.firstOrNull { it.name == prefs.getString("heartbeat_event_source", null) }
                val eventDue = prefs.getLong("heartbeat_event_due_at", 0L)
                val eventValid = when (event) {
                    HeartbeatWakeSource.NOTIFICATION -> now - eventDue <= ProactiveEventWakeBridge.NOTIFICATION_MAX_AGE_MS &&
                        prefs.getLong("heartbeat_last_start_at", 0L) <= eventDue - ProactiveEventWakeBridge.DEBOUNCE_MS
                    HeartbeatWakeSource.CALENDAR -> now - eventDue < 30 * 60_000L
                    else -> false
                }
                when {
                    morning != null -> ProactiveRunner.scheduledHeartbeat(context, morning.at,
                        HeartbeatWakeSource.MORNING_FIRST_WAVE, morningDate = morning.date.toString())
                    event != null && eventValid && event.enabled(settings) && eventDue in 1..now &&
                        prefs.getLong("heartbeat_event_wake_at", 0L) in 1..now ->
                        ProactiveRunner.scheduledHeartbeat(context, eventDue, event, notificationWindowSince =
                            if (event == HeartbeatWakeSource.NOTIFICATION) prefs.getLong("notification_window_since",
                                eventDue - ProactiveEventWakeBridge.DEBOUNCE_MS - 1L) else null)
                    settings.periodicHeartbeatEnabled && prefs.getLong("heartbeat_periodic_wake_at", 0L) in 1..now ->
                        ProactiveRunner.scheduledHeartbeat(context, prefs.getLong("heartbeat_at", 0L), HeartbeatWakeSource.PERIODIC)
                }
            }
            val due = prefs.getLong("feed_at", 0L)
            if (settings.feedEnabled && due in 1..now && prefs.getString("feed_key", null) == feedKey(settings) &&
                ProactiveRunRepository.get("feed-alarm-$due", context) == null
            ) ProactiveRunner.scheduledFeed(context, due)
            for (goal in ProactiveGoalRepository.active(context)) {
                if (!ProactiveRunner.hasCapacity()) break
                if ((goal.nextCheckAt ?: Long.MAX_VALUE) <= now) ProactiveRunner.scheduledGoal(context, goal)
            }
        } finally {
            reconcile(context)
        }
    }

    private fun heartbeatKey(settings: ProactiveSettings) = with(settings) {
        listOf(periodicHeartbeatEnabled, effectiveHeartbeatIntervalMinutes, heartbeatEnabled, notificationPatrolWakeEnabled,
            calendarWakeEnabled, quietHoursEnabled, quietStartHour,
            quietStartMinute, quietEndHour, quietEndMinute, java.time.ZoneId.systemDefault().id).joinToString("/")
    }

    private fun feedKey(settings: ProactiveSettings) = with(settings) {
        listOf(enabled, feedEnabled, feedHour, feedMinute, quietHoursEnabled, quietStartHour,
            quietStartMinute, quietEndHour, quietEndMinute, java.time.ZoneId.systemDefault().id).joinToString("/")
    }
}
