package io.github.mangi.eta.agent.proactive

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.CalendarContract
import android.provider.Telephony
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.device.CalendarPermissions
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.ProactiveGoalPatrolRow
import io.github.mangi.eta.data.db.ScheduledTaskPatrolRow
import io.github.mangi.eta.data.model.ProactiveGoalStatus
import io.github.mangi.eta.data.repository.NotificationHistoryRepository
import io.github.mangi.eta.data.repository.NotificationHistoryRepository.NotificationRecord
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** 有界本地增量；读取超时或出错时宁可运行模型，也不将未知状态误判为静默。 */
internal object ProactivePatrolSnapshot {
    const val FULL_PATROL_FALLBACK_MS = 3 * 60 * 60_000L
    const val MAX_PROMPT_CHARS = 12_000
    private const val HOUR_MS = 60 * 60_000L
    private const val TIME_BUDGET_MS = 175L
    private const val WATERMARK = "heartbeat_watermark_at"
    private const val THROUGH = "heartbeat_snapshot_through_at"
    private const val LAST_FULL = "heartbeat_last_full_llm_at"
    private const val FINGERPRINT = "heartbeat_precheck_fingerprint"
    private const val BASELINE = "heartbeat_precheck_baseline"
    private const val KNOWN_CALENDAR = "heartbeat_precheck_calendar"

    data class Checkpoint(
        val completedAt: Long? = null,
        val coveredThrough: Long? = null,
        val fullPatrolAt: Long? = null,
        val baseline: String? = null,
        val calendar: Set<String> = emptySet(),
    )

    data class CalendarEvent(val id: Long, val start: Long, val title: String, val location: String) {
        val key get() = "$id:$start"
    }

    data class CalendarSignals(val upcoming: List<CalendarEvent> = emptyList(), val dayCount: Int = 0)
    data class SmsSignals(val count: Int = 0, val newestAt: Long = 0)
    data class GoalSignals(val count: Int = 0, val goals: List<ProactiveGoalPatrolRow> = emptyList())
    private data class Notifications(
        val delta: List<NotificationRecord>, val trigger: List<NotificationRecord>, val truncated: Boolean = false,
    )

