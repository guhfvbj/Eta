package io.github.mangi.eta.agent.device

/** 主请求后给系统留出绑定时间；同一组件每十分钟最多重新启用一次。 */
internal object NotificationListenerRecovery {
    const val BIND_GRACE_MS = 5_000L
    const val TOGGLE_COOLDOWN_MS = 10 * 60_000L
    const val REQUEST_COOLDOWN_MS = 30_000L

    fun canToggle(granted: Boolean, connected: Boolean, requestedAt: Long, lastToggleAt: Long, now: Long): Boolean =
        granted && !connected && requestedAt in 1..now && now - requestedAt >= BIND_GRACE_MS &&
            (lastToggleAt !in 1..now || now - lastToggleAt >= TOGGLE_COOLDOWN_MS)
}
