package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.catalog.AgentToolDirectory
import io.github.mangi.eta.agent.model.catalog.AgentToolGroups
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.eta.agent.memory.openviking.OpenVikingOpening
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.skill.SkillIndexEntry
import io.github.mangi.eta.agent.prompt.PromptCustomization
import io.github.mangi.eta.agent.runtime.AgentConversationRuntimeState
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.FrozenPrefixState
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentFrozenPrefixTest {
    private val config = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture",
        systemPrompt = "base system prompt", terminalTools = true, autoCompactionEnabled = false,
    )
    private val history = listOf(AgentModelClient.ConversationMessage("user", "earlier turn"))

    @Test
    fun storedPrefixReplaysByteForByteUntilConfigurationOrCompactionChanges() {
        val first = run(config)
        val runtime = AgentConversationRuntimeState(frozenPrefix = first.prefix)
        val restored = checkNotNull(AgentConversationRuntimeState.decode(runtime.encode()).frozenPrefix)
        assertEquals(first.prefix, restored)

        val replayed = run(config, restored, history)
        assertEquals(first.system, replayed.system)
        assertEquals(first.tools, replayed.tools)

        val changed = run(config.copy(systemPrompt = "changed configuration"), restored, history)
        assertNotEquals(first.prefix.epoch, changed.prefix.epoch)
        assertTrue(changed.system.contains("changed configuration"))

        val afterCompaction = run(config, restored, history + AgentModelClient.ConversationMessage(
            "assistant", "summary", contextSummary = true, compactionEpochId = "completed-compaction",
        ))
        assertEquals("completed-compaction", afterCompaction.prefix.epoch.compactionEpoch)
    }

    @Test
    fun remotePersonaComesFromTheEncryptedCachePathOnEveryRunAndStaysOutOfRuntimeMetadata() {
        val persona = OpenVikingOpening.SystemPrompt(soul = "private soul", identity = "private identity")
        val first = run(config, persona = persona)
        assertTrue(first.system.contains("private identity"))
        assertTrue(first.system.contains("private soul"))
        val state = AgentConversationRuntimeState(frozenPrefix = first.prefix)
        assertFalse(state.encode().contains("private soul"))
        assertFalse(state.encode().contains("private identity"))
        val replayed = run(config, first.prefix, history, persona = persona)
        assertEquals(first.system, replayed.system)
        assertEquals(first.tools, replayed.tools)
    }

    @Test
    fun resumedPrefixTracksExternalMemoryEditsAndFilteredSkills() {
        val pin = AgentMemoryContextBuilder.empty(null).copy(revision = "r1", coreContent = "prior content")
        val skills = SkillContext(listOf(SkillIndexEntry(
            id = "index-fixture", name = "Fixture", description = "fixture",
            rootPath = "/skills/fixture", skillFilePath = "/skills/fixture/SKILL.md",
            hasScripts = false, hasReferences = false, hasAssets = false, hasEvals = false,
        )))
        val first = run(config, memory = pin, skills = skills)
        val edited = pin.copy(revision = "r2", coreContent = "updated content")
        val refreshed = run(config, first.prefix, history, memory = edited, skills = skills)
        assertNotEquals(first.prefix.epoch, refreshed.prefix.epoch)
        assertFalse(refreshed.system.contains("prior content"))
        assertTrue(refreshed.system.contains("updated content"))
        assertTrue(refreshed.system.contains("index-fixture"))
        val filtered = run(config, refreshed.prefix, history, memory = edited)
        assertNotEquals(refreshed.prefix.epoch, filtered.prefix.epoch)
        assertFalse(filtered.system.contains("index-fixture"))
        assertTrue(filtered.system.contains("updated content"))
    }

    @Test
    fun deferredIndexAndDeclarationsAreFrozenAcrossResumedTurns() {
        val browserConfig = config.copy(browserTools = true)
        val first = run(browserConfig, mode = "search")
        val resumed = run(
            browserConfig, frozen = first.prefix, mode = "search", history = listOf(
                AgentModelClient.ConversationMessage("user", "first"),
                AgentModelClient.ConversationMessage(
                    "assistant", toolCallsJson = """[{"id":"group","function":{"name":"tools_use_group","arguments":"{}"}}]""",
                ),
                AgentModelClient.ConversationMessage("tool", """{"ok":true,"group":"web"}""", toolCallId = "group"),
            ),
        )
        assertTrue(first.system.contains(AgentToolGroups.INDEX_HEADING))
        assertEquals(first.system, resumed.system)
        assertEquals(first.tools, resumed.tools)
        assertFalse(AgentToolDirectory.schemas(JSONArray(resumed.tools)).containsKey("fetch_url"))
    }

    @Test
    fun customizationInvalidatesTheFrozenPrefixAndItsMetadataRoundTrips() {
        val first = run(config)
        val customization = PromptCustomization(true, mapOf("base" to "edited identity", "core" to "edited core"))
        val edited = run(config, frozen = first.prefix, history = history, customization = customization)
        assertNotEquals(first.prefix.epoch, edited.prefix.epoch)
        assertTrue(edited.system.contains("edited core"))
        assertEquals(listOf("base", "core"), edited.prefix.prompt.segmentMetadata.values
            .filter { it.overridden }.map { it.id })
        val stored = checkNotNull(AgentConversationRuntimeState.decode(
            AgentConversationRuntimeState(frozenPrefix = edited.prefix).encode(),
        ).frozenPrefix)
        val replayed = run(config, frozen = stored, history = history, customization = customization)
        assertEquals(edited.prefix, replayed.prefix)
        assertEquals(edited.system, replayed.system)
        assertEquals(edited.tools, replayed.tools)

        val reset = run(config, frozen = edited.prefix, history = history)
        assertEquals(first.prefix.epoch, reset.prefix.epoch)
        assertEquals(first.system, reset.system)
        assertEquals(first.tools, reset.tools)
    }

    @Test
    fun appFunctionProviderChangesInvalidateNativeAndDeferredPrefixes() {
        val available = AgentToolCapabilities(rootAvailable = true, appFunctionProviders = listOf("com.example.notes"))
        val empty = available.copy(appFunctionProviders = emptyList())
        for (mode in listOf("off", "group")) {
            val enabled = config.copy(deviceDirectTools = true)
            val first = run(enabled, mode = mode, capabilities = available)
            assertTrue((first.system + first.tools).contains("app_functions"))
            val gone = run(enabled, first.prefix, history, mode = mode, capabilities = empty)
            assertNotEquals(first.prefix.epoch, gone.prefix.epoch)
            assertFalse((gone.system + gone.tools).contains("app_functions"))
            val restored = run(enabled, gone.prefix, history, mode = mode, capabilities = available)
            assertEquals(first.prefix.epoch, restored.prefix.epoch)
            assertEquals(first.tools, restored.tools)
        }
    }

    private data class Result(val system: String, val tools: String, val prefix: FrozenPrefixState)

    private fun run(
        config: AgentModelClient.ModelConfig,
        frozen: FrozenPrefixState? = null,
        history: List<AgentModelClient.ConversationMessage> = emptyList(),
        mode: String = "off",
        persona: OpenVikingOpening.SystemPrompt? = null,
        memory: AgentMemoryContext = AgentMemoryContext.DISABLED,
        skills: SkillContext = SkillContext.EMPTY,
        customization: PromptCustomization = PromptCustomization(),
        capabilities: AgentToolCapabilities = AgentToolCapabilities(rootAvailable = true),
    ): Result {
        var published = frozen
        lateinit var captured: ProviderRequest
        val provider = object : AgentProviderClient {
            override val id = "fixture"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)
            override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                captured = request.copy(messages = request.messages.toList())
                return ProviderResponse(AgentMessage.assistant(content = "answer"))
            }
        }
        AgentModelClient.complete(config, "current turn", { error("Unexpected tool") },
            provider = provider, history = history, frozenPrefix = frozen, onFrozenPrefix = { published = it },
            toolLoadingMode = mode,
            memoryContext = memory,
            skillContext = skills,
            promptCustomization = customization,
            capabilitiesProvider = { capabilities },
            openVikingEnabled = persona != null, openVikingPrewarm = persona?.let { prompt -> { _ -> prompt } },
        )
        val systems = captured.messages.filterIsInstance<AgentMessage.System>()
            .map { JSONObject().put("role", "system").put("content", it.content) }
        return Result(JSONArray(systems).toString(), captured.tools.toOpenAiJsonArray().toString(), checkNotNull(published))
    }
}
