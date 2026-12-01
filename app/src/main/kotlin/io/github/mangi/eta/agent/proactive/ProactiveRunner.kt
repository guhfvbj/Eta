package io.github.mangi.eta.agent.proactive

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.AgentRuntimeService
import io.github.mangi.eta.data.model.PersonalAssistantSession
import io.github.mangi.eta.data.model.PatrolModelMode
import io.github.mangi.eta.data.model.ProactiveMessageMeta
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import io.github.mangi.eta.data.model.ProactiveGoalStatus
import android.content.Context
import android.os.PowerManager
import androidx.room.withTransaction
import io.github.mangi.eta.agent.runtime.AgentExecutionService
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.ProactiveGoalEntity
import io.github.mangi.eta.data.db.ProactiveRunEntity
import io.github.mangi.eta.data.model.ProactiveRunStatus
import io.github.mangi.eta.data.model.ProactiveSettings
import io.github.mangi.eta.data.model.ProactiveTurnOrigin
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.model.RoutineMeta
import io.github.mangi.eta.data.repository.AssistantScheduleRepository
import io.github.mangi.eta.data.repository.ProactiveGoalRepository
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.data.repository.ProactiveRunRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 后台任务与交互会话分别执行，通过事务交付主动结果。 */
internal object ProactiveRunner {
    private const val TIMEOUT_MS = 360_000L
    private const val MAX_ACTIVE_CHECKS = 2
    private const val FEED_LABEL = "每日动态简报"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = ConcurrentHashMap<String, Execution>()
    private val activeCount = MutableStateFlow(0)

    private fun reserve(key: String, execution: Execution, requireIdle: Boolean = false): Boolean = synchronized(active) {
        if (requireIdle && (active.isNotEmpty() ||
                AgentRuntimeService.hasActiveConversationRun(PersonalAssistantSession.CONVERSATION_ID))
        ) return@synchronized false
        if (!hasCapacity() || active.putIfAbsent(key, execution) != null) return@synchronized false
        activeCount.value = active.size
        true
    }

    private fun release(context: Context, key: String, execution: Execution) {
        synchronized(active) {
            if (!active.remove(key, execution)) return
            activeCount.value = active.size
        }
        requestScheduleReconciliation(context)
    }

    internal fun requestScheduleReconciliation(context: Context) {
        val app = context.applicationContext
        scope.launch {
            runCatching { ProactiveAlarmScheduler.reconcile(app) }
                .onFailure { AndroidAgentLogger.warn("Proactive reschedule failed: type=${it.javaClass.simpleName}") }
        }
    }
    private val startup = Mutex()
    private var recovered = false

    private data class Execution(val runId: String, val job: Job)
    internal data class Result(val status: ProactiveRunStatus, val summary: String, val notified: Boolean = false)

    internal suspend fun recover(context: Context): Unit = startup.withLock {
        if (!recovered) {
            ProactiveRunRepository.recoverInterrupted(context)
            recovered = true
        }
    }

    suspend fun runFeedNow(context: Context): String? = launch(context, ProactiveTurnOrigin.FEED, "feed", FEED_LABEL)

    suspend fun runHeartbeatNow(context: Context): String? =
        launch(context, ProactiveTurnOrigin.HEARTBEAT, "heartbeat", context.getString(R.string.assistant_heartbeat_title))

    internal suspend fun scheduledHeartbeat(
        context: Context, due: Long, source: HeartbeatWakeSource,
        morningDate: String? = null, notificationWindowSince: Long? = null,
    ): String? =
        launch(context, ProactiveTurnOrigin.HEARTBEAT, "heartbeat",
            context.getString(R.string.assistant_heartbeat_title), scheduledAt = due, wakeSource = source,
            morningDate = morningDate, notificationWindowSince = notificationWindowSince)

    suspend fun checkGoalNow(context: Context, goalId: String): String? {
        val goal = ProactiveGoalRepository.get(goalId, context)?.takeIf { it.enabled && ProactiveGoalStatus.schedules(it.status) } ?: return null
        return launch(context, ProactiveTurnOrigin.GOAL_CHECK, goal.id, goal.title, goal)
    }

    internal suspend fun scheduledFeed(context: Context, due: Long): String? =
        launch(context, ProactiveTurnOrigin.FEED, "feed", FEED_LABEL, scheduledAt = due)

