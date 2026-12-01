package io.github.mangi.eta.agent.proactive

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.data.model.ProactiveMessageMeta
import io.github.mangi.eta.data.model.ProactiveRunStatus
import io.github.mangi.eta.data.model.ProactiveTurnOrigin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

internal enum class ProactiveReviewStage { DIRECT, TRIAGE, REVIEW }

/** 两阶段只产生一个交付结果，复核失败时不会返回初筛正文。 */
internal object ProactiveDeliveryPipeline {
    private const val STAGE_LIMIT_MS = 180_000L

    sealed interface Outcome {
        data class Ready(val content: String, val meta: ProactiveMessageMeta, val forceQuiet: Boolean = false,
                         val quietSummary: String? = null) : Outcome
        data class Stopped(val status: ProactiveRunStatus, val summary: String) : Outcome
    }

    fun needsReview(request: AgentRuntimeWire.RunRequest, reviewer: AgentModelClient.ModelConfig?): Boolean =
        request.proactiveOrigin in setOf(ProactiveTurnOrigin.HEARTBEAT, ProactiveTurnOrigin.GOAL_CHECK) &&
            reviewer != null && !sameModel(request.config, reviewer)

    fun sameModel(first: AgentModelClient.ModelConfig, second: AgentModelClient.ModelConfig): Boolean =
        modelIdentity(first) == modelIdentity(second)

    private fun modelIdentity(config: AgentModelClient.ModelConfig) = with(config) {
        listOf(providerId, providerType, baseUrl.trim().trimEnd('/'), openAiEndpointMode, geminiEndpointMode,
            vertexProject, vertexLocation, model, effectiveReasoningEffort)
    }

    /** 复核与巡检共用来源及权限；仅替换模型路由、输入和运行标识。 */
    internal fun reviewRequest(first: AgentRuntimeWire.RunRequest, reviewer: AgentModelClient.ModelConfig, candidate: String) =
        first.copy(runId = "${first.runId}-review", proactiveStage = ProactiveReviewStage.REVIEW,
            config = reviewer.copy(terminalTools = false, subagentTools = false, deviceSensitiveActionTools = false,
                browserTools = first.config.browserTools, deviceDirectTools = first.config.deviceDirectTools,
                deviceSensitiveReadTools = first.config.deviceSensitiveReadTools),
            prompt = ProactivePromptBuilder.reviewInput(candidate))

    suspend fun run(
        request: AgentRuntimeWire.RunRequest,
        reviewer: AgentModelClient.ModelConfig?,
        budgetMs: Long,
        elapsed: () -> Long,
        onReviewStarted: suspend (AgentModelClient.ModelConfig) -> Unit,
        isTrackedAttention: suspend (String) -> Boolean = { true },
        invoke: suspend (AgentRuntimeWire.RunRequest) -> AgentRuntimeWire.RunResult,
    ): Outcome {
        val review = reviewer?.takeIf { needsReview(request, it) }
        val deadline = elapsed() + budgetMs
        val first = if (review == null) request else request.copy(proactiveStage = ProactiveReviewStage.TRIAGE)
        val triage = withTimeoutOrNull(if (review == null) budgetMs else minOf(budgetMs, STAGE_LIMIT_MS)) { invoke(first) }
            ?: return Outcome.Stopped(ProactiveRunStatus.TIMEOUT, "超过任务执行时限")
        if (!triage.ok) return Outcome.Stopped(ProactiveRunStatus.FAILED, triage.error?.take(300) ?: "模型未完成任务")
        val firstMeta = ProactiveFenceParser.parse(triage.content)
        if (review == null) return Outcome.Ready(triage.content, firstMeta)
        val (quiet, text) = ProactiveFenceParser.splitQuiet(ProactiveFenceParser.stripFences(triage.content))
        val hasAttention = firstMeta.goalUpdates.any { it.status == "attention" &&
            (request.proactiveOrigin != ProactiveTurnOrigin.GOAL_CHECK || it.goalId == request.proactiveSourceId) &&
            isTrackedAttention(it.goalId) }
        if (!hasAttention && (quiet || text.isBlank() && firstMeta.feed.isEmpty())) {
            return Outcome.Ready("", firstMeta.copy(feed = emptyList()), forceQuiet = true, quietSummary = "巡检无须提醒")
        }
        val remaining = (deadline - elapsed()).coerceAtMost(STAGE_LIMIT_MS)
        if (remaining <= 0) return Outcome.Stopped(ProactiveRunStatus.TIMEOUT, "主模型复核前已超过任务执行时限")
        onReviewStarted(review)
        val result = try {
            withTimeoutOrNull((deadline - elapsed()).coerceAtMost(STAGE_LIMIT_MS)) {
                invoke(reviewRequest(first, review, triage.content))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return Outcome.Stopped(ProactiveRunStatus.FAILED, "主模型复核失败")
        } ?: return Outcome.Stopped(ProactiveRunStatus.TIMEOUT, "主模型复核超时")
        if (!result.ok) return Outcome.Stopped(ProactiveRunStatus.FAILED, "主模型复核失败")
        val reviewed = ProactiveFenceParser.parse(result.content)
        val (veto, draft) = ProactiveFenceParser.splitQuiet(ProactiveFenceParser.stripFences(result.content))
        val silent = veto || draft.isBlank() && reviewed.feed.isEmpty() && reviewed.goalUpdates.isEmpty()
        val fallback = firstMeta.goalUpdates.filter { !silent || it.status != "attention" }
        val resolved = reviewed.copy(goalUpdates = (reviewed.goalUpdates + fallback).distinctBy { it.goalId })
        return Outcome.Ready(if (silent) "" else result.content, resolved,
            forceQuiet = silent, quietSummary = "主模型复核后静默拦截".takeIf { silent })
    }
}
