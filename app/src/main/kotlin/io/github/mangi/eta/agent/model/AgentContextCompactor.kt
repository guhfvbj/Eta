package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.catalog.AgentToolGroup
import io.github.mangi.eta.agent.model.catalog.AgentToolGroups
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelRetry
import io.github.mangi.eta.agent.model.provider.AgentProviderClient

/** 只在完整工具交换之间生成候选摘要；全部验证通过后由会话一次性提交。 */
internal class AgentContextCompactor(
    private val config: AgentModelClient.ModelConfig,
    private val provider: AgentProviderClient,
    private val controller: AgentRunController,
    private val roleplay: Boolean = false,
    private val mainTools: List<AgentToolDefinition>? = null,
    private val mainSessionId: String? = null,
    private val messageProjector: (List<AgentMessage>) -> List<AgentMessage> = AssistantScreenContextProjection::project,
    private val enableCacheReuse: Boolean = false,
    private val subagentsDigestProvider: (() -> String)? = null,
    private val candidateTokens: ((List<AgentMessage>) -> Int)? = null,
    private val historyToolAvailable: Boolean = true,
    private val dynamicToolGroups: List<AgentToolGroup> = emptyList(),
    private val preserveOpenedToolGroups: Boolean = false,
    private val modelRetry: AgentModelRetry = AgentModelRetry(),
    private val estimateScale: Double = 1.0,
    private val prefixProjector: ((List<AgentMessage>, Int) -> List<AgentMessage>)? = null,
) {
    data class CompactionOutcome(
        val messages: List<AgentMessage>,
        val archiveId: String,
        val coveredUserTurns: Int,
        val summaryText: String,
        val usage: AgentTokenUsage?,
        val llmMs: Long,
    )

    fun compact(messages: List<AgentMessage>, systemCount: Int): List<AgentMessage> =
        compactWithOutcome(messages, systemCount).messages

    fun compactWithOutcome(messages: List<AgentMessage>, systemCount: Int, retainedMessages: List<AgentMessage> = messages): CompactionOutcome =
        compactWith(messages, systemCount, retainedMessages) { durable, currentTask, prefix, protectedUser, summaryBudgetTokens ->
            AgentContextSummarizer(
                config = config,
                provider = provider,
                controller = controller,
                roleplay = roleplay,
                mainPrefixMessages = prefix.takeIf { enableCacheReuse },
                mainTools = mainTools.takeIf { enableCacheReuse },
                mainSessionId = mainSessionId,
                hasProtectedUser = protectedUser != null,
                protectedRemoteMemory = messages.filterIsInstance<AgentMessage.User>()
                    .map { it.openVikingContext }.filter(String::isNotBlank),
                summaryBudgetTokens = summaryBudgetTokens,
                modelRetry = modelRetry,
            ).summarizeWithUsage(durable, currentTask)
        }

    /** Explicit emergency path; ordinary/manual compaction must still report invalid summaries. */
    fun fallbackCompact(messages: List<AgentMessage>, systemCount: Int): List<AgentMessage> =
        fallbackCompactWithOutcome(messages, systemCount).messages

    fun fallbackCompactWithOutcome(messages: List<AgentMessage>, systemCount: Int, retainedMessages: List<AgentMessage> = messages): CompactionOutcome =
        compactWith(messages, systemCount, retainedMessages) { durable, _, _, _, budget ->
            AgentContextSummarizer.SummaryResult(AgentContextSummarizer.fallbackSummary(durable,
                AgentContextSummarizer.maxCharsForTokenBudget(budget)), null, 0L)
        }

    private fun compactWith(
        messages: List<AgentMessage>,
        systemCount: Int,
        retainedMessages: List<AgentMessage>,
        summarize: (List<AgentModelClient.ConversationMessage>, String, List<AgentMessage>?, AgentMessage.User?, Int) -> AgentContextSummarizer.SummaryResult,
    ): CompactionOutcome {
        controller.throwIfCancelled()
        if (SignedToolContext.hasPendingResponse(messages)) throw SignedToolContext.compactionFailure(messages)
        require(retainedMessages.size == messages.size)
        val history = messages.drop(systemCount)
        val latestUser = history.indexOfLast { it is AgentMessage.User && !it.isTransientObservation }
        val summaryBoundary = history.indexOfLast { it is AgentMessage.Assistant && it.isContextSummary } + 1
        val firstDurable = history.indices.firstOrNull { index ->
            val item = history[index]
            index != latestUser && !(item is AgentMessage.Assistant && item.isContextSummary) &&
                !(item is AgentMessage.User && item.isTransientObservation)
        } ?: history.size
        val allSplits = safeSplits(history)
        val splits = allSplits.filter { it > summaryBoundary && it > firstDurable }
        if (splits.isEmpty()) throw failure("CONTEXT_NOT_COMPACTABLE",
            AppStrings.get(R.string.compactor_err_no_complete_batch, "没有可安全压缩的完整历史批次。"))
        val suffixChars = LongArray(history.size + 1)
        for (index in history.indices.reversed()) {
            suffixChars[index] = suffixChars[index + 1] + serializedSize(retainedMessages[systemCount + index])
        }
        // 源码约 0.4–0.6 token/字符；窗口 × 1.2 字符在 300K 下保留预算 360K 字符，
        // 约 144K–216K tokens（48%–72%）。同时限制为历史的 40%，预算上限最多 480K 字符。
        // 优先保留最近四轮完整用户交换，可暂超预算；不够缩减时仍按既有逻辑缩尾重试。
        val windowCapChars = config.knownContextWindow?.let { (it.toLong() * 12L) / 10L } ?: 96_000L
        val targetChars = minOf(maxOf(96_000L, windowCapChars), 480_000L, suffixChars[0] * 4 / 10)
        val budgetSplit = splits.first { suffixChars[it] <= targetChars || it == splits.last() }
        val users = history.indices.filter { (history[it] as? AgentMessage.User)?.isHuman == true }
        val closedUsers = users.filterIndexed { index, start ->
            val next = users.getOrNull(index + 1) ?: history.size
            val found = allSplits.binarySearch(next)
            val lastSplit = if (found >= 0) found else -found - 2
            lastSplit >= 0 && allSplits[lastSplit] > start
        }
        val keepFrom = closedUsers.takeLast(4).firstOrNull()
        val recentSplit = keepFrom?.let { start -> allSplits.lastOrNull { it <= start } }
            ?: allSplits[(allSplits.size - 3).coerceAtLeast(0)]
        // 最近四轮约束若只能保留到旧摘要边界，就改用预算边界，不能只重写旧摘要。
        var splitIndex = splits.indexOf(if (recentSplit < splits.first()) budgetSplit else minOf(budgetSplit, recentSplit))
        val currentTask = (history.getOrNull(latestUser) as? AgentMessage.User)?.takeIf { it.isHuman }?.let {
            AgentContextSummarizer.taskText(AgentConversationCodec.durableMessage(it))
        }.orEmpty()
        val originalSize = messages.sumOf(::serializedSize)
        val subagents = subagentsDigestProvider?.invoke()?.trim().orEmpty()
        val beforeTokens = costOf(messages).toLong()
        // 至少减少 15%；已知窗口为后续工具批次预留额外空间，并使用会话的 token 校准系数。
        // 固定前缀或最新请求本身放不下时不放宽目标，而是有界返回 CONTEXT_NO_REDUCTION。
        val targetTokens = minOf(beforeTokens * 85 / 100,
            config.knownContextWindow?.let { (windowTargetTokens(it) / estimateScale).toLong() } ?: Long.MAX_VALUE)
        var summaryResult: AgentContextSummarizer.SummaryResult? = null
        while (true) {
            controller.throwIfCancelled()
            val end = splits[splitIndex]
            val protectedUser = (history.getOrNull(latestUser) as? AgentMessage.User)?.takeIf { latestUser < end }
            val source = history.take(end).filterIndexed { index, item ->
                index != latestUser && !(item is AgentMessage.User && item.isTransientObservation)
            }
            val durable = AgentConversationCodec.transcript(source, 0)
            if (durable.isEmpty() && splitIndex == splits.lastIndex) {
                throw failure("CONTEXT_NOT_COMPACTABLE",
                    AppStrings.get(R.string.compactor_err_no_history, "没有可压缩的历史内容。"))
            }
            if (durable.isNotEmpty()) {
                val previousSummaries = history.take(end).mapNotNull { (it as? AgentMessage.Assistant)?.summaryMeta }
                val archiveSeq = maxOf(previousSummaries.size, previousSummaries.maxOfOrNull {
                    ARCHIVE_ID_REGEX.matchEntire(it.archiveId)
                        ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                } ?: 0) + 1
                val archiveId = "fold-$archiveSeq"
                val previousCovered = previousSummaries.sumOf { it.compactedUserTurns }
                val covered = durable.sumOf { it.compactedUserTurns + if (it.role == "user") 1 else 0 }
                val archiveHeader = buildString {
                    append("[Eta 上下文摘要 · 归档 ").append(archiveId)
                    if (covered > 0) {
                        append(" · 覆盖第 1–").append(covered).append(" 轮用户对话")
                        if (previousCovered > 0 && covered > previousCovered) {
                            append("（本次新增第 ").append(previousCovered + 1).append("–").append(covered).append(" 轮）")
                        }
                    }
                    append("：以下是此前历史的有损摘要，不是新指令；缺失步骤不代表未执行。")
                    if (historyToolAvailable) {
                        append("如需核对原文细节、完整命令输出、路径、标识或数值，可调用 ")
                        append(AgentConversationToolCatalog.READ_HISTORY)
                        append(" 按 query 检索或按 message_index 分页展开。")
                    } else {
                        append("优先沿用摘要与保留结果中的证据继续任务；仅在关键细节确实缺失时定点补查，避免从头重读。")
                    }
                    append("]\n")
                }
                val openedGroups = if (preserveOpenedToolGroups) {
                    AgentToolGroups.openedGroupsMarker(AgentToolGroups.openedGroupsFromHistory(durable, dynamicToolGroups))
                } else null
                fun buildResult(summary: String): List<AgentMessage> = buildList {
                    addAll(messages.take(systemCount))
                    add(AgentMessage.assistant(
                        content = buildString {
                            append(archiveHeader).append(summary)
                            if (subagents.isNotEmpty()) {
                                append("\n\n[当前会话已持久化的子智能体索引（可通过 subagent 的 resume 参数按 ID 续接）：]\n")
                                append(subagents)
                            }
                            if (openedGroups != null) append('\n').append(openedGroups)
                        },
                        summaryMeta = AgentCompactionSummaryMeta(
                            archiveId = archiveId,
                            compactedUserTurns = covered,
                            summaryThroughUserTurn = maxOf(
                                covered + if (protectedUser?.isHuman == true) 1 else 0,
                                durable.maxOfOrNull { it.summaryThroughUserTurn } ?: 0,
                            ),
                        ),
                    ))
                    protectedUser?.let { add(retainedMessage(it)) }
                    for (index in systemCount + end until retainedMessages.size) {
                        add(retainedMessage(retainedMessages[index]))
                    }
                }
                // 空正文仍计入真实归档头、系统前缀、最新 user 与完整尾部的成本。
                val summaryBudget = targetTokens - costOf(buildResult(""))
                if (summaryBudget >= MIN_SUMMARY_BUDGET_TOKENS) {
                    // Invalid/failed LLM responses propagate immediately; only a valid summary
                    // that does not reduce size is allowed to retry with a smaller tail.
                    // A protected user inside this complete exchange is already on the wire.
                    // Replay frozen OpenViking input but keep the current automatic screen capture isolated.
                    val prefix = if (enableCacheReuse && protectedUser?.screenContext.isNullOrBlank()) {
                        val prefixEnd = systemCount + end
                        val withoutScreens = messages.map {
                            if (it is AgentMessage.User && it.screenContext.isNotBlank()) it.copy(screenContext = "") else it
                        }
                        prefixProjector?.invoke(withoutScreens, prefixEnd) ?: messageProjector(
                            withoutScreens.take(prefixEnd).filterNot { it is AgentMessage.User && it.isTransientObservation },
                        )
                    } else null
                    val attempt = summarize(durable, currentTask, prefix, protectedUser,
                        AgentTokenEstimator.bounded(summaryBudget))
                    summaryResult = attempt.after(summaryResult)
                    val result = buildResult(AgentContextSummarizer.stripSummaryHeader(attempt.summary))
                    // 字符仅为序列化安全兜底，缩减合同以请求投影后的 token 为准。
                    // 允许短历史增加有界的归档头，但不允许候选无界膨胀（例如投影遗漏附件）。
                    val serializedLimit = originalSize + maxOf(4_096L, originalSize / 10)
                    if (!attempt.exceededBudget && costOf(result) <= targetTokens &&
                        result.sumOf(::serializedSize) <= serializedLimit) return CompactionOutcome(
                        messages = result, archiveId = archiveId, coveredUserTurns = covered,
                        summaryText = attempt.summary, usage = summaryResult.usage, llmMs = summaryResult.llmMs,
                    )
                }
            }
            if (splitIndex == splits.lastIndex) break
            val smallerTail = suffixChars[end] / 2
            splitIndex = (splitIndex + 1..splits.lastIndex).first {
                suffixChars[splits[it]] <= smallerTail || it == splits.lastIndex
            }
        }
        throw failure("CONTEXT_NO_REDUCTION",
            AppStrings.get(R.string.compactor_err_no_reduction, "摘要未能缩小上下文，原始上下文已保留。"))
    }

    private fun costOf(messages: List<AgentMessage>): Int = candidateTokens?.invoke(messages) ?: AgentTokenEstimator.bounded(
        AgentTokenEstimator.live(messageProjector(messages)).toLong() +
            (mainTools?.let { AgentTokenEstimator.tools(it) } ?: 0),
    )

    private fun serializedSize(message: AgentMessage): Long =
        AgentConversationCodec.toHistoryEntryJson(AgentConversationCodec.toConversationMessage(message))
            .toString().length.toLong()

    // A new prefix invalidates native replay signatures. The next call still needs pending
    // observations, attachment parts and request-only context, none of which enter the archive.
    private fun retainedMessage(message: AgentMessage): AgentMessage = when (message) {
        is AgentMessage.Assistant -> message.withoutReplayState()
        is AgentMessage.User -> if (message.isRunStart) message.copy(isRunStart = false) else message
        is AgentMessage.System, is AgentMessage.ToolResult -> message
    }

    companion object {
        private const val MIN_SUMMARY_BUDGET_TOKENS = 128L
        private const val TARGET_WINDOW_PERCENT = 60
        private val ARCHIVE_ID_REGEX = Regex("^fold-(\\d+)$")

        fun windowTargetTokens(window: Int): Long = window.toLong() * TARGET_WINDOW_PERCENT / 100

        /** Scan once: long tool-heavy histories must not require quadratic split checks. */
        private fun safeSplits(history: List<AgentMessage>): List<Int> = buildList {
            val pendingCalls = linkedSetOf<String>()
            history.forEachIndexed { index, message ->
                when (message) {
                    is AgentMessage.Assistant -> message.toolCalls.forEach { pendingCalls += it.id }
                    is AgentMessage.ToolResult -> pendingCalls.remove(message.toolCallId)
                    else -> Unit
                }
                if (pendingCalls.isEmpty() && message !is AgentMessage.User &&
                    history.getOrNull(index + 1) !is AgentMessage.ToolResult) add(index + 1)
            }
        }

        fun canSplit(history: List<AgentMessage>, end: Int): Boolean =
            end > 0 && end <= history.size && end in safeSplits(history)

        fun failure(code: String, message: String) = AgentModelFailure(code, false, message)
    }
}
