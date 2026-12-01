package io.github.mangi.eta.agent.proactive

import io.github.mangi.eta.data.db.ProactiveRunEntity
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** 自动提醒以用户活动和已交付的内容为准；手动任务可立即检查。 */
internal object ProactiveCadence {
    const val CHAT_COOLDOWN_MS = 10 * 60_000L
    const val DEDUP_WINDOW_MS = 6 * 60 * 60_000L
    const val DELIVERY_CONTEXT_MS = 24 * 60 * 60_000L

    fun chatCooldownUntil(now: Long, lastHumanAt: Long, manual: Boolean = false): Long? =
        (lastHumanAt + CHAT_COOLDOWN_MS).takeIf {
            !manual && lastHumanAt in 1..now && it > now
        }

    fun isDuplicate(
        summary: String,
        recentUnanswered: List<ProactiveRunEntity>,
        now: Long,
        lastHumanAt: Long,
        newAttention: Boolean,
        manual: Boolean,
    ): Boolean {
        if (newAttention || manual) return false
        val key = fingerprint(summary) ?: return false
        return recentUnanswered.any { run ->
            val finished = run.finishedAt ?: return@any false
            finished > lastHumanAt && finished in (now - DEDUP_WINDOW_MS)..now && fingerprint(run.summary) == key
        }
    }

    fun fingerprint(text: String): String? {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }
        if (normalized.isEmpty()) return null
        return MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }
}
