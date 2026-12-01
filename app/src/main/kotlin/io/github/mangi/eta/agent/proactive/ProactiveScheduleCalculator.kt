package io.github.mangi.eta.agent.proactive

import io.github.mangi.eta.data.model.ProactiveRunStatus
import io.github.mangi.eta.data.model.ProactiveGoalStatus
import io.github.mangi.eta.data.db.ProactiveGoalEntity
import io.github.mangi.eta.data.model.ProactiveSettings
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** 日历任务按本地时间计算，固定间隔按经过的真实时长计算。 */
internal object ProactiveScheduleCalculator {
    const val MORNING_GRACE_MS = 45 * 60_000L
    data class MorningWave(val at: Long, val date: LocalDate)

    /** 自动运行的超时不能越过下个安静窗口。 */
    fun awakeBudget(now: Long, requested: Long, settings: ProactiveSettings, zone: ZoneId = ZoneId.systemDefault()): Long {
        if (!settings.quietHoursEnabled) return requested
        val start = time(settings.quietStartHour, settings.quietStartMinute)
        val end = time(settings.quietEndHour, settings.quietEndMinute)
        if (start == end) return requested
        if (isQuiet(now, settings, zone)) return 0L
        val date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val today = boundary(date, start, zone, end = false)
        val next = if (today > now) today else boundary(date.plusDays(1), start, zone, end = false)
        return (next - now).coerceIn(0L, requested)
    }

    fun morningFirstWave(
        now: Long, completedDate: String?, settings: ProactiveSettings, zone: ZoneId = ZoneId.systemDefault(),
    ): MorningWave? {
        if (!settings.periodicHeartbeatEnabled || !settings.quietHoursEnabled) return null
        val start = time(settings.quietStartHour, settings.quietStartMinute)
        val end = time(settings.quietEndHour, settings.quietEndMinute)
        if (start == end) return null
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val todayEnd = boundary(today, end, zone, end = true)
        val date = if (today.toString() != completedDate && now <= todayEnd + MORNING_GRACE_MS)
            today else today.plusDays(1)
        return MorningWave(boundary(date, end, zone, end = true), date)
    }

    /** 运行槽满时保留待执行任务的闹钟，并给到期任务短暂退避。 */
    fun nextAlarmTime(
        now: Long, pendingAt: Long?, hasCapacity: Boolean, settings: ProactiveSettings,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? = pendingAt?.let {
        val delay = if (hasCapacity) 1_000L else 60_000L
        deferQuiet(it.coerceAtLeast(now + delay), settings, zone)
    }

    fun nextHeartbeat(
        now: Long, lastHeartbeatAt: Long?, settings: ProactiveSettings, zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (!settings.periodicHeartbeatEnabled) return null
        val interval = Duration.ofMinutes(settings.effectiveHeartbeatIntervalMinutes.toLong()).toMillis()
        return deferQuiet((lastHeartbeatAt ?: now) + interval, settings, zone)
    }

    fun nextFeed(now: Long, settings: ProactiveSettings, zone: ZoneId = ZoneId.systemDefault()): Long? =
        if (!settings.enabled || !settings.feedEnabled) null else deferQuiet(
            nextDaily(now, time(settings.feedHour, settings.feedMinute), zone), settings, zone,
        )

    fun nextGoalCheck(
        now: Long,
        goal: ProactiveGoalEntity,
        settings: ProactiveSettings,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (!settings.enabled || !goal.enabled || !ProactiveGoalStatus.schedules(goal.status)) return null
        val candidate = if (goal.checkEveryHours > 0) {
            val interval = Duration.ofHours(goal.checkEveryHours.toLong()).toMillis()
            (goal.lastCheckedAt ?: now).plus(interval).coerceAtLeast(now)
        } else nextDaily(now, time(goal.checkHour, goal.checkMinute), zone)
        return deferQuiet(candidate, settings, zone)
    }

    fun afterGoalRun(
        now: Long, goal: ProactiveGoalEntity, settings: ProactiveSettings, status: ProactiveRunStatus,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (!settings.enabled || !goal.enabled || !ProactiveGoalStatus.schedules(goal.status)) return null
        return when (status) {
            ProactiveRunStatus.FAILED, ProactiveRunStatus.TIMEOUT ->
                deferQuiet(now + Duration.ofMinutes(15).toMillis(), settings, zone)
            else -> nextGoalCheck(now, goal.copy(lastCheckedAt = now), settings, zone)
        }
    }

    fun isQuiet(at: Long, settings: ProactiveSettings, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        return quietEnd(at, settings, zone) != null
    }

    fun deferQuiet(at: Long, settings: ProactiveSettings, zone: ZoneId = ZoneId.systemDefault()): Long {
        return quietEnd(at, settings, zone) ?: at
    }

    private fun quietEnd(at: Long, settings: ProactiveSettings, zone: ZoneId): Long? {
        if (!settings.quietHoursEnabled) return null
        val start = time(settings.quietStartHour, settings.quietStartMinute)
        val end = time(settings.quietEndHour, settings.quietEndMinute)
        if (start == end) return null
        val date = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        return listOf(date, date.minusDays(1)).firstNotNullOfOrNull { startDate ->
            val endDate = if (start > end) startDate.plusDays(1) else startDate
            val from = boundary(startDate, start, zone, end = false)
            val until = boundary(endDate, end, zone, end = true)
            until.takeIf { at >= from && at < until }
        }
    }

    private fun boundary(date: LocalDate, time: LocalTime, zone: ZoneId, end: Boolean): Long {
        val local = date.atTime(time)
        // 跳过拨快时不存在的时刻；拨慢时覆盖完整的重复安静时段。
        val transition = zone.rules.getTransition(local)
        if (transition?.isGap == true) return transition.instant.toEpochMilli()
        val zoned = local.atZone(zone)
        return (if (end) zoned.withLaterOffsetAtOverlap() else zoned).toInstant().toEpochMilli()
    }

    private fun nextDaily(now: Long, time: LocalTime, zone: ZoneId): Long {
        val current = Instant.ofEpochMilli(now).atZone(zone)
        fun onDate(date: java.time.LocalDate): ZonedDateTime = date.atTime(time).atZone(zone)
        val today = onDate(current.toLocalDate()).toInstant().toEpochMilli()
        return if (today > now) today else onDate(current.toLocalDate().plusDays(1)).toInstant().toEpochMilli()
    }

    private fun time(hour: Int, minute: Int) = LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59))
}
