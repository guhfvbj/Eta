package io.github.mangi.eta.agent.memory.openviking

import androidx.room.withTransaction
import io.github.mangi.eta.data.db.OpenVikingCommitStats
import io.github.mangi.eta.data.db.OpenVikingOperationEntity
import io.github.mangi.eta.data.db.OpenVikingSessionEntity
import io.github.mangi.eta.data.model.OpenVikingSettings
import io.github.mangi.eta.data.repository.OpenVikingSecretsUnavailable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class OpenVikingSyncOutcome { IDLE, SYNCED, BUSY, WAITING, PAUSED }

internal data class OpenVikingCommitPlan(val dueAt: Long, val keepTail: Boolean)

/** Background wakeups and foreground passes must agree on when the same acknowledged turns are due. */
internal fun OpenVikingCommitStats.commitPlan(
    session: OpenVikingSessionEntity, settings: OpenVikingSettings, now: Long, force: Boolean, closed: Boolean,
): OpenVikingCommitPlan? {
    if (turns == 0) return null
    val priorityCommit = force || closed || priority > 0
    val threshold = tokens >= settings.commitTokenThreshold || turns >= settings.commitTurnThreshold
    val idleAt = session.lastAppendAt + settings.idleCommitMinutes * 60_000L
    val agedAt = if (oldest > 0) oldest + 24 * 60 * 60_000L else Long.MAX_VALUE
    val flushAt = minOf(idleAt, agedAt)
    val intervalAt = if (session.lastCommitAt == 0L) 0L else session.lastCommitAt + settings.minCommitIntervalSeconds * 1_000L
    val dueAt = if (priorityCommit) now else maxOf(intervalAt, if (threshold) now else flushAt)
    // A new append or manual sync can retry a skipped commit before the cooldown ends.
    val cooldown = if (force || session.lastAppendAt > session.lastCommitAt) 0L else retryAt
    return OpenVikingCommitPlan(maxOf(dueAt, cooldown), !priorityCommit && threshold && now < flushAt)
}

