package io.github.mangi.eta.agent.proactive

import android.app.Notification
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.os.Bundle
import android.provider.CalendarContract
import io.github.mangi.eta.agent.device.CalendarPermissions
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.ProactiveSettings
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale

internal enum class HeartbeatWakeSource {
    MANUAL, PERIODIC, NOTIFICATION, CALENDAR, MORNING_FIRST_WAVE;

    fun enabled(settings: ProactiveSettings): Boolean = settings.enabled && settings.heartbeatEnabled && when (this) {
        MANUAL -> true
        PERIODIC, MORNING_FIRST_WAVE -> settings.periodicHeartbeatEnabled
        NOTIFICATION -> settings.notificationPatrolWakeEnabled
        CALENDAR -> settings.calendarWakeEnabled
    }
}

/** 只排队检查时机，不把通知正文作为系统指令传入运行器。 */
internal object ProactiveEventWakeBridge {
    const val DEBOUNCE_MS = 45_000L
    const val WAKE_COOLDOWN_MS = 15 * 60_000L
    const val NOTIFICATION_MAX_AGE_MS = 120_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ignoredFlags = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_GROUP_SUMMARY or
        Notification.FLAG_FOREGROUND_SERVICE
    private val ignoredCategories = setOf(Notification.CATEGORY_PROGRESS, Notification.CATEGORY_TRANSPORT,
        Notification.CATEGORY_SERVICE, Notification.CATEGORY_RECOMMENDATION, Notification.CATEGORY_PROMO,
        Notification.CATEGORY_STATUS)
    private val codePhrases = listOf("verification code", "security code", "one-time code", "one-time password",
        "one time password", "authentication code", "login code", "sign-in code", "one-time passcode",
        "验证码", "驗證碼", "校验码", "簡訊碼", "动态码", "動態碼", "인증번호", "認証コード")
    private val urgentCategories = setOf(Notification.CATEGORY_ALARM, Notification.CATEGORY_CALL, Notification.CATEGORY_EVENT,
        Notification.CATEGORY_REMINDER, Notification.CATEGORY_ERROR, Notification.CATEGORY_EMAIL, Notification.CATEGORY_MESSAGE)

    internal data class Signal(
        val packageName: String, val postedAt: Long, val flags: Int, val category: String?,
        val importance: Int, val ambient: Boolean, val media: Boolean, val titleAndText: String,
        val silent: Boolean = false,
    )

    fun highSignal(signal: Signal, ownPackage: String, now: Long): Boolean {
        if (signal.packageName == ownPackage || signal.postedAt !in (now - NOTIFICATION_MAX_AGE_MS)..now ||
            signal.flags and ignoredFlags != 0 || signal.ambient || signal.media || signal.silent ||
            signal.importance < NotificationManager.IMPORTANCE_HIGH || signal.category in ignoredCategories) return false
        if (signal.titleAndText.isBlank() || isVerificationCode(signal.titleAndText)) return false
        return signal.category in urgentCategories || signal.importance >= NotificationManager.IMPORTANCE_MAX
    }

    internal fun isVerificationCode(value: String): Boolean {
        val text = value.lowercase(Locale.ROOT)
        return codePhrases.any(text::contains) || text.indices.any { index ->
            (index == 0 || !text[index - 1].isLetterOrDigit()) &&
                (text.startsWith("otp", index) || text.startsWith("2fa", index)) &&
                (index + 3 == text.length || !text[index + 3].isLetterOrDigit())
        }
    }

    fun queuedAt(
        now: Long, pending: Long, lastWake: Long, settings: ProactiveSettings, userBusy: Boolean,
    ): Long? = (now + DEBOUNCE_MS).takeIf {
        HeartbeatWakeSource.NOTIFICATION.enabled(settings) && !userBusy &&
            (pending <= 0L || pending > now + DEBOUNCE_MS || now - pending > NOTIFICATION_MAX_AGE_MS) &&
            (lastWake !in 1..now || now - lastWake >= WAKE_COOLDOWN_MS) &&
            !ProactiveScheduleCalculator.isQuiet(now, settings) && !ProactiveScheduleCalculator.isQuiet(it, settings)
    }

    fun onNotification(context: Context, signal: Signal) {
        val now = System.currentTimeMillis()
        if (!highSignal(signal, context.packageName, now)) return
        val app = context.applicationContext
        scope.launch {
            try {
                val settings = RuntimeConfigRepository.proactiveSettings()
                if (!HeartbeatWakeSource.NOTIFICATION.enabled(settings) ||
                    ProactiveScheduleCalculator.isQuiet(System.currentTimeMillis(), settings)
                ) return@launch
                ProactiveAlarmScheduler.enqueueNotificationWake(app, signal.postedAt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warnThrottled("notification_wake_schedule") {
                    "Notification wake scheduling failed: type=${failure.javaClass.simpleName}"
                }
            }
        }
    }

    /** 每次仅查看有权限的 24 小时实例，并复用日历实例自己的开始时间去重。 */
    internal fun calendarLeadTimes(context: Context, now: Long): List<Long> {
        if (!CalendarPermissions.granted(context, false)) return emptyList()
        return try {
            val instances = CalendarContract.Instances.CONTENT_URI.buildUpon().apply {
                ContentUris.appendId(this, now)
                ContentUris.appendId(this, now + ProactiveCadence.DELIVERY_CONTEXT_MS)
            }.build()
            val columns = arrayOf(CalendarContract.Instances.BEGIN)
            val query = Bundle().apply {
                putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
                    "begin > ? AND allDay = 0 AND (eventStatus IS NULL OR eventStatus != ?) " +
                        "AND (selfAttendeeStatus IS NULL OR selfAttendeeStatus != ?)")
                putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                    arrayOf(now.toString(), CalendarContract.Events.STATUS_CANCELED.toString(),
                        CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED.toString()))
                putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "begin ASC")
                putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, 32)
            }
            context.contentResolver.query(instances, columns, query, null)?.use { rows ->
                buildList {
                    repeat(32) {
                        if (!rows.moveToNext()) return@buildList
                        val start = rows.getLong(0)
                        if (start > now) add(start - 30 * 60_000L)
                    }
                }.distinct().sorted()
            }.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            emptyList()
        }
    }
}