    data class Delta(
        val since: Long,
        val through: Long,
        val completedAt: Long?,
        val date: LocalDate,
        val source: HeartbeatWakeSource,
        val notifications: List<NotificationRecord> = emptyList(),
        val triggerNotifications: List<NotificationRecord> = emptyList(),
        val calendar: CalendarSignals = CalendarSignals(),
        val tasks: List<ScheduledTaskPatrolRow> = emptyList(),
        val goals: GoalSignals = GoalSignals(),
        val sms: SmsSignals = SmsSignals(),
        val complete: Boolean = true,
        val notificationWindowSince: Long? = null,
        val notificationsTruncated: Boolean = false,
        val patrolNotificationsEnabled: Boolean = true,
    ) {
        val imminentCalendar: Set<String> get() = calendar.upcoming
            .filter { it.start <= through + 2 * HOUR_MS }.mapTo(linkedSetOf()) { it.key }
        val failedTasks get() = tasks.filter { it.lastStatus in setOf("failed", "timeout") &&
            it.lastRunAt?.let { at -> at > since && at <= through } == true }
        private val imminentGoals get() = goals.goals.filter { goal ->
            goal.status == ProactiveGoalStatus.ATTENTION || goal.nextCheckAt?.let { it <= through } == true ||
                goal.dueDate?.let { it <= date.plusDays(2).toString() } == true
        }

        /** 稳定基线剔除本窗口消费的信号，供下一窗口比较。 */
        val settledFingerprint get() = fingerprint(includeDelta = false)
        val signalFingerprint get() = fingerprint(includeDelta = true)

        fun hasMaterialDelta(previous: Checkpoint): Boolean = !complete ||
            (patrolNotificationsEnabled && (notificationsTruncated || notifications.isNotEmpty())) ||
            sms.count > 0 || failedTasks.isNotEmpty() ||
            imminentGoals.isNotEmpty() || imminentCalendar.any { it !in previous.calendar } ||
            signalFingerprint != previous.baseline

        fun shouldSkip(settingsEnabled: Boolean, previous: Checkpoint): Boolean =
            settingsEnabled && source == HeartbeatWakeSource.PERIODIC &&
                previous.fullPatrolAt?.let { through - it in 0 until FULL_PATROL_FALLBACK_MS } == true &&
                !hasMaterialDelta(previous)

        private fun fingerprint(includeDelta: Boolean): String {
            val fields = JSONArray().put(date.toString())
                .put(includeDelta && source == HeartbeatWakeSource.MORNING_FIRST_WAVE)
                .put(patrolNotificationsEnabled)
                .put(calendar.dayCount).put(goals.count)
            calendar.upcoming.sortedBy { it.key }.forEach { fields.put(JSONArray().put("calendar").put(it.key)) }
            tasks.filter { it.enabled && it.nextRunAt?.let { at -> at <= through + 2 * HOUR_MS } == true }
                .sortedBy { it.id }.forEach {
                    fields.put(JSONArray().put("task").put(it.id).put(it.nextRunAt)
                        .put(it.lastStatus).put(it.lastRunAt))
                }
            goals.goals.sortedBy { it.id }.forEach {
                fields.put(JSONArray().put("goal").put(it.id).put(it.status).put(it.progress)
                    .put(it.dueDate).put(it.nextCheckAt))
            }
            if (includeDelta) {
                if (patrolNotificationsEnabled) {
                    notifications.sortedWith(compareBy<NotificationRecord> { it.id }.thenBy { it.postedAt }).forEach {
                        fields.put(JSONArray().put("notification").put(it.id).put(it.postedAt))
                    }
                }
                failedTasks.sortedBy { it.id }.forEach {
                    fields.put(JSONArray().put("failed").put(it.id).put(it.lastStatus).put(it.lastRunAt))
                }
            }
            fields.put(if (includeDelta) sms.newestAt else 0L)
            return MessageDigest.getInstance("SHA-256").digest(fields.toString().toByteArray())
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }

        fun toPromptJson(): String {
            val json = JSONObject()
                .put("previous_patrol_completed_at", completedAt?.let(Instant::ofEpochMilli)?.toString() ?: JSONObject.NULL)
                .put("since_exclusive", Instant.ofEpochMilli(since).toString())
                .put("through_inclusive", Instant.ofEpochMilli(through).toString())
                .put("source", source.name).put("complete", complete)
                .put("calendar_24h_count", calendar.dayCount).put("active_goal_count", goals.count)
                .put("sms_count_bounded", sms.count).put("sms_latest_at", sms.newestAt.takeIf { it > 0 } ?: JSONObject.NULL)
            if (patrolNotificationsEnabled) {
                json.put("notifications_truncated", notificationsTruncated)
                notificationWindowSince?.let { json.put("notification_window_since_exclusive", Instant.ofEpochMilli(it).toString()) }
            }
            fun rows(name: String, items: List<JSONObject>) {
                val result = JSONArray()
                json.put(name, result)
                for (item in items) {
                    result.put(item)
                    if (escapeJson(json.toString()).length > MAX_PROMPT_CHARS - 300) {
                        result.remove(result.length() - 1)
                        json.put("truncated", true)
                        break
                    }
                }
            }
            if (patrolNotificationsEnabled) rows("trigger_notifications", triggerNotifications.take(12).map(::notificationJson))
            rows("calendar_4h", calendar.upcoming.map {
                JSONObject().put("id", it.id).put("start", it.start)
                    .put("title", snippet(it.title, 120)).put("location", snippet(it.location, 80))
            })
            rows("scheduled_tasks", tasks.take(12).map {
                JSONObject().put("id", snippet(it.id, 120)).put("name", snippet(it.name, 120))
                    .put("next_at", it.nextRunAt ?: JSONObject.NULL).put("last_at", it.lastRunAt ?: JSONObject.NULL)
                    .put("status", it.lastStatus ?: JSONObject.NULL)
            })
            rows("goals_needing_check", imminentGoals.take(10).map {
                JSONObject().put("id", snippet(it.id, 120)).put("title", snippet(it.title, 120)).put("status", it.status)
                    .put("progress", it.progress).put("due", it.dueDate ?: JSONObject.NULL)
                    .put("next_check_at", it.nextCheckAt ?: JSONObject.NULL)
            })
            if (patrolNotificationsEnabled) {
                val triggerKeys = triggerNotifications.map { it.id to it.postedAt }.toSet()
                rows("notifications", notifications.filter { (it.id to it.postedAt) !in triggerKeys }.take(20).map(::notificationJson))
            }
            return escapeJson(json.toString())
        }
    }

