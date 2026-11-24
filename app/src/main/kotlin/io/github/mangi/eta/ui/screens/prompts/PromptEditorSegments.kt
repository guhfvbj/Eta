package io.github.mangi.eta.ui.screens.prompts

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.eta.agent.model.AgentModelClient
import io.github.mangi.eta.agent.model.AgentOpenVikingToolCatalog
import io.github.mangi.eta.agent.model.AgentProgressiveTools
import io.github.mangi.eta.agent.model.AgentPromptBuilder
import io.github.mangi.eta.agent.model.AgentToolDirectory
import io.github.mangi.eta.agent.openviking.OpenVikingContextCache
import io.github.mangi.eta.agent.openviking.OpenVikingOpening
import io.github.mangi.eta.agent.prompt.SystemPromptDefault
import io.github.mangi.eta.agent.runtime.AgentRuntimePolicy
import io.github.mangi.eta.agent.skill.SkillCompatibilityChecker
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.repository.AgentMemoryException
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.OpenVikingSecretStore
import io.github.mangi.eta.data.repository.OpenVikingSecretsUnavailable
import io.github.mangi.eta.data.repository.OpenVikingSettingsRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

private var cachedEnvironment by mutableStateOf<List<SystemPromptDefault>>(emptyList())

/** The overview warms the live defaults before entry into the editor. */
@Composable
internal fun rememberPromptEditorSegments(): List<SystemPromptDefault> {
    val context = LocalContext.current.applicationContext
    val root by RootAccess.state.collectAsState()
    PromptResumeEffect(context, root.isGranted) {
        cachedEnvironment = withContext(Dispatchers.IO) { loadEnvironment(context) }
    }
    return cachedEnvironment
}

private suspend fun loadEnvironment(context: Context): List<SystemPromptDefault> {
    val permissions = AgentRuntimePolicy.permissions(Prefs.localAgentPreferences())
    val config = (RuntimeConfigRepository.currentRuntimeConfig(readOnly = true) ?: AgentModelClient.loadConfig()).copy(
        apiKey = "",
        customHeaders = emptyList(),
        customBody = emptyList(),
        extraBodyJson = "",
        supportsSearchSuggestions = true,
        terminalTools = permissions.terminalTools,
        browserTools = permissions.browserTools,
        deviceDirectTools = permissions.deviceDirectTools,
        deviceSensitiveReadTools = permissions.deviceSensitiveReadTools,
        deviceSensitiveActionTools = permissions.deviceSensitiveActionTools,
        subagentTools = permissions.subagentTools,
    )
    val capabilities = AgentToolCapabilities.capture(context)
    val openViking = OpenVikingSettingsRepository.settings()
    val openVikingActive = OpenVikingSettingsRepository.isActive(context, openViking)
    val memoryContext = if (!openVikingActive && AgentMemoryRepository.isEnabled()) {
        try {
            AgentMemoryContextBuilder.build(AgentMemoryRepository.snapshot(readOnly = true), config.contextWindow)
        } catch (_: AgentMemoryException) {
            AgentMemoryContextBuilder.empty(config.contextWindow)
        }
    } else AgentMemoryContext.DISABLED
    val skillContext = SkillContext(
        installedSkills = SkillRuntime.createIndexService(context).listInstalledSkills(readOnly = true)
            .filter { SkillCompatibilityChecker.evaluate(it).available },
    )
    val mode = Prefs.toolLoadingMode()
    val progressiveEnabled = mode != Prefs.Keys.TOOL_LOADING_MODE_OFF
    val mcp = if (progressiveEnabled && Prefs.mcpToolExposureDeferred()) McpRunSnapshot.loadCached()
        else McpRunSnapshot.EMPTY
    val directory = AgentToolDirectory.buildForRun(
        config = config,
        capabilities = capabilities,
        memoryEnabled = memoryContext.enabled,
        openVikingTools = if (openVikingActive) AgentOpenVikingToolCatalog.allowedNames(openViking) else emptySet(),
        additionalTools = JSONArray().also(mcp::appendModelTools),
        recipesViaCall = progressiveEnabled,
    )
    val progressive = if (progressiveEnabled) AgentProgressiveTools(
        mode = mode,
        dynamicGroups = mcp.deferredGroups(),
        nativeGroups = emptySet(),
        initialOpened = emptySet(),
        recipeSchema = null,
    ) else null
    val publishedTools = progressive?.project(directory) ?: directory
    val openVikingTools = AgentToolDirectory.schemas(publishedTools).keys.intersect(AgentOpenVikingToolCatalog.names)
    val promptConnection = openViking.connectionId()?.takeIf { openVikingActive && openViking.soulPromptEnabled }
    val openVikingPrompt = if (promptConnection != null) {
        val cache = OpenVikingContextCache(EtaDatabase.get(context), OpenVikingSecretStore(context))
        try {
            OpenVikingOpening.SystemPrompt(
                soul = cache.cachedPromptFile(promptConnection, OpenVikingOpening.PromptFile.SOUL).orEmpty(),
                identity = cache.cachedPromptFile(promptConnection, OpenVikingOpening.PromptFile.IDENTITY).orEmpty(),
            )
        } catch (_: OpenVikingSecretsUnavailable) {
            OpenVikingOpening.SystemPrompt()
        }
    } else OpenVikingOpening.SystemPrompt()

    val prefix = AgentPromptBuilder.snapshotPrompt(
        config = config,
        skillContext = skillContext,
        memoryContext = memoryContext,
        rootAvailable = capabilities.rootAvailable,
        executionContext = if (config.terminalTools) TerminalRuntime.executionContext(context) else null,
        deferredToolIndex = progressive?.indexMessage(),
        openVikingPrompt = openVikingPrompt,
    )
    return AgentPromptBuilder.editableSegments(
        config = config,
        memoryEnabled = memoryContext.enabled,
        rootAvailable = capabilities.rootAvailable,
        roleplay = false,
        openVikingEnabled = openVikingActive,
        openVikingToolNames = openVikingTools,
        prefix = prefix,
    )
}
