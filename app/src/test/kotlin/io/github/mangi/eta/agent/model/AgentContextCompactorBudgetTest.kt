package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.junit.Assert.*
import org.junit.Test

class AgentContextCompactorBudgetTest {
    private val config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "fixture",
        model = "fixture", systemPrompt = "", contextWindow = 200_000)

    private fun provider(block: (ProviderRequest) -> String) = object : AgentProviderClient {
        override val id = "fixture"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)
        override fun complete(request: ProviderRequest, runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit): ProviderResponse = ProviderResponse(AgentMessage.assistant(content = block(request)))
    }
    private fun cost(messages: List<AgentMessage>): Int = AgentTokenEstimator.live(AssistantScreenContextProjection.project(messages))
    private fun promptLimit(request: ProviderRequest): Int = Regex("不超过 (\\d+) 字符")
        .find(request.messages.toString())!!.groupValues[1].toInt()

    @Test fun dominantFourTurnTailSkipsInfeasibleBoundariesWithoutBreakingToolExchanges() {
        for (tailPercent in listOf(86, 90, 95)) {
            val messages = mutableListOf<AgentMessage>()
            for (turn in 1..6) {
                val chars = if (turn <= 2) (100 - tailPercent) * 1_000 / 2 else tailPercent * 1_000 / 4
                val call = AgentModelClient.ToolCall("read-$turn", "read_file", "{}")
                messages += AgentMessage.userText("问题 $turn")
                messages += AgentMessage.assistant(toolCalls = listOf(call))
                messages += AgentMessage.toolResult(call, AgentModelClient.ToolResult("证".repeat(chars)))
                messages += AgentMessage.assistant(content = "已核对 $turn")
            }
            var calls = 0
            val result = AgentContextCompactor(config, provider { calls++; "保留已确认的证据与结论。" },
                AgentRunController()).compact(messages, 0)
            assertEquals("不可行的四轮边界应在请求前跳过", 1, calls)
            assertTrue(cost(result).toLong() <= cost(messages).toLong() * 85 / 100)
            assertTrue((result[0] as AgentMessage.Assistant).summaryMeta!!.compactedUserTurns > 2)
            val open = mutableSetOf<String>()
            for (message in result) {
                if (message is AgentMessage.Assistant) message.toolCalls.forEach { assertTrue(open.add(it.id)) }
                if (message is AgentMessage.ToolResult) assertTrue(open.remove(message.toolCallId))
            }
            assertTrue(open.isEmpty())
            assertTrue(result.any { it is AgentMessage.User && it.plainText().contains("问题 6") })
        }
    }

    @Test fun fixedPrefixImagesAndInternalMetadataCannotManufactureTokenSavings() {
        var expectedCost: Int? = null
        for (url in listOf("https://example.invalid/x", "https://example.invalid/" + "x".repeat(160_000),
            "data:image/png;base64," + "A".repeat(200_000))) {
            val messages = listOf<AgentMessage>(
                AgentMessage.system("规则".repeat(6_000)),
                AgentMessage.userText("旧任务"),
                AgentMessage.assistant(
                    content = "旧".repeat(900),
                    replayState = ProviderReplayState.OpenAiResponses(listOf("元数据".repeat(100_000))),
                ),
                AgentMessage.user(
                    text = "保留最新附件",
                    images = listOf(AgentModelClient.ModelImage(url, "image/png", 100)),
                ),
            )
            val before = messages.toList()
            if (expectedCost == null) expectedCost = cost(messages) else assertEquals(expectedCost, cost(messages))
            var calls = 0
            var evaluations = 0
            val failure = assertThrows(AgentModelFailure::class.java) {
                AgentContextCompactor(config, provider { calls++; error("前缀与最新附件已超目标，不能请求摘要") },
                    AgentRunController(), candidateTokens = { evaluations++; cost(it) })
                    .compact(messages, 1)
            }
            assertEquals("CONTEXT_NO_REDUCTION", failure.code)
            assertEquals(0, calls)
            assertTrue("边界探索必须有界", evaluations in 2..4)
            assertEquals(before, messages)
        }
    }

    @Test fun summaryPromptAndTruncationFollowTheRemainingBudget() {
        for (budget in listOf(256, 1_024)) {
            var calls = 0
            val result = AgentContextSummarizer(config, provider { request ->
                calls++
                assertEquals(budget, promptLimit(request))
                assertEquals(budget, request.outputLimit)
                "头" + "证".repeat(budget + 48) + "尾"
            }, AgentRunController(), false, summaryBudgetTokens = budget).summarizeWithUsage(
                listOf(AgentModelClient.ConversationMessage("assistant", "已完成的历史")))
            assertEquals(1, calls)
            assertTrue(result.summary.length <= budget)
            assertTrue(AgentTokenEstimator.text(result.summary) <= budget)
            assertTrue(result.summary.startsWith("头") && result.summary.endsWith("尾"))
            assertTrue(result.summary.contains("已截断"))
            assertTrue("不能靠截断把超预算响应伪装成有效缩减", result.exceededBudget)
        }
    }

    @Test fun compactorDerivesExactBudgetAfterAccountingForArchiveAndRetainedTail() {
        val messages = mutableListOf<AgentMessage>(AgentMessage.system("固定规则"))
        repeat(6) { turn ->
            messages += AgentMessage.userText("问题 $turn")
            messages += AgentMessage.assistant(content = "证".repeat(2_000))
        }
        var limit = 0
        var calls = 0
        val result = AgentContextCompactor(config, provider { request ->
            calls++
            limit = promptLimit(request)
            assertEquals(limit, request.outputLimit)
            "简明摘要"
        }, AgentRunController()).compact(messages, 1)
        val summary = result[1] as AgentMessage.Assistant
        val skeleton = result.toMutableList().apply {
            this[1] = summary.copy(blocks = listOf(AgentAssistantBlock.Text(summary.textContent.removeSuffix("简明摘要"))))
        }
        val target = minOf(cost(messages).toLong() * 85 / 100, config.contextWindow!!.toLong() * 60 / 100)
        assertEquals((target - cost(skeleton)).toInt(), limit)
        assertTrue(limit in 128 until 24_000)
        assertEquals(1, calls)
        assertTrue(cost(result) <= target)
    }

    @Test fun pressureCompactionLeavesRoomForAnEightyThousandTokenToolBatch() {
        val window = 512_000
        val messages = mutableListOf<AgentMessage>(AgentMessage.system("固定"))
        repeat(6) { turn ->
            messages += AgentMessage.userText("请求 $turn")
            messages += AgentMessage.assistant(content = "证".repeat(68_000))
        }
        messages += AgentMessage.userText("当前请求")
        var requests = 0
        val session = AgentContextSession(config.copy(contextWindow = window), messages, 1, "burst",
            provider { requests++; "已核实此前结果。" }, AgentRunController(), {}, {}, enableCacheReuse = true)
        session.observeInputTokens(409_599)
        session.compact()
        assertEquals(0, requests)
        session.observeInputTokens(409_600)
        session.compact()
        assertEquals(1, requests)
        assertTrue(session.effectiveTokens() <= 307_200)
        assertTrue(session.snapshot()!!.messages.any { it.role == "user" && it.content == "当前请求" })

        val calls = (1..8).map { AgentModelClient.ToolCall("burst-$it", "read_file", "{}") }
        messages += AgentMessage.assistant(toolCalls = calls)
        calls.forEach { messages += AgentMessage.toolResult(it, AgentModelClient.ToolResult("证".repeat(10_000))) }
        assertTrue(session.effectiveTokens() < 409_600)
        session.compact()
        assertEquals(1, requests)
        assertEquals(8, session.snapshot()!!.messages.count { it.toolCallId.startsWith("burst-") })
    }

    @Test fun toolSchemasAndSessionRequestProjectionParticipateInTheSamePreflight() {
        val messages = mutableListOf<AgentMessage>(
            AgentMessage.system("规则"),
            AgentMessage.userText("当前任务"),
            AgentMessage.assistant(content = "旧".repeat(1_000)),
        )
        val original = messages.toList()
        val tools = listOf(AgentToolDefinition.of(name = "fixture", description = "工具".repeat(30_000)))
        var calls = 0
        val model = provider { calls++; error("固定成本无法缩减，不应请求模型") }
        assertEquals("CONTEXT_NO_REDUCTION", assertThrows(AgentModelFailure::class.java) {
            AgentContextCompactor(config, model, AgentRunController(), mainTools = tools)
                .compact(messages, 1)
        }.code)
        val manual = AgentContextSession(config, original.toMutableList(), 1, "manual-tools", model, AgentRunController(),
            {}, {}, mainToolsProvider = { tools })
        assertEquals(cost(messages) + AgentTokenEstimator.tools(tools), manual.effectiveTokens())
        assertEquals("CONTEXT_NO_REDUCTION", assertThrows(AgentModelFailure::class.java) { manual.compact(force = true) }.code)
        val session = AgentContextSession(config, messages, 1, "projection", model, AgentRunController(),
            {}, {}, messageProjector = { candidate ->
                candidate + AgentMessage.system("前缀".repeat(30_000))
            })
        assertEquals("CONTEXT_NO_REDUCTION", assertThrows(AgentModelFailure::class.java) { session.compact(force = true) }.code)
        assertTrue(session.snapshot()!!.tokenBaseline!!.compactionCooldownRemaining > 0)
        assertEquals(original, messages)
        assertEquals(0, calls)
    }
}
