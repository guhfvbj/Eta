package io.github.mangi.eta.agent.model

import android.app.Application
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.prompt.PromptCustomization
import io.github.mangi.eta.agent.prompt.PromptCustomizationStore
import io.github.mangi.eta.agent.prompt.PromptPreset
import io.github.mangi.eta.agent.prompt.PromptPresetRepository
import io.github.mangi.eta.agent.prompt.SystemPromptDefault
import io.github.mangi.eta.agent.prompt.SystemPromptSegment
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.screens.prompts.PromptEditDiff
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class PromptStudioIntegrationTest {
    private val config = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1", apiKey = "test", model = "test-model",
        systemPrompt = "Provider identity", terminalTools = true, browserTools = true,
    )

    @Before
    fun setUp() {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        Prefs.localAgentPreferences()!!.edit().clear().commit()
    }

    @After
    fun tearDown() {
        Prefs.localAgentPreferences()!!.edit().clear().commit()
    }

    @Test
    fun disabledCustomizationLeavesTheOfficialPromptByteForByteUnchanged() {
        val baseline = system(PromptCustomization())
        val disabled = system(PromptCustomization(
            enabled = false,
            segmentOverrides = mapOf("base" to "Ignored identity", "core" to "Ignored rules", "web" to ""),
        ))
        assertEquals(baseline.toString(), disabled.toString())
    }

    @Test
    fun customizationReplacesOnlySelectedSegmentsAndSkipsInactiveOverrides() {
        val baseline = system(PromptCustomization())
        val edited = system(PromptCustomization(
            enabled = true,
            segmentOverrides = mapOf("base" to "", "web" to "Custom web rules", "memory" to "Inactive memory rules"),
        ))
        assertFalse(edited.contents().contains("Provider identity"))
        assertFalse(edited.contents().contains("Inactive memory rules"))
        assertEquals(baseline.getJSONObject(1).getString("content"), edited.contents().first())
        assertEquals(SystemPromptSegment.MODEL_IDENTITY, (edited.getJSONObject(0) as EditableSystemMessage).segment)
        val web = (0 until edited.length()).map(edited::getJSONObject)
            .filterIsInstance<EditableSystemMessage>().single { it.segment == SystemPromptSegment.WEB }
        assertEquals("Custom web rules", web.getString("content"))
        assertTrue(web.overridden)
        assertFalse(web.has("segment"))
    }

    @Test
    fun editDiffDetectsEqualLengthChangesAndSkipsInactiveSegments() {
        val defaults = listOf(SystemPromptDefault(SystemPromptSegment.CORE, "old"))
        val draft = PromptCustomization(enabled = true, segmentOverrides = mapOf("core" to "new", "terminal" to "edit"))
        val diff = PromptEditDiff.of(defaults, PromptCustomization(), draft)
        assertEquals(listOf(PromptEditDiff.SegmentDelta(SystemPromptSegment.CORE, 3, 3)), diff.changedSegments)
        assertTrue(PromptEditDiff.of(defaults, PromptCustomization(), draft.copy(enabled = false)).changedSegments.isEmpty())
    }

    @Test
    fun presetImportAndRenamePersistDraftOverridesAndResetRestoresVersionZero() {
        val preset = PromptPreset("fixture", enabled = false, segmentOverrides = mapOf("core" to "", "web" to "draft"))
        val applied = PromptPresetRepository.importAndApply(preset)!!
        assertEquals(applied, PromptCustomizationStore.load())
        assertEquals(preset.segmentOverrides, applied.segmentOverrides)
        assertFalse(applied.enabled)
        assertEquals(1, applied.version)
        assertEquals(preset, PromptPresetRepository.imported().single())
        val renamed = preset.copy(name = "renamed")
        assertTrue(PromptPresetRepository.upsert(renamed, previousName = preset.name))
        assertEquals(renamed, PromptPresetRepository.imported().single())
        assertTrue(PromptPresetRepository.removeImported(renamed.name))
        assertTrue(PromptPresetRepository.imported().isEmpty())
        assertTrue(PromptCustomizationStore.save(applied.resetToDefault()))
        val reset = PromptCustomizationStore.load()
        assertEquals(0, reset.version)
        assertTrue(reset.segmentOverrides.isEmpty())
        assertTrue(reset.history.isEmpty())
    }

    @Test
    fun directoryStillUsesCapabilitySettingsAndPerToolDisables() {
        Prefs.localAgentPreferences()!!.edit()
            .putString(Prefs.Keys.AGENT_DISABLED_TOOLS_JSON, "[\"tasks_run\"]").commit()
        val additional = JSONArray().put(schema("mcp_example"))
        val names = directory(additional).names()
        assertTrue("tasks_list" in names)
        assertTrue("mcp_example" in names)
        assertFalse("tasks_run" in names)
        assertTrue("tasks_run" in directory(additional, disabledTools = emptySet()).names())
        assertEquals(0, directory(additional, rewriteReply = true).length())
    }

    @Test
    fun roleplayDirectoryDoesNotExposeTaskManagement() {
        val tools = directory(JSONArray(), memoryWritable = false).names()
        assertFalse(tools.any { it.startsWith("tasks_") })
    }

    @Test
    fun deletingConversationClearsItsToolSessionState() {
        val context = RuntimeEnvironment.getApplication()
        val sessions = context.getSharedPreferences("eta_tool_sessions", 0)
        sessions.edit().putString("mode_conversation", "search")
            .putString("opened_conversation", "mcp:one")
            .putString("groups_conversation", "mcp:one")
            .putString("mode_other", "group").commit()
        AgentFeaturePreferences.clearConversation("conversation", context)
        assertFalse(sessions.contains("mode_conversation"))
        assertFalse(sessions.contains("opened_conversation"))
        assertFalse(sessions.contains("groups_conversation"))
        assertEquals("group", sessions.getString("mode_other", null))
    }

    private fun system(customization: PromptCustomization) = AgentPromptBuilder.buildSystemMessages(
        config, SkillContext.EMPTY, AgentMemoryContext.DISABLED, rootAvailable = true,
        customization = customization,
    )

    private fun directory(
        additional: JSONArray, disabledTools: Set<String> = Prefs.disabledTools(),
        memoryWritable: Boolean = true, rewriteReply: Boolean = false,
    ) = AgentToolDirectory.build(
        terminalTools = true, browserTools = true, deviceDirectTools = true,
        deviceSensitiveReadTools = true, deviceSensitiveActionTools = true,
        skillGitHubDiscovery = true, skillGitHubInstall = true, memoryTools = true,
        memoryWritable = memoryWritable, capabilities = AgentToolCapabilities(rootAvailable = true),
        localWebSearch = true, disabledTools = disabledTools,
        additionalTools = additional, rewriteReply = rewriteReply,
    )

    private fun schema(name: String) = JSONObject().put("type", "function").put(
        "function", JSONObject().put("name", name).put("parameters", JSONObject().put("type", "object")),
    )
    private fun JSONArray.names() = (0 until length()).map {
        getJSONObject(it).getJSONObject("function").getString("name")
    }.toSet()
    private fun JSONArray.contents() = (0 until length()).map { getJSONObject(it).getString("content") }
}
