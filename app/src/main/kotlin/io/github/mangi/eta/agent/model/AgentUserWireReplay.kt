package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.FrozenPrefixState

/** Warm-only wire data. The transcript omits attachments and provider replay state.
 * OpenViking blocks are restored independently from its encrypted epoch cache. */
internal object AgentUserWireReplay {
    data class Scope(val sessionId: String, val epoch: FrozenPrefixState.Epoch, val origin: ProviderReplayOrigin)

    private data class Key(val scope: Scope, val messageId: String)
    private data class Entry(
        val durable: AgentModelClient.ConversationMessage,
        val parts: List<AgentUserContentPart> = emptyList(),
        val screenContext: String = "",
        val chatReasoning: ProviderReplayState.OpenAiChatReasoning? = null,
    ) {
        val size = parts.sumOf {
            when (it) {
                is AgentUserContentPart.Text -> it.text.length.toLong()
                is AgentUserContentPart.Image -> it.reference.length.toLong() + it.mimeType.length
            }
        } + screenContext.length + durable.contentJson.length + durable.content.length +
            durable.reasoningContent.length + durable.toolCallsJson.length + (chatReasoning?.detailsJson?.length ?: 0)
    }

    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var retainedChars = 0L

    @Synchronized
    fun restore(
        scope: Scope,
        durable: AgentModelClient.ConversationMessage,
        message: AgentMessage,
    ): AgentMessage {
        if (durable.messageId.isBlank()) return message
        val entry = entries[Key(scope, durable.messageId)]?.takeIf { it.durable == durable } ?: return message
        return when {
            message is AgentMessage.User && message.isHuman && durable.role == "user" ->
                message.copy(parts = entry.parts, screenContext = entry.screenContext)
            message is AgentMessage.Assistant && entry.chatReasoning != null ->
                message.copy(replayState = entry.chatReasoning)
            else -> message
        }
    }

    @Synchronized
    fun remember(scope: Scope, messages: List<AgentMessage>, systemCount: Int) {
        for (index in systemCount until messages.size) {
            val message = messages[index]
            if (message !is AgentMessage.User && message !is AgentMessage.Assistant) continue
            if (message.messageId.isBlank()) continue
            val key = Key(scope, message.messageId)
            entries.remove(key)?.let { retainedChars -= it.size }
            val entry = when (message) {
                is AgentMessage.User -> {
                    if (!message.isHuman) continue
                    if (message.screenContext.isBlank() && message.parts.none { it is AgentUserContentPart.Image }) continue
                    Entry(AgentConversationCodec.durableMessage(message), message.parts.toList(), message.screenContext)
                }
                is AgentMessage.Assistant -> {
                    // Only the original stream can identify the reasoning field or structured format.
                    val replay = message.replayState as? ProviderReplayState.OpenAiChatReasoning ?: continue
                    if (replay.origin != scope.origin) continue
                    Entry(AgentConversationCodec.durableMessage(message), chatReasoning = replay)
                }
                else -> continue
            }
            if (entry.size > MAX_CHARS) continue
            entries[key] = entry
            retainedChars += entry.size
            val oldest = entries.values.iterator()
            while (entries.size > MAX_ENTRIES || retainedChars > MAX_CHARS) {
                retainedChars -= oldest.next().size
                oldest.remove()
            }
        }
    }

    @Synchronized
    fun clear(sessionId: String) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key.scope.sessionId == sessionId) {
                retainedChars -= entry.value.size
                iterator.remove()
            }
        }
    }

    private const val MAX_ENTRIES = 64
    private const val MAX_CHARS = 16 * 1024 * 1024
}