    fun checkpoint(prefs: SharedPreferences, now: Long) = Checkpoint(
        completedAt = prefs.getLong(WATERMARK, 0L).takeIf { it in 1..now },
        coveredThrough = prefs.getLong(THROUGH, 0L).takeIf { it in 1..now },
        fullPatrolAt = prefs.getLong(LAST_FULL, 0L).takeIf { it in 1..now },
        baseline = prefs.getString(BASELINE, null),
        calendar = prefs.getStringSet(KNOWN_CALENDAR, emptySet()).orEmpty().toSet(),
    )

    fun recordCompletion(prefs: SharedPreferences, delta: Delta, finishedAt: Long, fullPatrol: Boolean) {
        val edit = prefs.edit().putLong(WATERMARK, finishedAt)
        if (fullPatrol) edit.putLong(LAST_FULL, finishedAt)
        if (delta.complete) edit.putLong(THROUGH, delta.through)
            .putString(FINGERPRINT, delta.signalFingerprint).putString(BASELINE, delta.settledFingerprint)
            .putStringSet(KNOWN_CALENDAR, delta.imminentCalendar)
        else if (prefs.getLong(THROUGH, 0L) !in 1..finishedAt) edit.putLong(THROUGH, delta.since)
        edit.apply()
    }

    internal fun eligibleNotifications(rows: List<NotificationRecord>, ownPackage: String) = rows.filter {
        it.packageName != ownPackage && !ProactiveEventWakeBridge.isVerificationCode(
            listOfNotNull(it.title, it.text, it.subText).joinToString(" "),
        )
    }

    suspend fun collect(
        context: Context, now: Long, checkpoint: Checkpoint, source: HeartbeatWakeSource,
        notificationWindowSince: Long?, patrolNotificationsEnabled: Boolean, zone: ZoneId = ZoneId.systemDefault(),
    ): Delta {
        val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val morning = source == HeartbeatWakeSource.MORNING_FIRST_WAVE
        val earliest = now - (if (morning) 24 else 12) * HOUR_MS
        val since = (checkpoint.coveredThrough ?: checkpoint.completedAt ?: earliest)
            .coerceIn(earliest, now)
        val triggerSince = notificationWindowSince?.takeIf { patrolNotificationsEnabled }?.coerceIn(now - HOUR_MS, now)
        val notifications = AtomicReference<Notifications?>(if (patrolNotificationsEnabled) null else Notifications(emptyList(), emptyList()))
        val calendar = AtomicReference<CalendarSignals>()
        val tasks = AtomicReference<List<ScheduledTaskPatrolRow>>()
        val goals = AtomicReference<GoalSignals>()
        val sms = AtomicReference<SmsSignals>()
        withTimeoutOrNull(TIME_BUDGET_MS) {
            if (patrolNotificationsEnabled) launch { notifications.set(probe {
                blockingRead { cancellation ->
                    if (!AgentNotificationHistoryService.isEnabled(context))
                        return@blockingRead Notifications(emptyList(), emptyList())
                    val repository = NotificationHistoryRepository(context)
                    try {
                        val rows = repository.recentSince(minOf(since, triggerSince ?: since),
                            now, context.packageName, limit = 100, cancellation = cancellation)
                        val eligible = eligibleNotifications(rows, context.packageName)
                        val delta = eligible.filter { it.postedAt > since }
                        val trigger = eligible.filter { triggerSince != null && it.postedAt > triggerSince }
                        Notifications(delta.take(20), trigger.take(12), rows.size == 100 || delta.size > 20 || trigger.size > 12)
                    } finally {
                        repository.close()
                    }
                }
            }) }
            launch { calendar.set(probe { blockingRead { readCalendar(context, now, it) } }) }
            launch { sms.set(probe { blockingRead { readSms(context, since, now, it) } }) }
            launch { tasks.set(probe { EtaDatabase.get(context).scheduledTaskDao().patrolSignals(since, now, now + 2 * HOUR_MS) }) }
            launch { goals.set(probe {
                val dao = EtaDatabase.get(context).proactiveDao()
                GoalSignals(dao.activeGoalCount(), dao.patrolGoals(now, date.plusDays(2).toString()))
            }) }
        }
        val notificationRows = notifications.get()
        return Delta(since, now, checkpoint.completedAt, date, source,
            notificationRows?.delta.orEmpty(), notificationRows?.trigger.orEmpty(),
            calendar.get() ?: CalendarSignals(), tasks.get().orEmpty(), goals.get() ?: GoalSignals(),
            sms.get() ?: SmsSignals(), listOf(notificationRows, calendar.get(), tasks.get(), goals.get(), sms.get()).none { it == null },
            triggerSince, notificationRows?.truncated == true, patrolNotificationsEnabled)
    }

