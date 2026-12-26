package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolGroup
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelRetry
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent

/** 管理可替换的模型上下文；持久快照先提交，运行 transcript 始终追加。 */
internal class AgentContextSession(
    private val config: AgentModelClient.ModelConfig,
    private val messages: MutableList<AgentMessage>,
    systemCount: Int,
    private val operationId: String,
    private val provider: AgentProviderClient,
    private val runController: AgentRunController,
    private val onEvent: (AgentEvent) -> Unit,
    private val onContextSnapshot: (AgentContextSnapshot) -> Unit,
    private val transcriptSize: () -> Int = { 0 },
    private val roleplay: Boolean = false,
    private val mainToolsProvider: () -> List<AgentToolDefinition> = ::emptyList,
    private val mainSessionId: String = operationId,
    private val messageProjector: (List<AgentMessage>) -> List<AgentMessage> = AssistantScreenContextProjection::project,
    private val enableCacheReuse: Boolean = false,
    private val subagentsDigestProvider: (() -> String)? = null,
    private val systemCountProvider: () -> Int = { systemCount },
    initialTokenBaseline: AgentContextTokenBaseline? = null,
    private val dynamicToolGroups: List<AgentToolGroup> = emptyList(),
    private val preserveOpenedToolGroups: Boolean = false,
    private val summaryRetry: AgentModelRetry = AgentContextSummarizer.defaultRetry(),
    private val prefixProjector: ((List<AgentMessage>, Int) -> List<AgentMessage>)? = null,
) {
    private val systemCount: Int get() = systemCountProvider()
    private val contextWindow = config.knownContextWindow
    private var baseline = initialTokenBaseline
    // 手动压缩可能发生在 prepareRequest 之前；它也必须计入主请求的工具 schema。
    private var tools = mainToolsProvider()
    private var requestBaseline: AgentContextTokenBaseline? = null
    private var requestLocalTokens: Int? = null
    private var noProgressCount = initialTokenBaseline?.compactionNoProgressCount?.coerceIn(0, 8) ?: 0
    private var cooldownRemaining = initialTokenBaseline?.compactionCooldownRemaining?.coerceIn(0, 64) ?: 0
    private var consumedSupplementCount = 0
    private var consumedUserTurns = messages.drop(systemCount).sumOf { message ->
        when (message) {
            is AgentMessage.User -> if (message.isHuman) 1 else 0
            is AgentMessage.Assistant -> message.summaryMeta?.compactedUserTurns ?: 0
            else -> 0
        }
    }
    private var committedSnapshot: AgentContextSnapshot? = null
    private var committedEncoding: String? = null

    fun snapshot(): AgentContextSnapshot? = committedSnapshot

    fun prepareRequest(roundTools: List<AgentToolDefinition>) {
        tools = roundTools
        requestBaseline = null
        requestLocalTokens = null
    }

    fun captureRequest() {
        val captured = tokenBaseline(messages)
        requestBaseline = captured
        requestLocalTokens = AgentTokenEstimator.bounded(captured.prefixTokens.toLong() +
            AgentTokenEstimator.messages(durableHistory(messages)))
    }

    fun effectiveTokens(): Int = tokenBaseline(messages).lastContextTokens

    /** Called only after a complete, validated provider round, never for failed attempts. */
    fun observeInputTokens(tokens: Int?) {
        if (tokens == null || tokens < 0) return
        val captured = requestBaseline ?: tokenBaseline(messages)
        val local = requestLocalTokens ?: AgentTokenEstimator.bounded(captured.prefixTokens.toLong() +
            AgentTokenEstimator.messages(durableHistory(messages)))
        val ratio = tokens.toDouble() / local.coerceAtLeast(1)
        // 旧版本系数的观测值不可比，直接采用本次真实比例，避免升级后先低估一轮。
        val scale = (if (captured.estimatorVersion >= AgentTokenEstimator.VERSION) {
            (captured.boundedEstimateScale + ratio) / 2
        } else ratio).coerceIn(0.1, 2.0)
        baseline = captured.copy(lastContextTokens = tokens, estimateScale = scale)
    }

    fun supplementAppended(human: Boolean) {
        if (human) consumedUserTurns++
        consumedSupplementCount++
    }

    /** Also used on cancellation/failure: never invoke the provider or check cancellation here. */
    fun checkpoint() {
        val snapshot = createSnapshot(messages)
        val encoded = snapshot.encode()
        // Keep a safe terminal snapshot even if durable I/O fails. Compaction itself remains atomic.
        committedSnapshot = snapshot
        saveContext(snapshot, encoded)
    }

    private fun saveContext(snapshot: AgentContextSnapshot, encoded: String) {
        if (encoded == committedEncoding) return
        onContextSnapshot(snapshot)
        // Failed persistence must remain retryable, even when the in-memory snapshot is current.
        committedEncoding = encoded
    }

    private fun estimateScale(): Double =
        baseline?.takeIf { it.estimatorVersion >= AgentTokenEstimator.VERSION &&
            it.modelKey == AgentTokenEstimator.modelKey(config) }
            ?.boundedEstimateScale ?: 1.0

    private fun tokenBaseline(candidate: List<AgentMessage>, reuseUsageAnchor: Boolean = true): AgentContextTokenBaseline {
        val history = durableHistory(candidate)
        val localHistory = AgentTokenEstimator.messages(history)
        val projected = messageProjector(candidate)
        val localRequest = AgentTokenEstimator.live(projected)
        val prefix = AgentTokenEstimator.bounded((localRequest.toLong() - localHistory).coerceAtLeast(0) +
            AgentTokenEstimator.tools(tools))
        val known = baseline?.takeIf { reuseUsageAnchor && it.matches(history, config) }
        // 估算权重、模型或窗口变更后旧校准系数不再适用，从 1.0 重新学习。
        val scale = estimateScale()
        // 老库的 prefixTokens 使用双倍中文权重，不能把估算算法差异误当作提示词删除。
        val comparablePrefix = if (known != null && known.estimatorVersion < AgentTokenEstimator.VERSION) {
            AgentTokenEstimator.bounded((AgentTokenEstimator.live(projected, legacy = true).toLong() -
                AgentTokenEstimator.messages(history, legacy = true)).coerceAtLeast(0) + AgentTokenEstimator.tools(tools, legacy = true))
        } else prefix
        val tokens = if (known == null) ((prefix.toLong() + localHistory) * scale).toLong() else {
            known.lastContextTokens.toLong() + (comparablePrefix - known.prefixTokens) +
                AgentTokenEstimator.messages(history.drop(known.messageCount))
        }
        return AgentContextTokenBaseline(AgentTokenEstimator.bounded(tokens), history.size,
            AgentTokenEstimator.fingerprint(history), prefix, AgentTokenEstimator.modelKey(config),
            scale, noProgressCount, cooldownRemaining, estimatorVersion = AgentTokenEstimator.VERSION)
    }

    /** 与 tokenBaseline 的未校准本地成本相同，候选评估不改变 usage 锚点/会话状态。 */
    private fun candidateTokens(candidate: List<AgentMessage>): Int = AgentTokenEstimator.bounded(
        maxOf(AgentTokenEstimator.live(messageProjector(candidate)),
            AgentTokenEstimator.messages(durableHistory(candidate))).toLong() + AgentTokenEstimator.tools(tools),
    )

    private fun createSnapshot(candidate: List<AgentMessage>): AgentContextSnapshot {
        val history = AgentToolBatchRecovery.completeInterrupted(durableHistory(candidate))
        val tokens = tokenBaseline(candidate)
        return AgentContextSnapshot(
            operationId = operationId,
            messages = history,
            coveredUserTurns = history.sumOf { it.compactedUserTurns },
            consumedUserTurns = consumedUserTurns,
            consumedSupplementCount = consumedSupplementCount,
            consumedTranscriptMessages = transcriptSize(),
            // Interrupted tool closures are synthetic; include their cost in the saved baseline.
            tokenBaseline = tokens.copy(messageCount = history.size,
                fingerprint = AgentTokenEstimator.fingerprint(history),
                lastContextTokens = AgentTokenEstimator.bounded(tokens.lastContextTokens.toLong() +
                    (AgentTokenEstimator.messages(history) - AgentTokenEstimator.messages(durableHistory(candidate))).coerceAtLeast(0))),
        )
    }

    fun compact(force: Boolean = false, final: Boolean = false, retainRecentTail: Boolean = true) {
        val before = effectiveTokens()
        val signed = SignedToolContext.hasPendingResponse(messages)
        if (force && signed) throw SignedToolContext.compactionFailure(messages)
        val underPressure = contextWindow != null && before.toLong() * 100 >= contextWindow.toLong() * TRIGGER_PERCENT
        if (!force && (signed || !config.autoCompactionEnabled || !underPressure || cooldownRemaining > 0)) {
            if (!signed && config.autoCompactionEnabled && underPressure && cooldownRemaining > 0) cooldownRemaining--
            try {
                checkpoint()
            } catch (failure: Exception) {
                runController.throwIfCancelled()
                if (!final) throw failure
                committedSnapshot = createSnapshot(messages)
                onEvent(AgentEvent.ContextCompaction(
                    operationId, AgentEvent.ContextCompaction.PHASE_FAILED, before,
                    reasonCode = "CONTEXT_CHECKPOINT_FAILED",
                ))
            }
            return
        }
        val operation = java.util.UUID.randomUUID().toString()
        try {
            val folded = if (!force && underPressure) pruneToolOutputs() else null
            if (folded != null && contextWindow != null &&
                folded.second.lastContextTokens <= AgentContextCompactor.windowTargetTokens(contextWindow)
            ) {
                commitCandidate(folded.first, folded.second, madeProgress = true)
                return
            }
            onEvent(AgentEvent.ContextCompaction(operation, AgentEvent.ContextCompaction.PHASE_STARTED, before))
            val mainTools = mainToolsProvider()
            val compactor = AgentContextCompactor(config, provider, runController, roleplay = roleplay,
                mainTools = mainTools, mainSessionId = mainSessionId,
                candidateTokens = ::candidateTokens,
                dynamicToolGroups = dynamicToolGroups,
                preserveOpenedToolGroups = preserveOpenedToolGroups,
                messageProjector = messageProjector, enableCacheReuse = enableCacheReuse,
                summaryRetry = summaryRetry,
                estimateScale = estimateScale(),
                forced = force,
                prefixProjector = prefixProjector,
                subagentsDigestProvider = subagentsDigestProvider,
                historyToolAvailable = (tools + mainTools).any { it.name == AgentConversationToolCatalog.READ_HISTORY })
            val outcome = compactor.compactWithOutcome(
                messages, systemCount, retainRecentTail = retainRecentTail,
            )
            runController.throwIfCancelled()
            val candidate = outcome.messages.map { message ->
                val meta = (message as? AgentMessage.Assistant)?.summaryMeta
                if (message is AgentMessage.Assistant && meta != null && meta.archiveId == outcome.archiveId) {
                    message.copy(summaryMeta = meta.copy(epochId = operation))
                } else message
            }
            // The summary changes the history prefix, so only its learned scale carries forward.
            val nextBaseline = tokenBaseline(candidate, reuseUsageAnchor = false)
            commitCandidate(candidate, nextBaseline, madeProgress = nextBaseline.lastContextTokens <= before * 0.95)
            onEvent(AgentEvent.ContextCompaction(operation, AgentEvent.ContextCompaction.PHASE_COMPLETED, before,
                usage = outcome.usage, archiveId = outcome.archiveId,
                summaryText = outcome.summaryText, coveredUserTurns = outcome.coveredUserTurns))
        } catch (failure: Exception) {
            runController.throwIfCancelled()
            val modelFailure = failure as? AgentModelFailure
            onEvent(AgentEvent.ContextCompaction(
                operation, AgentEvent.ContextCompaction.PHASE_FAILED, before,
                reasonCode = modelFailure?.code ?: "CONTEXT_SUMMARY_FAILED",
                errorDetail = modelFailure?.message.orEmpty(),
            ))
            if (failure is AgentModelFailure && failure.code in setOf("CONTEXT_NO_REDUCTION", "CONTEXT_NOT_COMPACTABLE")) {
                recordNoProgress()
                checkpoint()
                if (!force) return
            }
            if (!final) throw failure
            committedSnapshot = createSnapshot(messages)
        }
    }

    /** Only commit folding when it meets the target. A summary uses the original prefix and recent exchanges. */
    private fun pruneToolOutputs(): Pair<List<AgentMessage>, AgentContextTokenBaseline>? {
        runController.throwIfCancelled()
        val candidate = messages.toMutableList()
        val folded = AgentToolOutputFolder.fold(candidate, systemCount, contextWindow)
        if (folded.changedMessages == 0) return null
        runController.throwIfCancelled()
        val previous = tokenBaseline(messages)
        val history = durableHistory(candidate)
        val candidatePrefix = tokenBaseline(candidate).prefixTokens
        val savedTokens = (AgentTokenEstimator.live(messageProjector(messages)) -
            AgentTokenEstimator.live(messageProjector(candidate))).coerceAtLeast(0)
        // Preserve the server usage anchor and subtract only calibrated local savings.
        return candidate to previous.copy(
            lastContextTokens = (previous.lastContextTokens -
                (savedTokens * previous.boundedEstimateScale).toInt()).coerceAtLeast(0),
            prefixTokens = candidatePrefix,
            messageCount = history.size,
            fingerprint = AgentTokenEstimator.fingerprint(history),
        )
    }

    private fun commitCandidate(candidate: List<AgentMessage>, nextBaseline: AgentContextTokenBaseline, madeProgress: Boolean) {
        runController.throwIfCancelled()
        val previousBaseline = baseline
        val previousNoProgress = noProgressCount
        val previousCooldown = cooldownRemaining
        baseline = nextBaseline
        if (madeProgress) {
            noProgressCount = 0
            cooldownRemaining = 0
        } else recordNoProgress()
        val snapshot = try {
            createSnapshot(candidate).also { saveContext(it, it.encode()) }
        } catch (failure: Exception) {
            baseline = previousBaseline
            noProgressCount = previousNoProgress
            cooldownRemaining = previousCooldown
            throw failure
        }
        messages.clear()
        messages.addAll(candidate)
        baseline = snapshot.tokenBaseline
        committedSnapshot = snapshot
    }

    private fun recordNoProgress() {
        noProgressCount = (noProgressCount + 1).coerceAtMost(8)
        cooldownRemaining = (noProgressCount * 8).coerceAtMost(64)
    }

    private fun durableHistory(source: List<AgentMessage>): List<AgentModelClient.ConversationMessage> {
        val durable = source.subList(systemCount, source.size)
            .filterNot { it is AgentMessage.User && it.isTransientObservation }
        return AgentConversationCodec.transcript(durable, 0)
    }

    private companion object {
        // Leave room for a large parallel tool batch plus model output between pressure checks.
        const val TRIGGER_PERCENT = 80
    }
}