    internal suspend fun scheduledGoal(context: Context, goal: ProactiveGoalEntity): String? =
        launch(context, ProactiveTurnOrigin.GOAL_CHECK, goal.id, goal.title, goal, goal.nextCheckAt)

    internal fun hasActiveChecks() = active.isNotEmpty()

    internal fun hasCapacity() = active.size < MAX_ACTIVE_CHECKS

    internal fun isActive(origin: ProactiveTurnOrigin, sourceId: String) = active.containsKey("${origin.wireValue}:$sourceId")

    internal fun morningRunId(date: String) = "heartbeat-morning-$date"

    fun cancel(runId: String): Boolean {
        val execution = active.values.firstOrNull { it.runId == runId } ?: return false
        execution.job.cancel()
        return true
    }

    private suspend fun launch(
        context: Context, origin: ProactiveTurnOrigin, sourceId: String, label: String,
        goal: ProactiveGoalEntity? = null, scheduledAt: Long? = null,
        wakeSource: HeartbeatWakeSource = HeartbeatWakeSource.MANUAL,
        morningDate: String? = null, notificationWindowSince: Long? = null,
    ): String? {
        val app = context.applicationContext
        recover(app)
        val settings = RuntimeConfigRepository.proactiveSettings()
        if (!settings.enabled || origin == ProactiveTurnOrigin.FEED && scheduledAt != null && !settings.feedEnabled) return null
        val automatic = scheduledAt != null
        val now = System.currentTimeMillis()
        if (automatic && ProactiveScheduleCalculator.isQuiet(now, settings)) return null
        val key = "${origin.wireValue}:$sourceId"
        val heartbeat = origin == ProactiveTurnOrigin.HEARTBEAT
        val automaticHeartbeat = heartbeat && automatic
        if (automaticHeartbeat && (!wakeSource.enabled(settings) || automaticHeartbeatBlocked(app, now))) return null
        val prefs = AssistantScheduleRepository.preferences(app)
        if (wakeSource == HeartbeatWakeSource.MORNING_FIRST_WAVE &&
            (morningDate == null || prefs.getString("morning_first_wave_date", null) == morningDate)
        ) return null
        val runId = when {
            morningDate != null -> morningRunId(morningDate)
            automatic && (origin == ProactiveTurnOrigin.FEED || heartbeat) -> "${origin.wireValue}-alarm-$scheduledAt"
            else -> "${origin.wireValue}-${UUID.randomUUID()}"
        }
        val run = ProactiveRunEntity(runId, origin.wireValue, sourceId, label,
            status = ProactiveRunStatus.RUNNING.wireValue, startedAt = System.currentTimeMillis())
        val lease = "proactive:$runId"
        if (ProactiveRunRepository.get(runId, app) != null) return null
        val preflightComplete = CompletableDeferred<Unit>()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var leased = false
            var wakeLock: PowerManager.WakeLock? = null
            try {
                if (automatic && ProactiveScheduleCalculator.isQuiet(System.currentTimeMillis(), settings)) return@launch
                if (heartbeat) {
                    prefs.edit().putLong("heartbeat_last_start_at", run.startedAt).apply {
                        if (morningDate != null) putString("morning_first_wave_date", morningDate)
                    }.apply()
                }
                val delta = if (heartbeat) {
                    val checkpoint = ProactivePatrolSnapshot.checkpoint(prefs, run.startedAt)
                    val snapshot = ProactivePatrolSnapshot.collect(app, run.startedAt, checkpoint, wakeSource,
                        notificationWindowSince, settings.patrolNotificationsEnabled)
                    if (snapshot.shouldSkip(settings.localPrecheckEnabled, checkpoint)) {
                        finish(app, run.copy(modelLabel = app.getString(R.string.assistant_precheck_model_label)),
                            origin, settings, ProactiveRunStatus.QUIET, app.getString(R.string.assistant_precheck_skipped))
                        ProactivePatrolSnapshot.recordCompletion(prefs, snapshot, System.currentTimeMillis(), fullPatrol = false)
                        return@launch
                    }
                    snapshot
                } else null
                if (automatic && ProactiveScheduleCalculator.isQuiet(System.currentTimeMillis(), settings)) return@launch
                val job = checkNotNull(currentCoroutineContext()[Job])
                leased = AgentExecutionService.acquire(app, lease) { job.cancel() }
                if (!leased) {
                    finish(app, run, origin, settings, ProactiveRunStatus.FAILED, "系统未允许启动后台执行服务")
                    return@launch
                }
                wakeLock = acquireWakeLock(app)
                preflightComplete.complete(Unit)
                val permissions = io.github.mangi.eta.agent.runtime.AgentRuntimePolicy.permissions(
                    io.github.mangi.eta.config.Prefs.localAgentPreferences(),
                )
                fun restricted(base: AgentModelClient.ModelConfig) = base.copy(
                    terminalTools = false, browserTools = permissions.browserTools,
                    deviceDirectTools = permissions.deviceDirectTools,
                    deviceSensitiveReadTools = permissions.deviceSensitiveReadTools,
                    deviceSensitiveActionTools = false, subagentTools = false,
                )
                val config = RuntimeConfigRepository.proactiveModelConfigFor(origin, goal?.modelId,
                    ReasoningEffort.fromWireValue(goal?.reasoningEffort), settings)?.let(::restricted)
                if (config == null) {
                    finish(app, run, origin, settings, ProactiveRunStatus.FAILED, "没有可用的助理模型")
                    return@launch
                }
                val reviewer = if (settings.patrolModelMode == PatrolModelMode.DUAL_MODEL &&
                    (heartbeat || origin == ProactiveTurnOrigin.GOAL_CHECK)
                ) RuntimeConfigRepository.proactiveModelConfigFor(ProactiveTurnOrigin.HUMAN, settings = settings)?.let(::restricted)
                else null
                val request = AgentRuntimeWire.RunRequest(
                    runId = runId, prompt = ProactivePromptBuilder.trigger(origin, label, goal, wakeSource.takeIf { heartbeat }),
                    config = config, images = emptyList(), proactiveOrigin = origin, proactiveSourceId = sourceId,
                    patrolWatermarkAt = delta?.completedAt, patrolDeltaJson = delta?.toPromptJson().orEmpty(),
                    morningPatrol = wakeSource == HeartbeatWakeSource.MORNING_FIRST_WAVE,
                )
                val budget = if (automatic) ProactiveScheduleCalculator.awakeBudget(
                    System.currentTimeMillis(), TIMEOUT_MS, RuntimeConfigRepository.proactiveSettings(),
                ) else TIMEOUT_MS
                if (budget <= 0) return@launch
                val result = execute(app, run.copy(modelLabel = modelLabel(config)), origin, settings, request, budget,
                    allowQuiet = true, reviewer = reviewer, automaticHeartbeat = automaticHeartbeat, automatic = automatic)
                if (delta != null && (result.status == ProactiveRunStatus.DELIVERED || result.status == ProactiveRunStatus.QUIET)) {
                    ProactivePatrolSnapshot.recordCompletion(prefs, delta, System.currentTimeMillis(), fullPatrol = true)
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    val saved = ProactiveRunRepository.get(runId, app)
                    if (saved == null || saved.status == ProactiveRunStatus.RUNNING.wireValue) {
                        finish(app, saved ?: run, origin, settings, ProactiveRunStatus.CANCELLED, "运行已取消")
                    }
                }
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("Proactive run failed: type=${failure.javaClass.simpleName}")
                val saved = ProactiveRunRepository.get(runId, app)
                if (saved == null || saved.status == ProactiveRunStatus.RUNNING.wireValue) {
                    finish(app, saved ?: run, origin, settings, ProactiveRunStatus.FAILED, "助理任务运行失败")
                }
            } finally {
                if (leased) AgentExecutionService.release(lease)
                runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            }
        }
        val execution = Execution(runId, job)
        val reserved = reserve(key, execution, requireIdle = automaticHeartbeat && settings.heartbeatSkipWhenBusy)
        if (!reserved) {
            job.cancel()
            return null
        }
        job.invokeOnCompletion {
            release(app, key, execution)
            preflightComplete.complete(Unit)
        }
        job.start()
        // 闹钟的 goAsync 租期覆盖本地预检，直到执行服务接手或本地静默已写入。
        preflightComplete.await()
        return runId
    }

    /** 例程已在定时任务执行器中取得前台租约和唤醒锁。 */
    suspend fun executeRoutine(
        context: Context, run: ProactiveRunEntity, request: AgentRuntimeWire.RunRequest,
        timeoutMs: Long, allowQuiet: Boolean, silent: Boolean,
    ): Result {
        recover(context)
        val settings = RuntimeConfigRepository.proactiveSettings()
        if (!settings.enabled) return finish(context, run, ProactiveTurnOrigin.ROUTINE, settings,
            ProactiveRunStatus.QUIET, "主动助理已关闭")
        val key = "routine:${checkNotNull(run.sourceId)}"
        val execution = Execution(run.id, checkNotNull(currentCoroutineContext()[Job]))
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        try {
            val reserved = withTimeoutOrNull(timeoutMs) {
                while (!reserve(key, execution)) activeCount.first { hasCapacity() && !active.containsKey(key) }
                true
            } == true
            if (!reserved) return finish(context, run, ProactiveTurnOrigin.ROUTINE, settings,
                ProactiveRunStatus.TIMEOUT, "等待主动任务执行位置超时")
            return execute(context, run, ProactiveTurnOrigin.ROUTINE, settings, request,
                (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(1), allowQuiet, silent)
        } finally {
            release(context, key, execution)
        }
    }

    private suspend fun execute(
        context: Context, run: ProactiveRunEntity, origin: ProactiveTurnOrigin, settings: ProactiveSettings,
        request: AgentRuntimeWire.RunRequest, timeoutMs: Long, allowQuiet: Boolean, silent: Boolean = false,
        reviewer: AgentModelClient.ModelConfig? = null, automaticHeartbeat: Boolean = false, automatic: Boolean = false,
    ): Result {
        var currentRun = run
        ProactiveRunRepository.save(currentRun, context)
        val client = AgentRuntimeClient(context, AndroidAgentLogger)
        try {
            val response = ProactiveDeliveryPipeline.run(request, reviewer, timeoutMs, android.os.SystemClock::elapsedRealtime,
                onReviewStarted = { model ->
                    val first = modelLabel(request.config)
                    val next = modelLabel(model)
                    val route = if (first == next) "$first (${request.config.effectiveReasoningEffort.wireValue}) → $next (${model.effectiveReasoningEffort.wireValue})"
                        else "$first → $next"
                    currentRun = currentRun.copy(modelLabel = route)
                    ProactiveRunRepository.save(currentRun, context)
                },
                isTrackedAttention = { id ->
                    ProactiveGoalRepository.get(id, context)?.let { it.enabled && ProactiveGoalStatus.schedules(it.status) } == true
                },
            ) { stage ->
                if (automatic || settings.patrolNotificationsEnabled && origin != ProactiveTurnOrigin.ROUTINE) {
                    val live = RuntimeConfigRepository.proactiveSettings()
                    if (automatic && ProactiveScheduleCalculator.isQuiet(System.currentTimeMillis(), live))
                        return@run AgentRuntimeWire.RunResult(stage.runId, false, "", error = "已进入安静时段")
                    if (origin != ProactiveTurnOrigin.ROUTINE && settings.patrolNotificationsEnabled && !live.patrolNotificationsEnabled)
                        return@run AgentRuntimeWire.RunResult(stage.runId, false, "", error = "系统通知巡检已关闭")
                }
                try {
                    runInterruptible { client.run(stage) { } }
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) { runCatching { client.cancelRun(stage.runId) } }
                    throw cancelled
                }
            }
            if (response is ProactiveDeliveryPipeline.Outcome.Stopped) {
                return finish(context, currentRun, origin, settings, response.status, response.summary)
            }
            check(response is ProactiveDeliveryPipeline.Outcome.Ready)
            val report = if (origin == ProactiveTurnOrigin.ROUTINE)
                io.github.mangi.eta.agent.scheduler.ScheduledTaskRunReportRegistry.consume(run.id) else null
            val noChange = report?.outcome ==
                io.github.mangi.eta.agent.scheduler.ScheduledTaskReportedOutcome.Outcome.NO_CHANGE
            val (quiet, responseText) = ProactiveFenceParser.splitQuiet(ProactiveFenceParser.stripFences(response.content))
            val text = if (responseText.isBlank() && report != null && !noChange && (!allowQuiet || !quiet)) report.summary.take(1200) else responseText
            val now = System.currentTimeMillis()
            val database = EtaDatabase.get(context)
            val liveSettings = RuntimeConfigRepository.proactiveSettings()
            if (origin != ProactiveTurnOrigin.ROUTINE && settings.patrolNotificationsEnabled && !liveSettings.patrolNotificationsEnabled) {
                return finish(context, currentRun, origin, liveSettings, ProactiveRunStatus.CANCELLED, "系统通知巡检已关闭")
            }
            if (automatic && ProactiveScheduleCalculator.isQuiet(now, liveSettings)) {
                return finish(context, currentRun, origin, liveSettings, ProactiveRunStatus.TIMEOUT, "已进入安静时段")
            }
            val event = commitDelivery(database, currentRun, origin, liveSettings, response, text,
                quiet = quiet, allowQuiet = allowQuiet, silent = silent, noChange = noChange, now = now,
                automaticHeartbeat = automaticHeartbeat,
                chatCooldown = { automaticHeartbeatBlocked(context, now) },
                lastHumanAt = { AssistantScheduleRepository.lastAssistantHumanActivity(context) })
            if (event == null) {
                val committed = ProactiveRunRepository.get(run.id, context)
                val status = if (committed?.status == ProactiveRunStatus.DELIVERED.wireValue) ProactiveRunStatus.DELIVERED
                    else ProactiveRunStatus.QUIET
                return Result(status, committed?.summary.orEmpty())
            }
            withContext(NonCancellable) { ProactiveMainSessionMerger.publish(context, event) }
            val summary = ProactiveRunRepository.get(run.id, context)?.summary.orEmpty()
            val notified = !ProactiveScheduleCalculator.isQuiet(now, liveSettings) &&
                ProactiveNotificationManager.deliver(context, event, origin, run.label, summary)
            return Result(ProactiveRunStatus.DELIVERED, summary, notified)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (ProactiveRunRepository.get(run.id, context)?.status == ProactiveRunStatus.RUNNING.wireValue) {
                    finish(context, currentRun, origin, settings, ProactiveRunStatus.CANCELLED, "运行已取消")
                }
            }
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("Proactive runtime failed: type=${failure.javaClass.simpleName}")
            val saved = ProactiveRunRepository.get(run.id, context)
            if (saved != null && saved.status != ProactiveRunStatus.RUNNING.wireValue) {
                return Result(ProactiveRunStatus.entries.first { it.wireValue == saved.status }, saved.summary)
            }
            return finish(context, currentRun, origin, settings, ProactiveRunStatus.FAILED, "助理任务运行失败")
        }
    }

    internal suspend fun commitDelivery(
        database: EtaDatabase, run: ProactiveRunEntity, origin: ProactiveTurnOrigin, settings: ProactiveSettings,
        response: ProactiveDeliveryPipeline.Outcome.Ready, text: String, quiet: Boolean, allowQuiet: Boolean,
        silent: Boolean, noChange: Boolean, now: Long, automaticHeartbeat: Boolean = false,
        chatCooldown: () -> Boolean = { false }, lastHumanAt: () -> Long = { 0L },
    ): ProactiveMergeEvent? = database.withTransaction {
        val dao = database.proactiveDao()
        val activeGoal = if (origin == ProactiveTurnOrigin.GOAL_CHECK && run.sourceId != null)
            dao.goal(run.sourceId)?.let { it.enabled && ProactiveGoalStatus.schedules(it.status) } == true else true
        if (!settings.enabled || !activeGoal) {
            dao.saveRun(run.copy(status = ProactiveRunStatus.QUIET.wireValue,
                summary = "任务在执行期间已停用", finishedAt = now))
            return@withTransaction null
        }
        val newAttention = automaticHeartbeat && response.meta.goalUpdates.any { card ->
            card.status == "attention" && dao.goal(card.goalId)?.let { goal ->
                goal.enabled && ProactiveGoalStatus.schedules(goal.status) &&
                    (goal.status != ProactiveGoalStatus.ATTENTION || goal.progress != card.progress ||
                        ProactiveCadence.fingerprint(goal.lastNote.orEmpty()) != ProactiveCadence.fingerprint(card.note))
            } == true
        }
        val cards = ProactiveTurnPostProcessor.processParsed(database, settings, run.id, response.meta, origin, run.sourceId, now)
        val meta = if (origin == ProactiveTurnOrigin.ROUTINE) cards.copy(routine =
            RoutineMeta(checkNotNull(run.sourceId), run.label)) else cards
        advanceGoal(database, origin, run.sourceId, now, settings, ProactiveRunStatus.DELIVERED)
        val suppressAck = quiet && (origin != ProactiveTurnOrigin.HEARTBEAT || text.isBlank() && meta.feed.isEmpty())
        val cooldown = automaticHeartbeat && chatCooldown()
        val duplicate = automaticHeartbeat && !response.forceQuiet && !cooldown &&
            ProactiveCadence.isDuplicate(ProactiveMainSessionMerger.summary(text, meta).take(300),
                dao.recentDeliveries(PersonalAssistantSession.CONVERSATION_ID, now - ProactiveCadence.DEDUP_WINDOW_MS,
                    now, unansweredOnly = true, limit = 200),
                now, lastHumanAt(), newAttention, manual = false)
        if (response.forceQuiet || cooldown || duplicate ||
            shouldSuppressDelivery(text, meta, suppressAck || noChange, allowQuiet, silent)) {
            val summary = response.quietSummary ?: when {
                cooldown -> "用户正在对话或刚发送消息，已静默"
                duplicate -> "与近期已提醒内容重复，已静默去重"
                else -> ProactiveMainSessionMerger.summary(text, cards).take(300)
            }
            dao.saveRun(run.copy(status = ProactiveRunStatus.QUIET.wireValue,
                summary = summary, finishedAt = now))
            null
        } else {
            ProactiveMainSessionMerger.append(database, run, text, meta, now)
        }
    }

    private suspend fun finish(
        context: Context, run: ProactiveRunEntity, origin: ProactiveTurnOrigin, settings: ProactiveSettings,
        status: ProactiveRunStatus, summary: String,
    ): Result {
        val now = System.currentTimeMillis()
        val database = EtaDatabase.get(context)
        return database.withTransaction {
            val saved = ProactiveRunRepository.get(run.id, context)
            if (saved != null && saved.status != ProactiveRunStatus.RUNNING.wireValue) {
                return@withTransaction Result(ProactiveRunStatus.entries.first { it.wireValue == saved.status }, saved.summary)
            }
            advanceGoal(database, origin, run.sourceId, now, settings, status)
            ProactiveRunRepository.save(run.copy(status = status.wireValue, summary = summary.take(300), finishedAt = now), context)
            Result(status, summary.take(300))
        }
    }

    internal fun shouldSuppressDelivery(
        text: String, meta: ProactiveMessageMeta, quiet: Boolean, allowQuiet: Boolean, silent: Boolean,
    ): Boolean {
        if (meta.goalUpdates.any { it.status == ProactiveGoalStatus.ATTENTION }) return false
        return silent || allowQuiet && quiet || text.isBlank() && meta.goalUpdates.isEmpty() && meta.feed.isEmpty()
    }

    private suspend fun advanceGoal(
        database: EtaDatabase, origin: ProactiveTurnOrigin, goalId: String?, now: Long, settings: ProactiveSettings,
        status: ProactiveRunStatus,
    ) {
        if (origin != ProactiveTurnOrigin.GOAL_CHECK || goalId == null) return
        val dao = database.proactiveDao()
        val goal = dao.goal(goalId) ?: return
        val checked = status == ProactiveRunStatus.DELIVERED || status == ProactiveRunStatus.QUIET
        val nextCheck = ProactiveScheduleCalculator.afterGoalRun(now, goal, settings, status)
        dao.saveGoal(goal.copy(lastCheckedAt = if (checked) now else goal.lastCheckedAt, nextCheckAt = nextCheck, updatedAt = now))
    }

    internal fun automaticHeartbeatBlocked(context: Context, now: Long): Boolean =
        AgentRuntimeService.hasActiveConversationRun(PersonalAssistantSession.CONVERSATION_ID) ||
            ProactiveCadence.chatCooldownUntil(now, AssistantScheduleRepository.lastAssistantHumanActivity(context)) != null

    private fun modelLabel(config: AgentModelClient.ModelConfig): String =
        listOf(config.providerName, config.modelDisplayName.ifBlank { config.model }).filter(String::isNotBlank).joinToString(" / ")

    private fun acquireWakeLock(context: Context): PowerManager.WakeLock? = runCatching {
        context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Eta:ProactiveRun")?.apply {
                setReferenceCounted(false)
                acquire(TIMEOUT_MS + 30_000)
            }
    }.getOrNull()
}
