package io.github.mangi.eta.agent.model

import android.app.Application
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpRunTool
import io.github.mangi.eta.agent.prompt.PromptCustomization
import io.github.mangi.eta.agent.prompt.PromptCustomizationStore
import io.github.mangi.eta.agent.prompt.SystemPromptSegment
import io.github.mangi.eta.agent.runtime.AgentConversationRuntimeState
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.FrozenPrefixState
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.skill.SkillIndexEntry
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class AgentFrozenPrefixTest {
    private val config = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture",
        systemPrompt = "base system prompt", terminalTools = true, browserTools = true,
    )
    private val conversationId = "frozen-prefix-test"

    @Before
    fun initializePrefs() {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        clearPrefs()
    }

    @After
    fun clearPrefs() {
        Prefs.localAgentPreferences()!!.edit().clear().commit()
    }

    @Test
    fun firstTurnFreezesNativeGroupsAndLaterGroupUseStaysDeferredUntilCompaction() {
        val mode = Prefs.resolveToolLoadingMode(conversationId)
        val calls = mutableListOf<String>()
        val requests = mutableListOf<ProviderRequest>()
        var rounds = 0
        val first = AgentModelClient.complete(
            config, "Use the terminal",
            { call -> calls += call.name; AgentModelClient.ToolResult("web result") },
            toolLoadingMode = mode, toolLoadingConversationId = conversationId,
            mcpProjection = mcpSnapshot("initial"),
            provider = provider { request ->
                requests += request
                when (++rounds) {
                    1 -> {
                        assertEquals(Prefs.NativeToolGroups(setOf("terminal"), true), Prefs.nativeToolGroups(conversationId))
                        response(AgentToolGroupCatalog.USE_GROUP, """{"group":"web"}""")
                    }
                    2 -> response(AgentToolGroupCatalog.CALL, """{"name":"fetch_url","arguments":{"url":"https://example.invalid"}}""")
                    else -> response()
                }
            },
        )
        assertTrue("web" in groupIds(requests.first()))
        assertFalse("terminal" in groupIds(requests.first()))
        assertEquals(1, requests.map { it.tools.toString() }.distinct().size)
        val history = first.contextSnapshot!!.messages
        assertTrue("web" in AgentToolGroups.openedGroupsFromHistory(history, emptyList()))
        val second = run(prompt = "Use the browser", history = history, mode = mode).first
        assertEquals(requests.first().tools.toString(), second.tools.toString())
        assertEquals(Prefs.NativeToolGroups(setOf("terminal"), true), Prefs.nativeToolGroups(conversationId))

        Prefs.unlockToolLoadingModeAtCompaction(conversationId)
        val refreshed = run(history = history, mode = Prefs.resolveToolLoadingMode(conversationId)).first
        assertEquals(Prefs.NativeToolGroups(setOf("web"), true), Prefs.nativeToolGroups(conversationId))
        assertTrue("fetch_url" in AgentToolDirectory.schemas(refreshed.tools))
        assertFalse("web" in groupIds(refreshed))
        assertEquals(listOf("fetch_url"), calls)
    }

    @Test
    fun runtimeStateRoundTripFreezesThePromptAndToolsUntilAnEpochInputChanges() {
        val mode = Prefs.resolveToolLoadingMode(conversationId)
        val (first, captured) = run(mode = mode)
        val state = AgentConversationRuntimeState(frozenPrefix = captured)
        val restored = AgentConversationRuntimeState.decode(state.encode()).frozenPrefix!!
        assertEquals(captured, restored)
        assertTrue(restored.prompt.terminalExecutionDescription!!.contains(JSONObject.quote("/workspace/initial")))
        assertTrue(restored.prompt.skillCatalogSummary.contains("skill-initial"))
        assertTrue(restored.prompt.deferredToolIndex!!.contains("mcp:server_initial"))
        val firstSegments = (0 until first.messages.length()).map(first.messages::getJSONObject)
            .filterIsInstance<EditableSystemMessage>().associate { it.segment to it.getString("content") }
        assertEquals(restored.prompt.terminalExecutionDescription, firstSegments.getValue(SystemPromptSegment.TERMINAL_ENV))
        assertEquals(restored.prompt.deferredToolIndex, firstSegments.getValue(SystemPromptSegment.DEFERRED_TOOLS))
        assertTrue("mcp:server_initial" in groupIds(first))
        val history = listOf(AgentModelClient.ConversationMessage("user", "an earlier turn"))
        val (next, reused) = run(history = history, frozen = restored, changedEnvironment = true, mode = mode)
        assertEquals(null, reused)
        assertEquals(systemMessages(first), systemMessages(next))
        assertEquals("Published tools, including tools_use_group enum", first.tools.toString(), next.tools.toString())

        fun assertRefreshed(request: ProviderRequest, prefix: FrozenPrefixState?) {
            assertNotEquals(restored.epoch, prefix!!.epoch)
            assertTrue(prefix.capabilities.rootAvailable)
            assertTrue(prefix.prompt.terminalExecutionDescription!!.contains(JSONObject.quote("/workspace/changed")))
            assertTrue(prefix.prompt.skillCatalogSummary.contains("skill-changed"))
            assertNotEquals(systemMessages(first), systemMessages(request))
        }

        val (modelChanged, newModel) = run(history = history, frozen = restored, changedEnvironment = true,
            modelConfig = config.copy(model = "other-model"), mode = mode)
        assertRefreshed(modelChanged, newModel)

        assertTrue(PromptCustomizationStore.save(PromptCustomization(
            enabled = true, segmentOverrides = mapOf(SystemPromptSegment.BASE.id to "new base prompt"),
        )))
        val (promptChanged, newPrompt) = run(history = history, frozen = restored, changedEnvironment = true, mode = mode)
        assertRefreshed(promptChanged, newPrompt)
        assertTrue(systemMessages(promptChanged).contains("new base prompt"))
        assertTrue(PromptCustomizationStore.save(PromptCustomization()))

        val compactedHistory = history + AgentModelClient.ConversationMessage(
            "assistant", "Compacted history", contextSummary = true, compactionEpochId = "epoch-after-compaction",
        )
        val (compacted, newEpoch) = run(history = compactedHistory, frozen = restored, changedEnvironment = true, mode = mode)
        assertRefreshed(compacted, newEpoch)
        assertTrue(newEpoch!!.prompt.deferredToolIndex!!.contains("mcp:server_changed"))
        assertTrue("mcp:server_changed" in groupIds(compacted))
        assertFalse("mcp:server_initial" in groupIds(compacted))

        val (eager, newExposure) = run(history = history, frozen = restored, changedEnvironment = true,
            mode = mode, mcpDeferred = false)
        assertRefreshed(eager, newExposure)
        assertTrue(AgentToolDirectory.schemas(eager.tools).keys.any { it.startsWith("mcp_changed_") })

        val (off, newMode) = run(history = history, frozen = restored, changedEnvironment = true, mode = "off")
        assertRefreshed(off, newMode)
        assertFalse(systemMessages(off).contains("mcp:server_initial"))
    }

    private fun run(
        prompt: String = "Hello",
        history: List<AgentModelClient.ConversationMessage> = emptyList(),
        frozen: FrozenPrefixState? = null,
        changedEnvironment: Boolean = false,
        mode: String,
        mcpDeferred: Boolean = true,
        modelConfig: AgentModelClient.ModelConfig = config,
    ): Pair<ProviderRequest, FrozenPrefixState?> {
        val variant = if (changedEnvironment) "changed" else "initial"
        lateinit var request: ProviderRequest
        var captured: FrozenPrefixState? = null
        AgentModelClient.complete(
            modelConfig, prompt, { error("Unexpected tool call") },
            history = history, frozenPrefix = frozen, onFrozenPrefix = { captured = it },
            toolLoadingMode = mode, toolLoadingConversationId = conversationId,
            mcpDeferred = mcpDeferred, mcpProjection = mcpSnapshot(variant),
            capabilitiesProvider = {
                AgentToolCapabilities(rootAvailable = changedEnvironment, nfcAvailable = changedEnvironment,
                    accessibilityAvailable = !changedEnvironment, notificationsAllowed = !changedEnvironment)
            },
            executionContext = TerminalExecutionContext(TerminalEnvironment.ALPINE, null, "/workspace/$variant"),
            skillContext = SkillContext(listOf(SkillIndexEntry(
                id = "skill-$variant", name = "Skill $variant", description = "Fixture",
                rootPath = "/workspace/$variant", skillFilePath = "/workspace/$variant/SKILL.md",
                hasScripts = false, hasReferences = false, hasAssets = false, hasEvals = false,
            ))),
            provider = provider { current ->
                request = current
                response()
            },
        )
        return request to captured
    }

    private fun mcpSnapshot(variant: String) = McpRunSnapshot(listOf(McpRunTool(
        "mcp_${variant}_lookup_12345678",
        McpServerSetting(variant, "Server $variant", "https://example.invalid/mcp"),
        McpToolDefinition("lookup", inputSchemaJson = """{"type":"object"}"""), null,
    )))

    private fun systemMessages(request: ProviderRequest): String =
        (0 until request.messages.length()).map(request.messages::getJSONObject)
            .filter { it.optString("role") == "system" }.joinToString()

    private fun groupIds(request: ProviderRequest): List<String> {
        val ids = AgentToolDirectory.schemas(request.tools).getValue(AgentToolGroupCatalog.USE_GROUP)
            .getJSONObject("function").getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("group").getJSONArray("enum")
        return (0 until ids.length()).map(ids::getString)
    }

    private fun provider(complete: (ProviderRequest) -> ProviderResponse) = object : AgentProviderClient {
        override val id = "frozen-prefix"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, true, true, false, false)
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit) =
            complete(request)
    }

    private fun response(name: String? = null, arguments: String = "{}"): ProviderResponse {
        val message = JSONObject().put("role", "assistant").put("content", if (name == null) "done" else "")
        if (name != null) {
            message.put("tool_calls", JSONArray().put(JSONObject().put("id", name).put("type", "function")
                .put("function", JSONObject().put("name", name).put("arguments", arguments))))
        }
        return ProviderResponse(message.put("finish_reason", if (name == null) "stop" else "tool_calls"))
    }
}
