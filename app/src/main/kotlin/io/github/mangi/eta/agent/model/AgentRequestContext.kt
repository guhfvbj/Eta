package io.github.mangi.eta.agent.model

/** Prepares request sidecars that the conversation codec excludes from durable history. */
internal fun interface AgentRequestContext {
    fun prepare(messages: MutableList<AgentMessage>)
    fun userInput(messageId: String, text: String, source: String) = Unit
}