    private suspend fun <T> probe(read: suspend () -> T): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun <T> blockingRead(read: (CancellationSignal) -> T): T = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { Dispatchers.IO.dispatch(EmptyCoroutineContext) { signal.cancel() } }
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            if (continuation.isActive) continuation.resumeWith(runCatching { read(signal) })
        }
    }

    private fun readCalendar(context: Context, now: Long, signal: CancellationSignal): CalendarSignals {
        if (!CalendarPermissions.granted(context, false)) return CalendarSignals()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, now)
            ContentUris.appendId(this, now + 24 * HOUR_MS)
        }.build()
        val columns = arrayOf(CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN,
            CalendarContract.Events.TITLE, CalendarContract.Events.EVENT_LOCATION)
        val query = queryArgs(
            "begin >= ? AND begin <= ? AND (eventStatus IS NULL OR eventStatus != ?) " +
                "AND (selfAttendeeStatus IS NULL OR selfAttendeeStatus != ?)",
            arrayOf(now.toString(), (now + 24 * HOUR_MS).toString(), CalendarContract.Events.STATUS_CANCELED.toString(),
                CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED.toString()),
            "begin ASC, event_id ASC", 128,
        )
        val cursor = checkNotNull(context.contentResolver.query(uri, columns, query, signal))
        return cursor.use { rows ->
            val upcoming = mutableListOf<CalendarEvent>()
            var count = 0
            while (count < 128 && rows.moveToNext()) {
                count++
                val start = rows.getLong(1)
                if (start <= now + 4 * HOUR_MS && upcoming.size < 8)
                    upcoming += CalendarEvent(rows.getLong(0), start, rows.getString(2).orEmpty(), rows.getString(3).orEmpty())
            }
            CalendarSignals(upcoming, count)
        }
    }

    private fun readSms(context: Context, since: Long, now: Long, signal: CancellationSignal): SmsSignals {
        if (context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return SmsSignals()
        val date = Telephony.Sms.DATE
        val body = Telephony.Sms.BODY
        val columns = arrayOf(date, body)
        val query = queryArgs("$date > ? AND $date <= ?", arrayOf(since.toString(), now.toString()), "$date DESC", 5)
        return checkNotNull(context.contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI, columns, query, signal)).use { rows ->
            var count = 0
            var maxTime = 0L
            repeat(5) {
                if (!rows.moveToNext()) return@repeat
                if (!ProactiveEventWakeBridge.isVerificationCode(rows.getString(1).orEmpty())) {
                    count++
                    maxTime = maxOf(maxTime, rows.getLong(0))
                }
            }
            SmsSignals(count, maxTime)
        }
    }

    private fun queryArgs(selection: String, args: Array<String>, order: String, limit: Int) = Bundle().apply {
        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
        putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, order)
        putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
    }

    private fun notificationJson(record: NotificationRecord) = JSONObject().put("package", snippet(record.packageName, 100))
        .put("time", record.postedAt).put("title", snippet(record.title, 100))
        .put("snippet", snippet(listOfNotNull(record.text, record.subText).joinToString(" "), 140))

    private fun snippet(value: String?, limit: Int) = value.orEmpty().take(limit)
        .map { if (it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()) ' ' else it }.joinToString("").trim()

    private fun escapeJson(json: String) = json.replace("<", "\\u003c").replace(">", "\\u003e")
}
