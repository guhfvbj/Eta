package io.github.mangi.eta.agent.memory.openviking

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PersistableBundle
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.OpenVikingSettings
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.OpenVikingCredentialState
import io.github.mangi.eta.data.repository.OpenVikingSecretStore
import io.github.mangi.eta.data.repository.OpenVikingSettingsRepository
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One persisted, network-constrained job; no override deadline can bypass connectivity.
 * Android may delay execution for quota/Doze. Manual Sync now remains an explicit foreground action. */
internal object OpenVikingSyncScheduler {
    const val JOB_ID = 1112
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val running = CopyOnWriteArraySet<OpenVikingCancellationSource>()
    fun register(source: OpenVikingCancellationSource): AutoCloseable {
        running.add(source)
        return AutoCloseable { running.remove(source) }
    }
    fun cancel(context: Context) {
        running.forEach(OpenVikingCancellationSource::cancel)
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
    }
    suspend fun observeSettings(context: Context) {
        combine(OpenVikingSettingsRepository.settingsFlow(), SettingsDataStore.memoryEnabledFlow()) { settings, enabled ->
            settings to enabled
        }.distinctUntilChanged().collect {
            cancel(context)
            request(context)
        }
    }

    fun request(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        scope.launch {
            try {
                refresh(app, force)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                warn(failure)
            }
        }
    }
    suspend fun refresh(context: Context, force: Boolean = false) = lock.withLock {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return@withLock
        val s = OpenVikingSettingsRepository.settings()
        val connection = runCatching { s.validate(); s.connectionId() }.getOrNull()
        if (!s.enabled || !AgentMemoryRepository.isEnabled() || connection == null ||
            OpenVikingSecretStore(context).credential(s.secretRevision) !is OpenVikingCredentialState.Available) {
            cancel(context); return@withLock
        }
        val now = System.currentTimeMillis()
        val due = nextDue(EtaDatabase.get(context), s, now, force)
        if (due == null) { scheduler.cancel(JOB_ID); return@withLock }
        scheduleIfNeeded(context, scheduler, connection, due, now, force, s.allowMeteredSync)
    }

    internal fun scheduleIfNeeded(
        context: Context,
        scheduler: JobScheduler,
        connection: String,
        due: Long,
        now: Long,
        force: Boolean,
        allowMeteredSync: Boolean,
    ) {
        val prior = scheduler.getPendingJob(JOB_ID)
        if (prior?.extras?.getString("connection") == connection &&
            prior.requiredNetwork?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == !allowMeteredSync &&
            prior.extras.getLong("due_at", Long.MAX_VALUE) <= due &&
            (!force || prior.extras.getBoolean("force"))) return
        val networkType = if (allowMeteredSync) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_UNMETERED
        val extras = PersistableBundle().apply {
            putString("connection", connection); putLong("due_at", due); putBoolean("force", force)
        }
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, OpenVikingSyncJobService::class.java))
            .setRequiredNetworkType(networkType).setMinimumLatency((due - now).coerceAtLeast(0))
            .setPersisted(true).setExtras(extras).setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build()
        if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) AndroidAgentLogger.warn("OpenViking sync scheduling unavailable")
    }

    internal suspend fun nextDue(db: EtaDatabase, s: OpenVikingSettings, now: Long, force: Boolean = false): Long? {
        val connection = s.connectionId() ?: return null
        val dao = db.openVikingDao()
        dao.deleteExpiredCaptureDrafts(connection, now)
        val state = dao.syncState(connection)
        if (state?.pausedReason != null) return null
        val ops = dao.activeOperations(connection)
        val availableAt = maxOf(now + 1_000, (state?.leaseUntil ?: 0) + 1_000)
        val candidates = ops.filter { it.state == "POLLING" }.map { maxOf(availableAt, it.nextAttemptAt) }.toMutableList()
        // Interrupted and legacy writes may be the only work left. Recover them under the next lease.
        if (ops.any { it.state == "SENDING" || it.state == "UNCERTAIN" }) candidates += availableAt
        // The coordinator processes retries in creation order and stops at the first one still backing off.
        ops.firstOrNull { it.state == "RETRY" }?.let {
            candidates += maxOf(availableAt, it.nextAttemptAt)
            return candidates.minOrNull()
        }
        val extracting = ops.filter { it.state == "POLLING" }.mapTo(mutableSetOf()) { it.sessionId }
        if (dao.hasPending(connection)) return availableAt
        for (session in dao.uncommittedSessions(connection)) {
            if (session.id in extracting) continue
            val closed = dao.cache(connection, "closed_epoch", "${session.localScopeKey}:${session.contextEpoch}") != null
            val plan = dao.commitStats(session.id, session.archivedSeq).commitPlan(session, s, now, force, closed) ?: continue
            candidates += maxOf(availableAt, plan.dueAt)
        }
        return candidates.minOrNull()
    }

    fun networkAllowed(context: Context, allowMeteredSync: Boolean): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (allowMeteredSync || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }
    private fun warn(failure: Throwable) = AndroidAgentLogger.warnThrottled("openviking_schedule") {
        "OpenViking scheduling unavailable: type=${failure.safeLogType()}"
    }
}
