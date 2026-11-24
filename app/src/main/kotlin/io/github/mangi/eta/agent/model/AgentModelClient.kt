package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.prompt.PromptCustomization
import io.github.mangi.eta.agent.prompt.PromptCustomizationStore
import io.github.mangi.eta.agent.runtime.AgentEvent
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.FrozenPrefixState
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.roleplay.RoleplayRunContext
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.data.model.AnthropicProviderSetting
import io.github.mangi.eta.data.model.CustomBody
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ModelReasoningCapabilities
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.provider.BuiltinProviders
import io.github.mangi.eta.data.provider.GeminiModelCapabilities
import io.github.mangi.eta.data.provider.ProviderSourceRegistry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.openviking.OpenVikingOpening
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

internal object AgentModelClient {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val traceFormatter = AgentTraceFormatter()

    interface McpToolProjection {
        fun deferredGroups(): List<AgentToolGroup>
        fun appendTools(destination: JSONArray, openedGroupIds: Set<String>?)

    }

    fun loadConfig(): ModelConfig {
        val runtimeJson = Prefs.getString(Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON)
        if (runtimeJson.isNotBlank()) {
            runCatching {
                json.decodeFromString<ModelConfig>(runtimeJson)
            }.getOrNull()?.let { runtime ->
                val thinkingAllowed = Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED)
                val effort = if (thinkingAllowed) {
                    runtime.effectiveReasoningEffort
                } else {
                    ReasoningEffort.OFF
                }
                return runtime.copy(
                    terminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
                    browserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
                    deviceDirectTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
                    deviceSensitiveReadTools =
                        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
                    deviceSensitiveActionTools =
                        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
                    thinkingEnabled = effort.enablesReasoning,
                    reasoningEffort = effort,
                    autoCompactionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
                    subagentTools = Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
                )
            }
        }
        return ModelConfig(
            providerId = "builtin-openai",
            providerName = "OpenAI",
            providerType = ProviderTypes.OPENAI_COMPATIBLE,
            providerSourceType = ProviderSourceRegistry.resolve(
                providerId = "builtin-openai",
                baseUrl = "https://api.openai.com/v1",
                providerType = ProviderTypes.OPENAI_COMPATIBLE,
            ),
            baseUrl = "https://api.openai.com/v1",
            apiKey = "",
            model = "gpt-5.5",
            modelDisplayName = "GPT-5.5",
            systemPrompt = BuiltinProviders.DEFAULT_SYSTEM_PROMPT,
            autoCompactionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
            subagentTools = Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
            terminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
            browserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
            deviceDirectTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
            deviceSensitiveReadTools =
                Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
            deviceSensitiveActionTools =
                Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
            thinkingEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED),
            reasoningEffort = ReasoningEffort.fromLegacy(
                Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED)
            ),
        )
    }

    fun complete(
        config: ModelConfig,
        prompt: String,
        toolExecutor: ToolExecutor,
        images: List<ModelImage> = emptyList(),
        history: List<ConversationMessage> = emptyList(),
        provider: AgentProviderClient = ProviderClientFactory.getClient(config),
        runController: AgentRunController = AgentRunController(),
        skillContext: SkillContext = SkillContext.EMPTY,
        memoryContext: AgentMemoryContext = AgentMemoryContext.DISABLED,
        additionalTools: JSONArray = JSONArray(),
        executionContext: TerminalExecutionContext? = null,
        capabilitiesProvider: () -> AgentToolCapabilities = { AgentToolCapabilities(rootAvailable = false) },
        sessionId: String = java.util.UUID.randomUUID().toString(),
        compactOnly: Boolean = false,
        operationId: String = sessionId,
        initialUserMessageId: String = "user-$operationId",
        initialSupplementIndex: Int = 0,
        roleplayContext: RoleplayRunContext? = null,
        rewriteReply: Boolean = false,
        assistantScreenContext: String = "",
        toolFilter: ((JSONArray) -> JSONArray)? = null,
        mcpProjection: McpToolProjection? = null,
        mcpDeferred: Boolean = true,
        toolLoadingMode: String = Prefs.Keys.TOOL_LOADING_MODE_OFF,
        toolLoadingConversationId: String? = null,
        recipeToolsProvider: (AgentToolCapabilities) -> JSONArray = { JSONArray() },
        frozenPrefix: FrozenPrefixState? = null,
        onFrozenPrefix: (FrozenPrefixState) -> Unit = {},
        maxToolRounds: Int? = null,
        initialTokenBaseline: AgentContextTokenBaseline? = null,
        onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
        onTranscript: (List<ConversationMessage>) -> Unit = {},
        requestContext: AgentRequestContext? = null,
        openVikingToolNames: Set<String> = emptySet(),
        openVikingEnabled: Boolean = false,
        openVikingPrewarm: ((Set<String>) -> OpenVikingOpening.SystemPrompt)? = null,
        openVikingPromptAfterCompaction: (() -> OpenVikingOpening.SystemPrompt?)? = null,
        onEvent: (AgentEvent) -> Unit = {},
    ): ModelResponse.Text {
        config.validate()
        val customization = PromptCustomizationStore.load()
        val epoch = FrozenPrefixState.Epoch(
            modelKey = "${config.providerId}:${AgentTokenEstimator.modelKey(config)}",
            customizationRevision = prefixRevision(config, customization, memoryContext.enabled, openVikingEnabled),
            toolLoadingMode = toolLoadingMode,
            mcpDeferred = mcpDeferred,
            compactionEpoch = history.lastOrNull { it.contextSummary }?.compactionEpochId.orEmpty(),
        )
        val savedPrefix = frozenPrefix?.takeIf { history.isNotEmpty() && it.epoch == epoch && !rewriteReply }
        val prefixCapabilities = savedPrefix?.capabilities ?: capabilitiesProvider()
        val suffixMode = toolLoadingMode != Prefs.Keys.TOOL_LOADING_MODE_OFF &&
            toolFilter == null && !rewriteReply
        val recipesEnabled = roleplayContext == null && toolFilter == null && !rewriteReply
        val dynamicGroups = mcpProjection?.deferredGroups().orEmpty()
        val extraTools = JSONArray(additionalTools.toString()).also { mcpProjection?.appendTools(it, null) }

        fun fullDirectory(capabilities: AgentToolCapabilities, recipes: JSONArray): JSONArray =
            AgentToolDirectory.buildForRun(
                config = config,
                memoryEnabled = memoryContext.enabled,
                memoryWritable = roleplayContext == null,
                openVikingTools = if (roleplayContext == null) openVikingToolNames else emptySet(),
                capabilities = capabilities,
                additionalTools = extraTools,
                recipeTools = recipes,
                recipesEnabled = recipesEnabled,
                recipesViaCall = suffixMode,
                toolFilter = toolFilter,
                rewriteReply = rewriteReply,
            )

        fun recipeSchemas(capabilities: AgentToolCapabilities): JSONArray =
            if (!recipesEnabled) JSONArray() else JSONArray().also { tools ->
                val disabled = Prefs.disabledTools()
                AgentToolDirectory.schemas(recipeToolsProvider(capabilities)).forEach { (name, schema) ->
                    if (Prefs.isToolEnabledInSet(name, disabled)) tools.put(schema)
                }
            }

        val recipes = if (recipesEnabled && !suffixMode && savedPrefix == null) recipeSchemas(prefixCapabilities)
            else JSONArray()
        val directory = if (suffixMode || savedPrefix == null) fullDirectory(prefixCapabilities, recipes) else JSONArray()
        val initialOpened = if (suffixMode) AgentToolGroups.openedGroupsFromHistory(history, dynamicGroups) else emptySet()
        val nativeGroups = if (suffixMode) {
            savedPrefix?.nativeGroups ?: resolveNativeGroups(
                toolLoadingConversationId, prompt, history, initialOpened, toolNames(directory),
            )
        } else emptySet()
        val progressive = if (suffixMode) AgentProgressiveTools(
            toolLoadingMode, if (mcpDeferred) dynamicGroups else emptyList(),
            nativeGroups, initialOpened, recipeSchema = if (recipesEnabled) {
                { name -> AgentToolDirectory.schemas(recipeSchemas(capabilitiesProvider()))[name] }
            } else null,
        ) else null
        val frozenTools = savedPrefix?.let { JSONArray(it.publishedToolsJson) }
        val publishedTools = progressive?.project(directory, frozenTools) ?: frozenTools ?: directory
        val activeOpenVikingTools = toolNames(publishedTools).intersect(AgentOpenVikingToolCatalog.names)
        val useOpenVikingPrompt = openVikingEnabled && roleplayContext == null && !rewriteReply
        val openVikingPrompt = openVikingPrewarm?.takeIf { useOpenVikingPrompt }
            ?.invoke(activeOpenVikingTools) ?: OpenVikingOpening.SystemPrompt()
        var prefix = savedPrefix?.prompt ?: AgentPromptBuilder.snapshotPrompt(
            config, skillContext, memoryContext, prefixCapabilities.rootAvailable, executionContext,
            progressive?.indexMessage(), openVikingPrompt,
        )
        if (toolLoadingConversationId != null && savedPrefix == null && !rewriteReply) {
            onFrozenPrefix(FrozenPrefixState(epoch, prefixCapabilities, prefix, nativeGroups, publishedTools.toString()))
        }
        fun systemMessages() = AgentPromptBuilder.buildSystemMessages(
            config, memoryContext.enabled, prefixCapabilities.rootAvailable, roleplayContext, customization,
            openVikingEnabled, activeOpenVikingTools, prefix,
        )
        val messages = systemMessages()
        var systemCount = messages.length()
        AgentPromptBuilder.appendConversation(messages, history, prompt, images)
        if (rewriteReply) {
            messages.put(messages.length() - 1, AgentConversationCodec.userTextMessage(
                "请只改写下面这条角色回复，保持已有事实与实际工具结果，以当前角色设定改善表达。" +
                    "这不是重新执行任务；不得调用任何工具、重读设备、更新记忆或编造缺失证据。只输出替代正文。\n" +
                    "<reply_to_rewrite>\n$prompt\n</reply_to_rewrite>",
            ))
        } else if (!compactOnly) {
            messages.getJSONObject(messages.length() - 1).put("_eta_message_id", initialUserMessageId)
            AssistantScreenContextProjection.attach(messages.getJSONObject(messages.length() - 1), assistantScreenContext)
        }
        if (!compactOnly && config.providerType == ProviderTypes.GEMINI) {
            GeminiEphemeralState.markRunStart(messages.getJSONObject(messages.length() - 1))
        }
        if (compactOnly) messages.remove(messages.length() - 1)
        val transcript = JSONArray()
        fun replaceSystemMessages() {
            val system = systemMessages()
            val tail = (systemCount until messages.length()).map(messages::getJSONObject)
            while (messages.length() > 0) messages.remove(messages.length() - 1)
            for (index in 0 until system.length()) messages.put(system.getJSONObject(index))
            tail.forEach(messages::put)
            systemCount = system.length()
        }
        onEvent(
            AgentEvent.RunStarted(
                initialImages = images.size,
                initialImageBytes = images.sumOf { it.bytes },
                toolCount = publishedTools.length(),
                terminalTools = config.terminalTools
            )
        )
        fun dispatch(call: ToolCall): ToolResult {
            val unavailable = AgentToolRequirements.find(call.name)
                ?.let { capabilitiesProvider().unavailableCode(call.name) }
            return if (unavailable == null) toolExecutor.execute(call) else ToolResult(
                JSONObject().put("ok", false).put("code", unavailable)
                    .put("message", "该工具当前不可用（$unavailable），本次未执行").toString(),
            )
        }
        val loop = AgentLoop(
            transcript = transcript,
            systemCount = systemCount,
            systemCountProvider = { systemCount },
            dynamicToolGroups = dynamicGroups,
            operationId = operationId,
            onContextSnapshot = if (rewriteReply) ({ _ -> }) else onContextSnapshot,
            onTranscript = onTranscript,
            sessionId = sessionId,
            config = config,
            messages = messages,
            tools = publishedTools,
            provider = provider,
            toolExecutor = ToolExecutor { call -> progressive?.execute(call, ::dispatch) ?: dispatch(call) },
            runController = runController,
            traceFormatter = traceFormatter,
            onEvent = { event ->
                if (event is AgentEvent.ContextCompaction &&
                    event.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED) {
                    toolLoadingConversationId?.let(Prefs::unlockToolLoadingModeAtCompaction)
                }
                onEvent(event)
                if (useOpenVikingPrompt && !compactOnly && event is AgentEvent.ContextCompaction &&
                    event.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED) {
                    val next = openVikingPromptAfterCompaction?.invoke()
                    if (next != null && (next.soul != prefix.openVikingSoul || next.identity != prefix.openVikingIdentity)) {
                        prefix = prefix.copy(openVikingSoul = next.soul, openVikingIdentity = next.identity)
                        replaceSystemMessages()
                    }
                }
            },
            purpose = if (rewriteReply) ProviderRequestPurpose.REPLY_REWRITE else ProviderRequestPurpose.CHAT,
            omittedSystemSegments = if (customization.enabled) {
                customization.segmentOverrides.filterValues(String::isBlank).keys
            } else emptySet(),
            roleplayContext = roleplayContext,
            initialSupplementIndex = initialSupplementIndex,
            maxToolRounds = maxToolRounds,
            requestContext = if (roleplayContext == null) requestContext else null,
            initialTokenBaseline = initialTokenBaseline,
        )
        val result = try {
            if (compactOnly) loop.compactOnly() else loop.run()
        } catch (throwable: Throwable) {
            if (!rewriteReply) runCatching { loop.checkpointContext() }
            throw AgentModelExecutionException(
                cause = throwable,
                contextSnapshot = if (rewriteReply) null else loop.contextSnapshot(),
                reasoningContent = loop.reasoningSnapshot(),
                transcript = AgentToolBatchRecovery.completeInterrupted(AgentConversationCodec.transcript(transcript, 0)),
            )
        }
        return ModelResponse.Text(
            content = result.content,
            contextSnapshot = if (rewriteReply) null else loop.contextSnapshot(),
            reasoningContent = result.reasoningContent,
            transcript = AgentConversationCodec.transcript(transcript, 0),
        )
    }

    internal fun historyToolCalls(message: ConversationMessage): List<ToolCall> {
        if (message.toolCallsJson.isBlank()) return emptyList()
        val calls = runCatching { JSONArray(message.toolCallsJson) }.getOrNull() ?: return emptyList()
        return AgentConversationCodec.parseToolCalls(JSONObject().put("tool_calls", calls))
    }

    internal fun historyToolNames(history: List<ConversationMessage>): Set<String> =
        history.flatMap(::historyToolCalls).mapTo(linkedSetOf()) { call ->
            AgentToolGroupCatalog.target(call)?.name ?: call.name
        }

    private fun toolNames(tools: JSONArray): Set<String> = AgentToolDirectory.schemas(tools).keys

    private fun prefixRevision(
        config: ModelConfig,
        customization: PromptCustomization,
        memoryEnabled: Boolean,
        openVikingEnabled: Boolean,
    ): String {
        val settings = JSONArray(listOf(
            customization.enabled, customization.revision, config.systemPrompt,
            config.terminalTools, config.browserTools, config.subagentTools,
            config.usesHostedWebSearch, config.hostedWebSearchToolName, memoryEnabled, openVikingEnabled,
        ))
        return MessageDigest.getInstance("SHA-256").digest(settings.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun resolveNativeGroups(
        conversationId: String?,
        prompt: String,
        history: List<ConversationMessage>,
        historyGroups: Set<String>,
        availableTools: Set<String>,
    ): Set<String> {
        conversationId?.let(Prefs::nativeToolGroups)?.let { return it.groups }
        val eligible = AgentToolGroups.deferredGroups.filter { it.toolNames.any(availableTools::contains) }
            .mapTo(linkedSetOf()) { it.id }
        val used = historyGroups.intersect(eligible)
        val groups = if (history.none { it.role == "user" }) {
            used + AgentToolGroups.predictFromText(prompt, eligible::contains)
        } else used
        if (conversationId != null) Prefs.setNativeToolGroups(conversationId, groups, frozen = true)
        return groups
    }

    private fun ModelConfig.validate() {
        require(baseUrl.isNotBlank()) { "请先配置 API 地址" }
        when {
            authMode == ProviderAuthModes.API_KEY -> require(apiKey.isNotBlank()) { "请先配置 API Key" }
            ProviderAuthModes.isOAuth(authMode) -> {
                require(providerId.isNotBlank()) { "账号登录缺少服务商标识，请重新选择服务商" }
                require(apiKey.isEmpty()) { "账号登录配置不能包含 API Key" }
            }
            else -> error("不支持的服务商认证方式")
        }
        require(model.isNotBlank()) { "请先配置模型名" }
        require(
            reasoningCapabilities?.mandatory != true ||
                effectiveReasoningEffort != ReasoningEffort.OFF
        ) { "当前模型强制启用思考，不能选择 Off 或禁用思考权限" }
        if (extraBodyJson.isNotBlank()) {
            runCatching { JSONObject(extraBodyJson) }
                .getOrElse { throwable ->
                    error("额外请求体 JSON 无效：${throwable.message ?: throwable.javaClass.simpleName}")
                }
        }
    }

    fun buildUserHistoryMessage(
        text: String,
        images: List<ModelImage>,
        assistantScreenContext: String = "",
    ): ConversationMessage =
        AgentConversationCodec.fromJsonObject(AgentConversationCodec.userMessage(text, images).also {
            AssistantScreenContextProjection.attach(it, assistantScreenContext)
        })

    internal fun summarizeOpenUriArguments(argumentsJson: String): String =
        traceFormatter.summarizeOpenUriArguments(argumentsJson)

    internal fun summarizeBrowserToolArguments(argumentsJson: String): String =
        traceFormatter.summarizeBrowserArguments(argumentsJson)

    internal fun summarizeToolResult(toolName: String, result: ToolResult): String =
        traceFormatter.summarizeResult(toolName, result)

    @Serializable
    data class ModelConfig(
        val providerId: String = "",
        val providerName: String = "",
        val providerType: String = ProviderTypes.OPENAI_COMPATIBLE,
        val providerSourceType: String = "",
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val modelDisplayName: String = "",
        val contextWindow: Int? = null,
        val systemPrompt: String,
        val anthropicVersion: String = AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION,
        val openAiEndpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
        val hostedWebSearchEnabled: Boolean = false,
        val supportsSearchSuggestions: Boolean = false,
        val terminalTools: Boolean = false,
        val browserTools: Boolean = true,
        val deviceDirectTools: Boolean = true,
        val deviceSensitiveReadTools: Boolean = false,
        val deviceSensitiveActionTools: Boolean = false,
        val thinkingEnabled: Boolean = false,
        val reasoningEffort: ReasoningEffort? = null,
        val reasoningCapabilities: ModelReasoningCapabilities? = null,
        val extraBodyJson: String = "",
        val customHeaders: List<CustomHeader> = emptyList(),
        val customBody: List<CustomBody> = emptyList(),
        val autoCompactionEnabled: Boolean = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
        val subagentTools: Boolean = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
        val authMode: String = ProviderAuthModes.API_KEY,
    ) {
        val usesHostedWebSearch: Boolean
            get() = hostedWebSearchEnabled && when (providerType) {
                ProviderTypes.OPENAI_COMPATIBLE -> openAiEndpointMode == OpenAiEndpointMode.RESPONSES
                ProviderTypes.GEMINI -> supportsSearchSuggestions && GeminiModelCapabilities.supportsHostedSearch(model)
                else -> false
            }

        val hostedWebSearchToolName: String
            get() = if (providerType == ProviderTypes.GEMINI) "google_search" else "web_search"

        val effectiveReasoningEffort: ReasoningEffort
            get() = reasoningEffort ?: ReasoningEffort.fromLegacy(thinkingEnabled)

        /** Explicit windows win. Infer only clearly bounded families for older/custom presets. */
        val knownContextWindow: Int?
            get() = contextWindow?.takeIf { it > 0 } ?: if (contextWindow == null) {
                val family = model.substringAfterLast('/').lowercase()
                when {
                    family.startsWith("deepseek-") -> 131_072
                    family.startsWith("gemini-4-") -> 256_000
                    else -> null
                }
            } else null
    }

    @Serializable
    data class ConversationMessage(
        val role: String,
        val content: String = "",
        val contentJson: String = "",
        val toolCallId: String = "",
        val reasoningContent: String = "",
        val toolCallsJson: String = "",
        val contextSummary: Boolean = false,
        val compactedUserTurns: Int = 0,
        val summaryThroughUserTurn: Int = 0,
        val messageId: String = "",
        val compactionArchiveId: String = "",
        val compactionEpochId: String = "",
    )

    fun interface ToolExecutor {
        fun execute(toolCall: ToolCall): ToolResult
    }

    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
        val round: Int = 1,
    )

    data class ToolResult(
        val content: String,
        val images: List<ModelImage> = emptyList(),
        val command: String? = null,
    )

    /** 图片引用：入口侧可为本地 URI/路径，进入模型协议前必须解析为远程 URL 或 data URL。 */
    data class ModelImage(
        val reference: String,
        val mimeType: String,
        val bytes: Int,
        val width: Int? = null,
        val height: Int? = null,
        val source: String = "unknown",
        /** 截图已具有可上传编码，跨进程物化时保留字节，不走附件转码。 */
        val preserveOriginal: Boolean = false,
    )

    sealed interface ModelResponse {
        data class Text(
            val content: String,
            val reasoningContent: String = "",
            val transcript: List<ConversationMessage> = emptyList(),
            val contextSnapshot: AgentContextSnapshot? = null,
        ) : ModelResponse
    }

}

internal class AgentModelExecutionException(
    cause: Throwable,
    val reasoningContent: String,
    val transcript: List<AgentModelClient.ConversationMessage>,
    val contextSnapshot: AgentContextSnapshot? = null,
) : RuntimeException(cause.message ?: cause.javaClass.simpleName, cause)
