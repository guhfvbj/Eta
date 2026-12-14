package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.format.AgentTraceFormatter
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelExecutionException
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelRetry
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.AssistantStopReason
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentTokenUsage
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgentContextRecoveryTest {
    private val config = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid",
        apiKey = "fixture",
        model = "fixture",
        systemPrompt = "固定约束",
        contextWindow = 900_000,
    )

    @Test
    fun unknownWindowStillRunsButNeverAutoCompacts() {
        for (window in listOf(null, 0, -1)) {
            var summaries = 0
            val result = AgentModelClient.complete(
                config.copy(contextWindow = window),
                "继续",
                AgentModelClient.ToolExecutor { error("不应执行工具") },
                history = history(),
                provider = provider { request, emit ->
                    if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                        summaries++
                        response("摘要")
                    } else {
                        emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 10_000_000)))
                        response("完成")
                    }
                },
            )
            assertEquals("完成", result.content)
            assertEquals(0, summaries)
        }
    }

    @Test
    fun automaticCompactionUsesObservedBaselinePlusEstimatedDeltaAtEightyPercent() {
        for (input in listOf(null, 300_000, 719_000, 720_000)) {
            var summaries = 0
            val events = mutableListOf<AgentEvent>()
            val result = AgentModelClient.complete(
                config,
                "继续",
                AgentModelClient.ToolExecutor { error("不应执行工具") },
                history = history(),
                onEvent = events::add,
                provider = provider { request, emit ->
                    if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                        summaries++
                        response("此前任务已完成。")
                    } else {
                        assertTrue(request.messages.toString().contains("长".repeat(100)))
                        emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = input, outputTokens = 800_000)))
                        response("完成")
                    }
                },
            )
            assertEquals(if (input == 720_000) 1 else 0, summaries)
            assertEquals("完成", result.content)
            val completed = events.filterIsInstance<AgentEvent.ContextCompaction>().lastOrNull()
            if (input == 720_000) {
                assertTrue(completed!!.tokensBefore!! >= 720_000)
                assertNull(completed.tokensAfter)
            } else {
                assertNull(completed)
            }
        }
    }

    @Test
    fun disabledAutomaticCompactionStillAllowsManualCompaction() {
        val disabled = config.copy(autoCompactionEnabled = false)
        var summaries = 0
        val events = mutableListOf<AgentEvent>()
        val provider = provider { request, emit ->
            if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                summaries++
                response("此前任务已完成。")
            } else {
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 850_000)))
                response("完成")
            }
        }
        val answer = AgentModelClient.complete(
            disabled,
            "继续",
            AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            provider = provider,
            onEvent = events::add,
        )
        assertEquals("完成", answer.content)
        assertEquals(0, summaries)
        assertTrue(events.none { it is AgentEvent.ContextCompaction })
        assertNotNull(answer.contextSnapshot!!.lastContextTokens)
        assertTrue(answer.contextSnapshot!!.messages.none { it.contextSummary })

        val manual = AgentModelClient.complete(
            disabled,
            "",
            AgentModelClient.ToolExecutor { error("不应执行工具") },
            history = history(),
            provider = provider,
            compactOnly = true,
        )
        assertEquals(1, summaries)
        assertNotNull(manual.contextSnapshot)
        assertTrue(manual.transcript.isEmpty())
    }

    @Test
    fun compactionDoesNotRepeatUntilNewUsageArrives() {
        val messages = messages()
        var summaries = 0
        val session = AgentContextSession(
            config,
            messages,
            1,
            "operation",
            provider { _, _ ->
                summaries++
                response("历史已完成。")
            },
            AgentRunController(),
            {},
            {},
        )
        session.observeInputTokens(765_000)
        session.compact()
        session.compact()
        assertEquals(1, summaries)
        assertNotNull(session.snapshot())
    }

    @Test
    fun exhaustedAndNonRetryableSummaryFailuresKeepOriginalHistory() {
        val expectedTimeoutDelays = listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 30_000L, 30_000L)
        for ((code, retryable, retryDelays) in listOf(
            Triple("CONTEXT_OVERFLOW", true, emptyList()),
            Triple("MODEL_TIMEOUT", false, emptyList()),
            Triple("MODEL_TIMEOUT", true, expectedTimeoutDelays),
        )) {
            val messages = messages()
            val original = messages.toList()
            var requests = 0
            val delays = mutableListOf<Long>()
            val session = AgentContextSession(
                config,
                messages,
                1,
                "operation",
                provider { _, _ ->
                    requests++
                    throw AgentModelFailure(code, retryable, "fixture")
                },
                AgentRunController(),
                {},
                { fail("失败摘要不能提交") },
                modelRetry = AgentModelRetry { _, delay -> delays += delay },
            )
            val failure = assertThrows(AgentModelFailure::class.java) { session.compact(force = true) }
            assertEquals(code, failure.code)
            assertEquals(retryDelays.size + 1, requests)
            assertEquals(retryDelays, delays)
            assertEquals(original, messages)
            assertNull(session.snapshot())
        }
    }

    @Test
    fun invalidSummaryDoesNotRetryAndKeepsOriginalHistory() {
        for ((content, stop) in listOf("" to "stop", "半截" to "length", "长".repeat(48_001) to "stop")) {
            val messages = messages()
            val original = messages.toList()
            var requests = 0
            val session = AgentContextSession(
                config,
                messages,
                1,
                "operation",
                provider { _, _ ->
                    requests++
                    response(content, stop)
                },
                AgentRunController(),
                {},
                { fail("不应提交无效摘要") },
            )
            val failure = assertThrows(AgentModelFailure::class.java) { session.compact(force = true) }
            assertEquals("CONTEXT_SUMMARY_INVALID", failure.code)
            assertEquals(1, requests)
            assertEquals(original, messages)
        }
    }

    @Test
    fun emptyLengthResponseIsNotReplayedEvenWhenInputIsNearWindow() {
        var requests = 0
        val failure = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(
                config,
                "继续",
                AgentModelClient.ToolExecutor { error("不应执行工具") },
                history = history(),
                provider = provider { _, emit ->
                    requests++
                    emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 850_000)))
                    response("", "length")
                },
            )
        }
        assertEquals("MODEL_OUTPUT_LIMIT", (failure.cause as AgentModelFailure).code)
        assertEquals(1, requests)
        assertTrue(failure.transcript.isEmpty())
    }

    @Test
    fun failedChatAttemptUsageCannotTriggerCompactionAfterRetry() {
        var requests = 0
        val loop = AgentLoop(
            config,
            messages(),
            emptyList(),
            provider { request, emit ->
                assertEquals(ProviderRequestPurpose.CHAT, request.purpose)
                if (++requests == 1) {
                    emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 850_000)))
                    throw AgentModelFailure.incompleteStream("fixture")
                }
                response("完成")
            },
            AgentModelClient.ToolExecutor { error("不应执行工具") },
            AgentRunController(),
            AgentTraceFormatter(),
            {},
            modelRetry = AgentModelRetry { _, _ -> },
            systemCount = 1,
        )
        assertEquals("完成", loop.run().content)
        assertEquals(2, requests)
        assertTrue(loop.contextSnapshot()!!.lastContextTokens!! < 720_000)
        assertTrue(loop.contextSnapshot()!!.messages.none { it.contextSummary })
    }

    @Test
    fun summaryCancellationKeepsOriginalContext() {
        val messages = messages()
        val original = messages.toList()
        val controller = AgentRunController()
        val session = AgentContextSession(
            config,
            messages,
            1,
            "operation",
            provider { _, _ ->
                controller.cancel()
                response("不应提交")
            },
            controller,
            {},
            { fail("取消时不能提交") },
        )
        assertThrows(Exception::class.java) { session.compact(force = true) }
        assertEquals(original, messages)
        assertNull(session.snapshot())
    }

    @Test
    fun onlySummaryRequestsHaveAnOverallTimeout() {
        assertEquals(300_000, AgentHttpClient.modelClient(ProviderRequestPurpose.COMPACTION).callTimeoutMillis)
        assertEquals(0, AgentHttpClient.modelClient(ProviderRequestPurpose.CHAT).callTimeoutMillis)
    }

    private fun history(assistantChars: Int = 100_000) = listOf(
        AgentModelClient.ConversationMessage("user", "旧任务"),
        AgentModelClient.ConversationMessage("assistant", "长".repeat(assistantChars)),
    )

    private fun messages(): MutableList<AgentMessage> = buildList {
        add(AgentMessage.system("固定约束"))
        addAll(history().mapNotNull(AgentConversationCodec::toAgentMessage))
    }.toMutableList()

    private fun response(text: String, stop: String = "stop") = ProviderResponse(
        AgentMessage.assistant(
            content = text,
            stopReason = AssistantStopReason.fromWireValue(stop),
            rawStopReason = stop,
        ),
    )

    private fun provider(block: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse) = object : AgentProviderClient {
        override val id = "fixture"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, toolResultImages = true)
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse =
            block(request, onEvent)
    }
}
