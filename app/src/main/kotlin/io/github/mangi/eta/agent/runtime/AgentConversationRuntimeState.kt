package io.github.mangi.eta.agent.runtime

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.eta.agent.model.AgentContextTokenBaseline
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.subagent.SubagentSessionStore
import io.github.mangi.eta.data.db.EtaDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Independently updated metadata; UI history saves preserve this checkpoint field. */
@Serializable
internal data class AgentConversationRuntimeState(
    val version: Int = 1,
    val tokenBaseline: AgentContextTokenBaseline? = null,
    val subagents: List<SubagentSessionStore.StoredSession> = emptyList(),
    val consecutiveJobWakes: Int = 0,
    val frozenPrefix: FrozenPrefixState? = null,
) {
    fun encode(): String = codec.encodeToString(this)

    companion object {
        private val codec = Json { ignoreUnknownKeys = true }
        fun decode(raw: String?): AgentConversationRuntimeState = if (raw.isNullOrBlank()) {
            AgentConversationRuntimeState()
        } else codec.decodeFromString<AgentConversationRuntimeState>(raw).also { require(it.version == 1) }
    }
}

/** Prompt inputs and published declarations are scoped to a single epoch in the conversation row. */
@Serializable
internal data class FrozenPrefixState(
    val epoch: Epoch,
    val capabilities: AgentToolCapabilities,
    val prompt: Prompt,
    val nativeGroups: Set<String>,
    val publishedToolsJson: String,
) {
    @Serializable
    data class Epoch(
        val modelKey: String,
        val customizationRevision: String,
        val toolLoadingMode: String,
        val mcpDeferred: Boolean,
        val compactionEpoch: String,
    )

    @Serializable
    data class Prompt(
        val terminalExecutionDescription: String?,
        val skillCatalogSummary: String,
        val memorySnapshot: String,
        val deferredToolIndex: String?,
        val openVikingSoul: String,
        val openVikingIdentity: String,
    )
}

internal object AgentConversationRuntimeStore {
    fun incrementJobWakes(context: Context, conversationId: String, max: Int): Int {
        var next = 0
        update(context, conversationId) { state ->
            next = (state.consecutiveJobWakes.toLong() + 1).coerceIn(0, max.coerceAtLeast(0).toLong()).toInt()
            state.copy(consecutiveJobWakes = next)
        }
        return next
    }

    fun resetJobWakes(context: Context, conversationId: String) {
        update(context, conversationId) { it.copy(consecutiveJobWakes = 0) }
    }

    fun load(context: Context, conversationId: String): AgentConversationRuntimeState = runBlocking(Dispatchers.IO) {
        val database = EtaDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationDao()
            val row = dao.contextCheckpointRow(conversationId)
            AgentConversationRuntimeState.decode(row?.let {
                dao.restoreText("conversation_context_checkpoints", conversationId, "runtime", it.runtimeStateJson)
            })
        }
    }

    fun update(context: Context, conversationId: String,
        transform: (AgentConversationRuntimeState) -> AgentConversationRuntimeState,
    ) = runBlocking(Dispatchers.IO) {
        val database = EtaDatabase.get(context)
        database.withTransaction {
            val dao = database.conversationDao()
            val row = dao.contextCheckpointRow(conversationId)
            val previous = AgentConversationRuntimeState.decode(row?.let {
                dao.restoreText("conversation_context_checkpoints", conversationId, "runtime", it.runtimeStateJson)
            })
            dao.updateRuntimeState(conversationId, transform(previous).encode())
        }
    }
}
