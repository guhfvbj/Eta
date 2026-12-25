package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.format.AgentTraceFormatter
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentRunToolActivityState
import io.github.mangi.eta.ui.state.AgentRunMessageProjector
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.ToolActivityMessageUi
import io.github.mangi.eta.ui.model.ToolActivityStatusUi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ExecutionException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentParallelFileReadTest {
    @Test fun duplicateReadCallIdentifiersKeepStableSerialExecution() {
        val owner = Thread.currentThread()
        val executed = mutableListOf<String>()
        val harness = Harness(listOf(call("duplicate", "device_status"), call("duplicate", "web_search")), execute = {
            assertSame(owner, Thread.currentThread())
            executed += it.id
            AgentModelClient.ToolResult("ok")
        })
        harness.loop.run()
        assertEquals(listOf("duplicate", "duplicate_1"), executed)
    }

    @Test fun mixedDeviceWebAndFileReadsShareTheFourWorkerLimit() {
        val names = listOf("device_status", "web_search", "read_file", "get_current_context",
            "fetch_url", "skills_read", "get_display_state", "search_calendar_events")
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val waves = List(2) { CountDownLatch(4) }
        val owner = Thread.currentThread()
        val harness = Harness(names.mapIndexed { index, name -> call("mixed-$index", name) }, execute = {
            assertNotSame(owner, Thread.currentThread())
            val count = active.incrementAndGet()
            peak.accumulateAndGet(count, ::maxOf)
            try {
                val wave = waves[it.id.removePrefix("mixed-").toInt() / 4]
                wave.countDown()
                assertTrue(wave.await(5, TimeUnit.SECONDS))
                AgentModelClient.ToolResult("ok-${it.id}")
            } finally { active.decrementAndGet() }
        }, event = { assertSame(owner, Thread.currentThread()) })
        harness.loop.run()
        assertEquals(4, peak.get())
        assertEquals(0, active.get())
        assertEquals(names.size, harness.events.filterIsInstance<AgentEvent.ToolFinished>().size)
    }

    @Test fun sessionAndMutationToolsRemainBarriersForMixedReadBatches() {
        val barriers = listOf("write_file", "edit_file", "terminal", "terminal_job", "terminal_daemon",
            "tap", "tap_area", "observe_screen", "get_clipboard", "set_clipboard", "browser_use",
            "memory_get", "character_memory_get", "tasks_list", "skills_install_from_github",
            "conversation_history", "read_image", "mcp_server_read")
        val calls = barriers.flatMapIndexed { index, barrier ->
            listOf(call("device-$index", "device_status"), call("web-$index", "web_search"), call("barrier-$index", barrier))
        }
        val active = AtomicInteger()
        val completed = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val owner = Thread.currentThread()
        val harness = Harness(calls, execute = { current ->
            if (current.id.startsWith("barrier-")) {
                assertSame(owner, Thread.currentThread())
                assertEquals(0, active.get())
                assertTrue(calls.takeWhile { it.id != current.id }.all { it.id in completed })
            }
            active.incrementAndGet()
            try { AgentModelClient.ToolResult("ok") }
            finally { active.decrementAndGet(); completed += current.id }
        })
        harness.loop.run()
        assertEquals(calls.size, completed.size)
    }

    @Test fun allFiveReadToolsRunAtMostFourWideWithOrderedResultsAndSerializedUiEvents() {
        val names = listOf("read_file", "stat_file", "list_directory", "glob_files", "grep_files")
        val calls = List(10) { call("read-$it", names[it % names.size]) }
        val firstWave = CountDownLatch(4)
        val releaseFirst = CountDownLatch(1)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val owner = Thread.currentThread()
        val state = AgentRunToolActivityState()
        val projector = AgentRunMessageProjector { 123L }
        var ui = emptyList<AgentChatMessageUi>()
        val harness = Harness(calls, execute = { call ->
            assertNotSame(owner, Thread.currentThread())
            val count = active.incrementAndGet()
            peak.accumulateAndGet(count, ::maxOf)
            try {
                if (call.id.removePrefix("read-").toInt() < 4) {
                    firstWave.countDown()
                    assertTrue(firstWave.await(5, TimeUnit.SECONDS))
                }
                if (call.id == "read-0") assertTrue(releaseFirst.await(5, TimeUnit.SECONDS))
                AgentModelClient.ToolResult("result-${call.id}")
            } finally { active.decrementAndGet() }
        }, event = { event ->
            assertSame(owner, Thread.currentThread())
            state.accept(event)
            ui = projector.applyEvent("parallel", event, ui)
            if (event is AgentEvent.ToolFinished && event.toolCallId != "read-0") releaseFirst.countDown()
        }, verify = { request ->
            val results = request.messages.filterIsInstance<AgentMessage.ToolResult>()
            assertEquals(calls.map { it.id }, results.map { it.toolCallId })
            assertEquals(calls.map { "result-${it.id}" }, results.map { it.content })
        })
        harness.loop.run()
        assertEquals(4, peak.get())
        assertEquals(0, active.get())
        assertNotEquals("read-0", harness.events.filterIsInstance<AgentEvent.ToolFinished>().first().toolCallId)
        assertEquals(10, harness.events.filterIsInstance<AgentEvent.ToolStarted>().size)
        assertEquals(10, harness.events.filterIsInstance<AgentEvent.ToolFinished>().size)
        assertTrue(state.finish("done", false).isEmpty())
        val activities = ui.filterIsInstance<ToolActivityMessageUi>()
        assertEquals(10, activities.size)
        assertTrue(activities.none { it.status == ToolActivityStatusUi.Running })
        val saved = AgentConversationCodec.transcript(harness.transcript, 0)
        assertEquals(calls.associate { it.id to "result-${it.id}" },
            saved.filter { it.role == "tool" }.associate { it.toolCallId to it.content })
        val savedCalls = (AgentConversationCodec.toAgentMessage(saved.first()) as AgentMessage.Assistant).toolCalls
        assertEquals(calls.map { it.argumentsJson }, savedCalls.map { it.argumentsJson })
    }

    @Test fun writesShellGuiMemoryAndMcpCallsAreSequentialBarriersBetweenReadBatches() {
        val names = listOf("read_file", "stat_file", "write_file", "glob_files", "grep_files", "terminal",
            "list_directory", "read_file", "tap", "memory_get", "mcp_server_read")
        val calls = names.mapIndexed { i, name -> call("call-$i", name) }
        val active = AtomicInteger()
        val completed = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val harness = Harness(calls, execute = { call ->
            if (call.name in setOf("write_file", "terminal", "tap", "memory_get", "mcp_server_read")) {
                assertEquals(0, active.get())
                val index = call.id.removePrefix("call-").toInt()
                assertTrue(calls.take(index).all { it.id in completed })
            }
            active.incrementAndGet()
            try { Thread.sleep(5); AgentModelClient.ToolResult("ok") }
            finally { active.decrementAndGet(); completed += call.id }
        })
        harness.loop.run()
        assertEquals(calls.map { it.id }.toSet(), completed)
        assertEquals(calls.map { it.id }, harness.messages.filterIsInstance<AgentMessage.ToolResult>().map { it.toolCallId })
    }

    @Test fun unavailableReadIsRejectedAndDoesNotJoinAnAllowedBatch() {
        val executed = mutableListOf<String>()
        val harness = Harness(listOf(call("one", "read_file"), call("denied", "grep_files"), call("two", "read_file")),
            available = listOf("read_file"), execute = { executed += it.id; AgentModelClient.ToolResult("ok") }, verify = { request ->
                val denied = request.messages.filterIsInstance<AgentMessage.ToolResult>()
                    .single { it.toolCallId == "denied" }
                assertEquals("TOOL_NOT_AVAILABLE", JSONObject(denied.content).getString("code"))
            })
        harness.loop.run()
        assertEquals(listOf("one", "two"), executed)
    }

    @Test fun oneReadFailureDoesNotCancelSiblingsOrBreakCallResultPairing() {
        val harness = Harness(List(4) { call("read-$it", "read_file") }, execute = {
            if (it.id == "read-1") error("file failure")
            AgentModelClient.ToolResult("ok-${it.id}")
        }, verify = { request ->
            val results = request.messages.filterIsInstance<AgentMessage.ToolResult>()
            assertEquals(listOf("read-0", "read-1", "read-2", "read-3"), results.map { it.toolCallId })
            assertEquals("TOOL_ERROR", JSONObject(results[1].content).getString("code"))
            assertEquals("ok-read-3", results[3].content)
        })
        assertEquals("done", harness.loop.run().content)
        assertEquals(4, harness.events.filterIsInstance<AgentEvent.ToolFinished>().size)
    }

    @Test fun signedParallelToolBatchesKeepProviderPayloadsAndCatalogUnchanged() {
        val states = listOf(
            ProviderReplayState.AnthropicSignedTurn(hasToolCalls = true),
            ProviderReplayState.GeminiInteractions(
                stepsJson = listOf(JSONObject().put("type", "function_call").put("thought_signature", "opaque").toString()),
                hasFunctionCall = true,
            ),
            ProviderReplayState.GeminiGenerateContent(
                partsJson = listOf(JSONObject().put("thoughtSignature", "opaque").toString()),
                hasFunctionCall = true,
                hasSignedFunctionCall = true,
            ),
            ProviderReplayState.OpenAiResponses(
                outputItemsJson = listOf(JSONObject().put("type", "function_call").put("call_id", "signed-0").toString()),
            ),
        )
        for (replayState in states) {
            var expected: ProviderReplayState? = null
            val harness = Harness(List(2) { call("signed-$it", "read_file") }, execute = { AgentModelClient.ToolResult("exact-${it.id}") },
                decorate = { message ->
                    val decorated = if (replayState is ProviderReplayState.AnthropicSignedTurn) {
                        message.copy(
                            blocks = listOf(AgentAssistantBlock.Thinking("plan", signature = "opaque")) + message.blocks,
                            replayState = replayState,
                        )
                    } else {
                        message.copy(replayState = replayState)
                    }
                    expected = decorated.replayState
                    decorated
                }, event = {}, verify = { request ->
                    assertEquals(replayState.locksSignedToolChain, SignedToolContext.hasPendingResponse(request.messages))
                    val assistant = request.messages.filterIsInstance<AgentMessage.Assistant>().single()
                    assertEquals(expected, assistant.replayState)
                    assertEquals(listOf("signed-0", "signed-1"), assistant.toolCalls.map { it.id })
                    assertEquals(1, request.tools.size)
                })
            harness.loop.run()
            assertNotNull(expected)
        }
    }

    @Test fun cancellationInterruptsAllWorkersAndLeavesRecoverableToolActivitiesAndHistory() {
        val entered = CountDownLatch(4)
        val exited = CountDownLatch(4)
        val blocked = CountDownLatch(1)
        val harness = Harness(List(4) { call("read-$it", "read_file") }, execute = {
            entered.countDown()
            try { blocked.await(); AgentModelClient.ToolResult("unreachable") }
            finally { exited.countDown() }
        })
        val owner = Executors.newSingleThreadExecutor()
        try {
            val result = owner.submit<AgentLoop.Result> { harness.loop.run() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            harness.controller.cancel()
            val error = assertThrows(ExecutionException::class.java) { result.get(5, TimeUnit.SECONDS) }
            assertTrue(error.cause.toString(), error.cause is AgentRunCancelledException)
            assertTrue(exited.await(5, TimeUnit.SECONDS))
            assertTrue(harness.events.filterIsInstance<AgentEvent.ToolFinished>().isEmpty())
            val activities = AgentRunToolActivityState()
            harness.events.forEach(activities::accept)
            assertEquals(4, activities.finish("cancelled", true).size)
            harness.loop.checkpointContext()
            val saved = checkNotNull(harness.loop.contextSnapshot())
            val tools = saved.messages.filter { it.role == "tool" }
            assertEquals(listOf("read-0", "read-1", "read-2", "read-3"), tools.map { it.toolCallId })
            assertTrue(tools.all { it.content.contains("TOOL_INTERRUPTED") })
        } finally { blocked.countDown(); owner.shutdownNow() }
    }

    @Test fun cancellationKeepsAlreadyPublishedOutOfOrderResultsInJournalAndContext() {
        val entered = CountDownLatch(2)
        val blocked = CountDownLatch(1)
        val controller = AgentRunController()
        val harness = Harness(listOf(call("slow", "read_file"), call("completed", "stat_file")),
            controller = controller, execute = { call ->
                entered.countDown()
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                if (call.id == "slow") blocked.await()
                AgentModelClient.ToolResult("actual-${call.id}")
            }, event = { event ->
                if (event is AgentEvent.ToolFinished && event.toolCallId == "completed") controller.cancel()
            })
        try {
            assertThrows(AgentRunCancelledException::class.java) { harness.loop.run() }
            val journal = AgentConversationCodec.transcript(harness.transcript, 0)
            assertEquals("actual-completed", journal.single { it.toolCallId == "completed" }.content)
            harness.loop.checkpointContext()
            val saved = checkNotNull(harness.loop.contextSnapshot()).messages
            assertEquals("actual-completed", saved.single { it.toolCallId == "completed" }.content)
            assertTrue(saved.single { it.toolCallId == "slow" }.content.contains("TOOL_INTERRUPTED"))
            assertEquals(1, saved.count { it.toolCallId == "completed" })
        } finally { controller.cancel(); blocked.countDown() }
    }

    @Test fun pauseBeforeWorkerExecutionDefersAllReadsUntilResume() {
        val paused = CountDownLatch(1)
        val started = AtomicInteger()
        val executed = AtomicInteger()
        val controller = AgentRunController()
        val harness = Harness(List(4) { call("read-$it", "read_file") }, controller = controller,
            execute = { executed.incrementAndGet(); AgentModelClient.ToolResult("ok") }, event = { event ->
                if (event is AgentEvent.ToolStarted && started.incrementAndGet() == 4) {
                    controller.pause()
                    paused.countDown()
                }
            })
        val owner = Executors.newSingleThreadExecutor()
        try {
            val result = owner.submit<AgentLoop.Result> { harness.loop.run() }
            assertTrue(paused.await(5, TimeUnit.SECONDS))
            assertEquals(0, executed.get())
            controller.resume()
            assertEquals("done", result.get(5, TimeUnit.SECONDS).content)
            assertEquals(4, executed.get())
        } finally { controller.cancel(); owner.shutdownNow() }
    }

    @Test fun aWorkerCancellationIsNeverTurnedIntoAToolError() {
        val harness = Harness(List(2) { call("read-$it", "read_file") }, execute = { throw CancellationException("stop this batch") })
        assertThrows(CancellationException::class.java) { harness.loop.run() }
        assertTrue(harness.events.filterIsInstance<AgentEvent.ToolFinished>().isEmpty())
    }

    @Test fun toolImagesAreAttachedOnlyAfterTheWholeParallelBatchAndConsumedOnce() {
        val harness = Harness(List(2) { call("read-$it", "read_file") }, execute = {
            AgentModelClient.ToolResult("ok", images = listOf(AgentModelClient.ModelImage("data:image/png;base64,AA==", "image/png", 1)))
        }, verify = { request ->
            val roles = request.messages.map { message ->
                when (message) {
                    is AgentMessage.System -> "system"
                    is AgentMessage.User -> "user"
                    is AgentMessage.Assistant -> "assistant"
                    is AgentMessage.ToolResult -> "tool"
                }
            }
            assertEquals(listOf("system", "user", "assistant", "tool", "tool", "user"), roles)
            assertTrue(request.messages.toString().contains("data:image/png"))
        })
        harness.loop.run()
        assertFalse(harness.messages.toString().contains("data:image/png"))
        assertFalse(harness.transcript.toString().contains("data:image/png"))
        assertEquals(2, harness.events.filterIsInstance<AgentEvent.ToolImagesAttached>().size)
    }

    private class Harness(
        calls: List<AgentModelClient.ToolCall>,
        available: List<String> = calls.map { it.name }.distinct(),
        val controller: AgentRunController = AgentRunController(),
        execute: (AgentModelClient.ToolCall) -> AgentModelClient.ToolResult,
        event: (AgentEvent) -> Unit = {},
        verify: (ProviderRequest) -> Unit = {},
        decorate: (AgentMessage.Assistant) -> AgentMessage.Assistant = { it },
    ) {
        val messages = mutableListOf<AgentMessage>(
            AgentMessage.system("fixed"),
            AgentMessage.userText("inspect"),
        )
        val transcript = mutableListOf<AgentMessage>()
        val events = mutableListOf<AgentEvent>()
        private val tools = available.map { name -> AgentToolDefinition.of(name = name) }
        private var round = 0
        private val provider = object : AgentProviderClient {
            override val id = "parallel-test"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)
            override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                if (round++ == 0) {
                    val message = decorate(AgentMessage.assistant(toolCalls = calls))
                    return ProviderResponse(message)
                }
                assertEquals(2, round)
                verify(request)
                return ProviderResponse(AgentMessage.assistant(content = "done"))
            }
        }
        val loop = AgentLoop(
            config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "key", model = "fixture", systemPrompt = "", autoCompactionEnabled = false),
            messages = messages, tools = tools, provider = provider, toolExecutor = AgentModelClient.ToolExecutor(execute),
            runController = controller, traceFormatter = AgentTraceFormatter(), onEvent = { events += it; event(it) },
            transcript = transcript, systemCount = 1,
        )
    }

    private fun call(id: String, name: String) = AgentModelClient.ToolCall(id, name, "{}")
}
