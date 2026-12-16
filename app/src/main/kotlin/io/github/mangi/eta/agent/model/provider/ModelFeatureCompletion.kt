package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.runtime.AgentTokenUsage

/** Bounded auxiliary request using existing provider/auth implementations, with no tools. */
internal object ModelFeatureCompletion {
    fun complete(config: AgentModelClient.ModelConfig, messages: List<AgentMessage>, controller: AgentRunController,
        sessionId: String, timeoutMs: Long = 30_000, outputLimit: Int = 1024,
        onUsage: (AgentTokenUsage?) -> Unit = {}, providerOverride: AgentProviderClient? = null): String {
        val child = AgentRunController()
        val binding = controller.register { child.cancel() }
        val deadline = Thread {
            try { Thread.sleep(timeoutMs); child.cancel() } catch (_: InterruptedException) { }
        }.apply { isDaemon = true; start() }
        try {
            controller.throwIfCancelled()
            val bounded = config.copy(thinkingEnabled = false, reasoningEffort = io.github.mangi.eta.data.model.ReasoningEffort.OFF,
                hostedWebSearchEnabled = false,
                systemPrompt = "", extraBodyJson = "", customBody = emptyList())
            var usage: AgentTokenUsage? = null
            val response = AgentModelRetry().complete(
                1, ProviderRequest(bounded, messages, emptyList(), sessionId, ProviderRequestPurpose.TITLE_GENERATION, outputLimit = outputLimit),
                providerOverride ?: ProviderClientFactory.getClient(bounded), child, {},
                { _, event -> if (event is ProviderEvent.Usage) usage = event.usage }, { usage = null },
            ).response
            controller.throwIfCancelled()
            check(!child.isCancelled) { "辅助模型超时" }
            check(response.stopReason == AssistantStopReason.END_TURN) { "辅助模型未完整返回" }
            check(response.assistantMessage.toolCalls.isEmpty())
            onUsage(usage)
            return ModelFeatureJson.withoutThinking(response.assistantMessage.textContent).also { require(it.isNotEmpty() && it.length <= outputLimit * 16) }
        } catch (failure: Exception) {
            controller.throwIfCancelled()
            if (child.isCancelled) throw IllegalStateException("辅助模型超时（${timeoutMs}ms）", failure)
            throw failure
        } finally { deadline.interrupt(); child.cancel(); binding.close() }
    }
}