/** All callers, including background jobs, share one ordered queue per connection. */
internal class OpenVikingSyncCoordinator(
    private val outbox: OpenVikingOutboxRepository,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun sync(settings: OpenVikingSettings, api: OpenVikingSyncApi, force: Boolean = false, pollOnly: Boolean = false): OpenVikingSyncOutcome =
        withContext(Dispatchers.IO) {
            if (!settings.enabled) return@withContext OpenVikingSyncOutcome.PAUSED
            settings.validate()
            val connection = checkNotNull(settings.connectionId())
            locks.getOrPut(connection) { Mutex() }.withLock {
                val owner = UUID.randomUUID().toString()
                if (!outbox.acquireLease(connection, owner)) return@withLock OpenVikingSyncOutcome.BUSY
                try {
                    runSync(settings, connection, owner, api, force, pollOnly)
                } catch (failure: OpenVikingSecretsUnavailable) {
                    // A lost payload key cannot heal through transport retries. Preserve the
                    // ciphertext and delivery evidence, surface repair, and stop automatic jobs.
                    withContext(NonCancellable) { outbox.database.withTransaction {
                        outbox.dao.syncState(connection)?.let {
                            outbox.dao.updateSyncState(it.copy(lastError = "ENCRYPTION_UNAVAILABLE", pausedReason = "ENCRYPTION_UNAVAILABLE"))
                        }
                    } }
                    throw failure
                } finally {
                    withContext(NonCancellable) { outbox.releaseLease(connection, owner) }
                }
            }
        }

    /** Explicit sync can resume a paused connection after checking its configuration. */
    suspend fun resumeAfterConfigurationCheck(connection: String) = withContext(Dispatchers.IO) {
        outbox.database.withTransaction {
            outbox.dao.syncState(connection)?.let { outbox.dao.updateSyncState(it.copy(pausedReason = null)) }
        }
    }

    private suspend fun runSync(
        settings: OpenVikingSettings, connection: String, owner: String,
        api: OpenVikingSyncApi, force: Boolean, pollOnly: Boolean,
    ): OpenVikingSyncOutcome {
        outbox.recoverSending(connection)
        if (outbox.dao.syncState(connection)?.pausedReason != null) return OpenVikingSyncOutcome.PAUSED
        val active = outbox.dao.activeOperations(connection)
        var polled = false
        for (op in active) {
            if (op.state != "POLLING" || now() < op.nextAttemptAt) continue
            outbox.renewLease(connection, owner)
            currentCoroutineContext().ensureActive()
            try {
                outbox.pollResult(op, api.task(checkNotNull(op.taskId)))
                polled = true
            } catch (failure: OpenVikingApiException) {
                outbox.deferPoll(op)
                recordReadFailure(connection, failure)
                return OpenVikingSyncOutcome.WAITING
            }
        }
        val remaining = if (polled) outbox.dao.activeOperations(connection) else active
        val extracting = remaining.filter { it.state == "POLLING" }.mapTo(mutableSetOf()) { it.sessionId }
        if (pollOnly) return if (extracting.isNotEmpty()) OpenVikingSyncOutcome.WAITING else OpenVikingSyncOutcome.IDLE
        var changed = false
        for (op in remaining.filter { it.state == "RETRY" }) {
            if (!force && now() < op.nextAttemptAt) return OpenVikingSyncOutcome.WAITING
            outbox.renewLease(connection, owner)
            if (!send(outbox.retry(op), api)) return OpenVikingSyncOutcome.WAITING
            changed = true
            if (op.kind == "COMMIT") extracting += op.sessionId
        }
        for (session in outbox.dao.pendingSessions(connection)) {
            currentCoroutineContext().ensureActive()
            if (!session.remoteCreated) {
                outbox.renewLease(connection, owner)
                if (!send(outbox.claimCreate(session), api)) return OpenVikingSyncOutcome.WAITING
            }
            while (true) {
                currentCoroutineContext().ensureActive()
                outbox.renewLease(connection, owner)
                val batch = outbox.claimBatch(session) ?: break
                if (!send(batch, api)) return OpenVikingSyncOutcome.WAITING
                changed = true
            }
        }
        for (session in outbox.dao.uncommittedSessions(connection)) {
            currentCoroutineContext().ensureActive()
            if (session.id in extracting) continue
            val plan = outbox.dao.commitStats(session.id, session.archivedSeq)
                .commitPlan(session, settings, now(), force, outbox.isClosed(session)) ?: continue
            if (now() < plan.dueAt) continue
            outbox.renewLease(connection, owner)
            if (!send(outbox.claimCommit(session, plan.keepTail), api)) return OpenVikingSyncOutcome.WAITING
            extracting += session.id
        }
        // Phase 1 has already archived through_seq. A background Phase 2 task must not block
        // later ordered appends; the server owns extraction concurrency, not the mobile client.
        return if (extracting.isNotEmpty()) OpenVikingSyncOutcome.WAITING else if (changed) OpenVikingSyncOutcome.SYNCED else OpenVikingSyncOutcome.IDLE
    }

    private suspend fun send(operation: OpenVikingOperationEntity, api: OpenVikingSyncApi): Boolean {
        try {
            currentCoroutineContext().ensureActive()
            val session = checkNotNull(outbox.dao.session(operation.sessionId))
            val commit = when (operation.kind) {
                "CREATE" -> { api.createSession(outbox.request(operation)); null }
                "BATCH" -> { api.addMessages(session.remoteSessionId, outbox.request(operation)); null }
                "COMMIT" -> api.commit(session.remoteSessionId, outbox.request(operation))
                else -> error("Unsupported OpenViking operation")
            }
            withContext(NonCancellable) { outbox.acknowledge(operation, commit?.taskId, commit?.archived ?: true) }
            return true
        } catch (failure: OpenVikingApiException) {
            withContext(NonCancellable) { outbox.fail(operation, failure) }
            return false
        } catch (failure: OpenVikingSecretsUnavailable) {
            // Operation decryption occurs before the HTTP call. Keep this known-unsent request
            // protected for recovery and surface the explicit encryption-unavailable UI state.
            withContext(NonCancellable) {
                outbox.fail(operation, OpenVikingApiException(OpenVikingErrorCode.PROTOCOL_ERROR))
            }
            throw failure
        } catch (failure: CancellationException) {
            withContext(NonCancellable) {
                outbox.fail(operation, OpenVikingApiException(OpenVikingErrorCode.CANCELLED, mayHaveReachedServer = true))
            }
            throw failure
        } catch (_: Exception) {
            // A local failure after HTTP success can cause a duplicate on retry.
            withContext(NonCancellable) {
                outbox.fail(operation, OpenVikingApiException(OpenVikingErrorCode.PROTOCOL_ERROR, mayHaveReachedServer = true))
            }
            return false
        }
    }

    private suspend fun recordReadFailure(connection: String, failure: OpenVikingApiException) {
        outbox.database.withTransaction {
            outbox.dao.syncState(connection)?.let {
                outbox.dao.updateSyncState(it.copy(lastError = failure.code.name,
                    pausedReason = if (failure.code == OpenVikingErrorCode.AUTH_FAILED) "AUTH_FAILED" else it.pausedReason))
            }
        }
    }

    companion object {
        private val locks = ConcurrentHashMap<String, Mutex>()
    }
}
