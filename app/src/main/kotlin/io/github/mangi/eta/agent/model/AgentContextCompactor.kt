package io.github.mangi.eta.agent.model

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolGroup
import io.github.mangi.eta.agent.model.catalog.AgentToolGroups
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelRetry
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.core.AppStrings
import org.json.JSONArray
import org.json.JSONTokener

/** 只在完整工具交换之间生成候选摘要；全部验证通过后由会话一次性提交。 */
internal class AgentContextCompactor(
    private val config: AgentModelClient.ModelConfig,
    private val provider: AgentProviderClient,
    private val controller: AgentRunController,
    private val roleplay: Boolean = false,
    private val mainTools: List<AgentToolDefinition>? = null,
    private val mainSessionId: String? = null,
    private val messageProjector: (List<AgentMessage>) -> List<AgentMessage> = AssistantScreenContextProjection::project,
    private val prefixProjector: ((List<AgentMessage>, Int) -> List<AgentMessage>)? = null,
    private val candidateTokens: ((List<AgentMessage>) -> Int)? = null,
    private val estimateScale: Double = 1.0,
    private val forced: Boolean = false,
    private val historyToolAvailable: Boolean = true,
    private val dynamicToolGroups: List<AgentToolGroup> = emptyList(),
    private val preserveOpenedToolGroups: Boolean = false,
    private val enableCacheReuse: Boolean = false,
    private val subagentsDigestProvider: (() -> String)? = null,
    private val summaryRetry: AgentModelRetry = AgentContextSummarizer.defaultRetry(),
) {
    data class CompactionOutcome(
        val messages: List<AgentMessage>,
        val archiveId: String,
        val coveredUserTurns: Int,
        val summaryText: String,
        val usage: AgentTokenUsage?,
        val llmMs: Long,
    )

    private data class SplitPlan(
        val end: Int,
        val protectedUser: AgentMessage.User?,
        val hasRetainedTail: Boolean,
        val canFoldMore: Boolean,
    )

    fun compact(
        messages: List<AgentMessage>,
        systemCount: Int,
        retainRecentTail: Boolean = true,
    ): List<AgentMessage> = compactWithOutcome(messages, systemCount, retainRecentTail).messages

    fun compactWithOutcome(
        messages: List<AgentMessage>,
        systemCount: Int,
        retainRecentTail: Boolean = true,
    ): CompactionOutcome {
        controller.throwIfCancelled()
        if (SignedToolContext.hasPendingResponse(messages)) {
            throw SignedToolContext.compactionFailure(messages)
        }
        val history = messages.subList(systemCount, messages.size)
        val plan = selectSplitPlan(history, retainRecentTail)
        val end = plan.end
        val protectedUser = plan.protectedUser
        val foldedSlice = history.take(end)
        val source = foldedSlice.filterNot {
            it === protectedUser || it is AgentMessage.User && it.isTransientObservation
        }
        val onlySummary = (source.singleOrNull() as? AgentMessage.Assistant)?.isContextSummary == true
        if (source.isEmpty() || onlySummary) {
            throw failure(
                "CONTEXT_NOT_COMPACTABLE",
                AppStrings.get(R.string.compactor_err_no_history, "没有可压缩的历史内容。"),
            )
        }
        val durable = AgentConversationCodec.transcript(source, 0)
        val safe = durable.map { message ->
            val text = if (message.contentJson.isNotBlank()) {
                val parsed = runCatching { JSONTokener(message.contentJson).nextValue() }.getOrNull()
                if (parsed is JSONArray) {
                    buildString {
                        for (index in 0 until parsed.length()) {
                            val part = parsed.optJSONObject(index) ?: continue
                            if (part.optString("type") in setOf("text", "input_text")) {
                                append(part.optString("text"))
                            } else {
                                append("[图片观察已省略]")
                            }
                        }
                    }
                } else {
                    message.content
                }
            } else {
                message.content
            }
            message.copy(content = text, contentJson = "", reasoningContent = "")
        }

        val previousSummaries = foldedSlice.mapNotNull { (it as? AgentMessage.Assistant)?.summaryMeta }
        val maxExistingArchiveSeq = previousSummaries.maxOfOrNull { meta ->
            ARCHIVE_ID_REGEX.find(meta.archiveId)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        } ?: 0
        val nextArchiveSeq = maxOf(maxExistingArchiveSeq, previousSummaries.size) + 1
        val archiveId = "fold-$nextArchiveSeq"
        val previousCovered = previousSummaries.sumOf { it.compactedUserTurns }
        val covered = safe.sumOf { it.compactedUserTurns + if (it.role == "user") 1 else 0 }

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
            }
            append("]\n")
        }

        val openedGroups = if (preserveOpenedToolGroups) {
            AgentToolGroups.openedGroupsMarker(AgentToolGroups.openedGroupsFromHistory(durable, dynamicToolGroups))
        } else null
        val subagentsBlock = subagentsDigestProvider?.invoke()?.trim().orEmpty()
        val meta = AgentCompactionSummaryMeta(
            archiveId = archiveId,
            compactedUserTurns = covered,
            summaryThroughUserTurn = maxOf(
                covered + if (protectedUser?.isHuman == true) 1 else 0,
                durable.maxOfOrNull { it.summaryThroughUserTurn } ?: 0,
            ),
        )
        fun buildResult(summary: String): List<AgentMessage> = buildList {
            addAll(messages.take(systemCount))
            add(AgentMessage.assistant(
                content = buildString {
                    append(archiveHeader).append(summary)
                    if (subagentsBlock.isNotEmpty()) {
                        append("\n\n[当前会话已持久化的子智能体索引（可通过 subagent 的 resume 参数按 ID 续接）：]\n")
                        append(subagentsBlock)
                    }
                    if (openedGroups != null) append('\n').append(openedGroups)
                },
                summaryMeta = meta,
            ))
            protectedUser?.let { add(retainedMessage(it)) }
            history.drop(end).forEach { add(retainedMessage(it)) }
        }

        // Preflight the real request including frozen schemas, attachments and the archive header.
        // A short completed turn can be worth folding even if most tokens belong to fixed tools.
        // Require a strict reduction for explicit requests and overflow recovery. Reserve the
        // larger headroom for automatic pressure relief between rounds.
        val before = costOf(messages).toLong()
        val windowLimit = config.knownContextWindow?.let { window ->
            val limit = if (forced) window.toLong() else windowTargetTokens(window)
            (limit / estimateScale).toLong()
        } ?: Long.MAX_VALUE
        val target = minOf(if (forced) before - 1 else before * 85 / 100, windowLimit)
        val budget = target - costOf(buildResult(""))
        if (budget < MIN_SUMMARY_BUDGET_TOKENS) {
            if (plan.canFoldMore) {
                return compactWithOutcome(messages, systemCount, retainRecentTail = false)
            }
            throw noReduction()
        }

        // Resolve roleplay against the whole dialogue, but send only the folded prefix.
        val mainPrefixMessages = if (enableCacheReuse) {
            val stripped = messages.map(::stripScreenContext)
            val prefixEnd = systemCount + end
            val prefix = prefixProjector?.invoke(stripped, prefixEnd) ?: messageProjector(stripped.take(prefixEnd))
            prefix.filterNot { it is AgentMessage.User && it.isTransientObservation }
        } else null

        val summaryResult = AgentContextSummarizer(
            config = config,
            provider = provider,
            controller = controller,
            roleplay = roleplay,
            mainPrefixMessages = mainPrefixMessages,
            mainTools = mainTools,
            mainSessionId = mainSessionId,
            hasProtectedUser = protectedUser != null,
            hasRetainedTail = plan.hasRetainedTail,
            modelRetry = summaryRetry,
            summaryBudgetTokens = AgentTokenEstimator.bounded(budget),
            protectedRemoteMemory = foldedSlice.filterIsInstance<AgentMessage.User>()
                .map { it.openVikingContext }.filter(String::isNotBlank),
        ).summarizeWithUsage(safe)

        val result = buildResult(summaryResult.summary)
        if (costOf(result) > target) throw noReduction()
        return CompactionOutcome(
            messages = result,
            archiveId = archiveId,
            coveredUserTurns = covered,
            summaryText = summaryResult.summary,
            usage = summaryResult.usage,
            llmMs = summaryResult.llmMs,
        )
    }

    /**
     * 在保证工具配对闭合与角色交替的前提下选择折叠边界：
     * - 常规压缩优先保留最近一段完整热尾窗（≤ 15% 上下文窗口且 ≤ 20k tokens，且不超过待折叠历史的 40%），
     *   避免把刚刚读取的文件、命令输出和活跃轮次一刀压扁导致模型失忆；
     * - 只有尚未答完的活跃用户请求被切在折叠区间内时才单独抽出来作为 `protectedUser` 保留，
     *   已完整回答完毕的末轮用户消息不再悬空挂在摘要末尾。
     */
    private fun selectSplitPlan(
        history: List<AgentMessage>,
        retainRecentTail: Boolean,
    ): SplitPlan {
        val candidates = safeSplits(history)
        if (candidates.isEmpty()) {
            throw failure(
                "CONTEXT_NOT_COMPACTABLE",
                AppStrings.get(R.string.compactor_err_no_complete_batch, "没有可安全压缩的完整历史批次。"),
            )
        }
        val latestUserIndex = history.indexOfLast {
            it is AgentMessage.User && !it.isTransientObservation
        }
        val lastMessage = history.lastOrNull()
        val latestUserSettled = latestUserIndex >= 0 &&
            lastMessage is AgentMessage.Assistant &&
            lastMessage.toolCalls.isEmpty() &&
            history.lastIndex > latestUserIndex

        val maxEnd = candidates.last()
        var chosenEnd = maxEnd
        if (retainRecentTail && candidates.size > 1) {
            // Skip boundaries that would only rewrite the previous summary.
            val firstNew = history.indexOfFirst {
                !(it is AgentMessage.User && it.isTransientObservation) &&
                    !(it is AgentMessage.Assistant && it.isContextSummary)
            }
            val messageSizes = history.map { estimateMessageChars(it).toLong() }
            val totalFoldableChars = messageSizes.take(maxEnd).sum()
            val fixedTailChars = messageSizes.drop(maxEnd).sum()
            val keepTokens = config.knownContextWindow?.let { window ->
                minOf((window * TAIL_WINDOW_RATIO).toInt(), MAX_TAIL_TOKENS)
            } ?: DEFAULT_TAIL_TOKENS
            val maxTailChars = minOf(
                keepTokens.toLong() * CHARS_PER_TOKEN,
                (totalFoldableChars * MAX_TAIL_FRACTION).toLong(),
            )
            val extraTailBudget = (maxTailChars - fixedTailChars).coerceAtLeast(0)
            if (extraTailBudget > 0) {
                var retainedChars = 0L
                var prevSplit = maxEnd
                for (candidateIndex in candidates.lastIndex - 1 downTo 0) {
                    val split = candidates[candidateIndex]
                    for (i in split until prevSplit) {
                        retainedChars += messageSizes[i]
                    }
                    prevSplit = split
                    if (retainedChars > extraTailBudget) break
                    if (firstNew !in 0 until split) continue
                    val nextMessage = history[split]
                    val keepsRoleAlternation = when {
                        nextMessage is AgentMessage.User && !nextMessage.isTransientObservation -> true
                        !latestUserSettled && latestUserIndex in 0 until split && nextMessage is AgentMessage.Assistant -> true
                        else -> false
                    }
                    if (keepsRoleAlternation) {
                        chosenEnd = split
                    }
                }
            }
        }

        val protectedUser = if (!latestUserSettled && latestUserIndex in 0 until chosenEnd) {
            history[latestUserIndex] as AgentMessage.User
        } else {
            null
        }
        val hasRetainedTail = history.drop(chosenEnd).any { !(it is AgentMessage.User && it.isTransientObservation) }
        return SplitPlan(
            end = chosenEnd,
            protectedUser = protectedUser,
            hasRetainedTail = hasRetainedTail,
            canFoldMore = chosenEnd < maxEnd,
        )
    }

    private fun estimateMessageChars(message: AgentMessage): Int =
        AgentConversationCodec.encodedSize(AgentConversationCodec.transcript(listOf(message), 0))

    private fun stripScreenContext(message: AgentMessage): AgentMessage =
        if (message is AgentMessage.User && message.screenContext.isNotEmpty()) {
            message.copy(screenContext = "")
        } else {
            message
        }

    private fun noReduction() = failure(
        "CONTEXT_NO_REDUCTION",
        AppStrings.get(R.string.compactor_err_no_reduction, "摘要未能缩小上下文，原始上下文已保留。"),
    )

    private fun costOf(messages: List<AgentMessage>): Int = candidateTokens?.invoke(messages) ?: AgentTokenEstimator.bounded(
        AgentTokenEstimator.live(messageProjector(messages)).toLong() +
            (mainTools?.let { AgentTokenEstimator.tools(it) } ?: 0),
    )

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
        private const val TAIL_WINDOW_RATIO = 0.15
        private const val MAX_TAIL_TOKENS = 20_000
        private const val DEFAULT_TAIL_TOKENS = 12_000
        private const val CHARS_PER_TOKEN = 3
        private const val MAX_TAIL_FRACTION = 0.40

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
