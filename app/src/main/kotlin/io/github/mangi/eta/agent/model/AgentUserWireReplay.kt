package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.FrozenPrefixState

/** Keeps live user attachments available for a warm resume. Durable history remains image-free.
 * OpenViking blocks are restored independently from its encrypted epoch cache. */
internal object AgentUserWireReplay {
    data class Scope(val sessionId: String, val epoch: FrozenPrefixState.Epoch)

    private data class Key(val scope: Scope, val messageId: String)
    private data class Entry(
        val durable: AgentModelClient.ConversationMessage,
        val parts: List<AgentUserContentPart>,
        val screenContext: String,
    ) {
        val size = parts.sumOf {
            when (it) {
                is AgentUserContentPart.Text -> it.text.length.toLong()
                is AgentUserContentPart.Image -> it.reference.length.toLong() + it.mimeType.length
            }
        } + screenContext.length + durable.contentJson.length + durable.content.length
    }

    private val entries = LinkedHashMap<Key, Entry>(16, 0.75f, true)
    private var retainedChars = 0L

    @Synchronized
    fun restore(
        scope: Scope,
        durable: AgentModelClient.ConversationMessage,
        message: AgentMessage,
    ): AgentMessage {
        if (message !is AgentMessage.User || !message.isHuman || durable.role != "user" || durable.messageId.isBlank()) {
            return message
        }
        val entry = entries[Key(scope, durable.messageId)]?.takeIf { it.durable == durable } ?: return message
        return message.copy(parts = entry.parts, screenContext = entry.screenContext)
    }

    @Synchronized
    fun remember(scope: Scope, messages: List<AgentMessage>, systemCount: Int) {
        for (index in systemCount until messages.size) {
            val message = messages[index] as? AgentMessage.User ?: continue
            if (!message.isHuman || message.messageId.isBlank()) continue
            val key = Key(scope, message.messageId)
            entries.remove(key)?.let { retainedChars -= it.size }
            if (message.screenContext.isBlank() && message.parts.none { it is AgentUserContentPart.Image }) continue
            val entry = Entry(AgentConversationCodec.durableMessage(message), message.parts.toList(), message.screenContext)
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
