package io.github.mangi.eta.agent.device

import io.github.mangi.eta.data.repository.AssistantScheduleRepository
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import io.github.mangi.eta.agent.proactive.ProactiveEventWakeBridge
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import io.github.mangi.eta.data.repository.NotificationHistoryRepository

class AgentNotificationHistoryService : NotificationListenerService() {
    private val repository by lazy { NotificationHistoryRepository(this) }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        record(sbn)
        val ranking = NotificationListenerService.Ranking()
        if (currentRanking?.getRanking(sbn.key, ranking) != true) return
        if (ranking.isSuspended || !ranking.matchesInterruptionFilter()) return
        val notification = sbn.notification
        val extras = notification.extras
        if (extras.getInt(Notification.EXTRA_PROGRESS_MAX) > 0 ||
            extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE)) return
        val silent = ranking.channel?.let { it.sound == null && !it.shouldVibrate() } == true
        ProactiveEventWakeBridge.onNotification(this, ProactiveEventWakeBridge.Signal(
            sbn.packageName, sbn.postTime, notification.flags, notification.category, ranking.importance,
            ranking.isAmbient, extras.containsKey(Notification.EXTRA_MEDIA_SESSION),
            listOfNotNull(extras.getCharSequence(Notification.EXTRA_TITLE), extras.getCharSequence(Notification.EXTRA_TEXT),
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT)).joinToString(" ") { it.take(350) },
            silent = silent,
        ))
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connectedService = this
        AssistantScheduleRepository.preferences(this).edit().putLong("listener_connected_at", System.currentTimeMillis()).apply()
        AssistantScheduleRepository.notificationListenerConnected = true
        currentNotifications()?.forEach(::record)
    }

    override fun onListenerDisconnected() {
        if (connectedService === this) {
            connectedService = null
            AssistantScheduleRepository.notificationListenerConnected = false
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (connectedService === this) {
            connectedService = null
            AssistantScheduleRepository.notificationListenerConnected = false
        }
        super.onDestroy()
    }

    private fun record(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras
        repository.record(
            key = sbn.key,
            packageName = sbn.packageName,
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            postedAt = sbn.postTime,
        )
    }

    companion object {
        @Volatile
        private var connectedService: AgentNotificationHistoryService? = null

        internal fun currentNotifications(): Array<StatusBarNotification>? {
            val service = connectedService ?: return null
            return try {
                service.activeNotifications
            } catch (_: RuntimeException) {
                null
            }
        }

        private val handler by lazy { Handler(Looper.getMainLooper()) }
        private var lastRequestAt = 0L

        /** 在主线程串行恢复，避免启动、闹钟和设置页相互重复触发。 */
        internal fun requestRebindIfNeeded(context: Context, manual: Boolean = false) {
            val app = context.applicationContext
            handler.post {
                val component = ComponentName(app, AgentNotificationHistoryService::class.java)
                val prefs = AssistantScheduleRepository.preferences(app)
                val pm = app.packageManager
                if (prefs.getBoolean("listener_toggle_pending", false)) {
                    runCatching {
                        pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                        prefs.edit().remove("listener_toggle_pending").apply()
                    }
                }
                if (connectedService != null || !runCatching { isEnabled(app) }.getOrDefault(false)) return@post
                val now = System.currentTimeMillis()
                if (!manual && lastRequestAt in 1..now && now - lastRequestAt < NotificationListenerRecovery.REQUEST_COOLDOWN_MS) return@post
                lastRequestAt = now
                prefs.edit().putLong("listener_rebind_at", now).apply()
                runCatching { NotificationListenerService.requestRebind(component) }
                handler.postDelayed({
                    val time = System.currentTimeMillis()
                    if (!NotificationListenerRecovery.canToggle(
                            runCatching { isEnabled(app) }.getOrDefault(false), connectedService != null,
                            now, prefs.getLong("listener_toggle_at", 0L), time,
                        )
                    ) return@postDelayed
                    if (!prefs.edit().putLong("listener_toggle_at", time).putBoolean("listener_toggle_pending", true).commit()) {
                        return@postDelayed
                    }
                    runCatching {
                        try {
                            pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                        } finally {
                            pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                            prefs.edit().remove("listener_toggle_pending").apply()
                        }
                        if (isEnabled(app)) NotificationListenerService.requestRebind(component)
                    }
                }, NotificationListenerRecovery.BIND_GRACE_MS)
            }
        }

        fun isEnabled(context: Context): Boolean {
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
                ?: return false
            return manager.isNotificationListenerAccessGranted(
                ComponentName(context, AgentNotificationHistoryService::class.java),
            )
        }
    }
}
