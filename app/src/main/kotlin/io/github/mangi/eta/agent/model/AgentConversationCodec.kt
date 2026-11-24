package io.github.mangi.eta.agent.model

import java.io.InputStream
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Provider JSON 与 Eta 稳定会话 DTO 之间的转换。 */
internal object AgentConversationCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun encodeTranscriptForStorage(messages: List<AgentModelClient.ConversationMessage>): String =
        json.encodeToString(messages)

    fun encodeConversationCheckpoint(messages: List<AgentModelClient.ConversationMessage>): String =
        encodeTranscriptForStorage(messages)

    fun decodeTranscript(raw: String?): List<AgentModelClient.ConversationMessage> =
        if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            json.decodeFromString<List<AgentModelClient.ConversationMessage>>(raw)
        }

    @OptIn(ExperimentalSerializationApi::class)
    fun decodeTranscript(input: InputStream): List<AgentModelClient.ConversationMessage> =
        json.decodeFromStream(input)

    fun toJsonObject(message: AgentModelClient.ConversationMessage): JSONObject =
        JSONObject()
            .put("role", message.role)
            .also { target ->
                if (message.contextSummary) target.put("_eta_context_summary", true)
                if (message.compactedUserTurns > 0) target.put("_eta_compacted_users", message.compactedUserTurns)
                if (message.summaryThroughUserTurn > 0) target.put("_eta_summary_through_user", message.summaryThroughUserTurn)
                if (message.compactionArchiveId.isNotBlank()) {
                    target.put("_eta_compaction_archive_id", message.compactionArchiveId)
                }
                if (message.contextSummary && message.compactionEpochId.isNotBlank()) {
                    target.put("_eta_compaction_epoch_id", message.compactionEpochId)
                }
                if (message.toolCallId.isNotBlank()) target.put("tool_call_id", message.toolCallId)
                when {
                    message.contentJson.isNotBlank() ->
                        target.put("content", JSONTokener(message.contentJson).nextValue())
                    else -> target.put("content", message.content)
                }
                if (message.reasoningContent.isNotBlank()) {
                    target.put("reasoning_content", message.reasoningContent)
                }
                if (message.toolCallsJson.isNotBlank()) {
                    target.put("tool_calls", JSONTokener(message.toolCallsJson).nextValue())
                }
                if (message.messageId.isNotBlank()) target.put("_eta_message_id", message.messageId)
            }

    fun fromJsonObject(message: JSONObject): AgentModelClient.ConversationMessage {
        val contentValue = message.opt("content")
        return AgentModelClient.ConversationMessage(
            messageId = message.optString("_eta_message_id"),
            role = message.optString("role"),
            contextSummary = message.optBoolean("_eta_context_summary"),
            compactedUserTurns = message.optInt("_eta_compacted_users"),
            summaryThroughUserTurn = message.optInt("_eta_summary_through_user"),
            compactionArchiveId = message.optString("_eta_compaction_archive_id"),
            compactionEpochId = if (message.optBoolean("_eta_context_summary")) message.optString("_eta_compaction_epoch_id") else "",
            content = (contentValue as? String).orEmpty(),
            contentJson = if (
                contentValue == null ||
                contentValue is String
            ) {
                ""
            } else {
                contentValue.toString()
            },
            toolCallId = message.optString("tool_call_id"),
            reasoningContent = message.optString("reasoning_content"),
            toolCallsJson = message.optJSONArray("tool_calls")?.toString().orEmpty(),
        )
    }

    fun userTextMessage(text: String): JSONObject =
        JSONObject()
            .put("role", "user")
            .put("content", text)

    fun userMessage(
        text: String,
        images: List<AgentModelClient.ModelImage>,
    ): JSONObject {
        if (images.isEmpty()) return userTextMessage(text)

        val content = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", text)
        )
        images.forEach { image ->
            require(image.reference.isProviderImageReference()) {
                "模型图片尚未在 Agent Runtime 中物化"
            }
            content.put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", image.reference))
            )
        }
        return JSONObject()
            .put("role", "user")
            .put("content", content)
    }

    private fun String.isProviderImageReference(): Boolean =
        startsWith("https://", ignoreCase = true) ||
            startsWith("http://", ignoreCase = true) ||
            startsWith("data:image/", ignoreCase = true)

    fun assistantHistoryMessage(
        source: JSONObject,
        toolCalls: List<AgentModelClient.ToolCall>,
    ): JSONObject =
        JSONObject()
            .put("role", "assistant")
            .put("content", source.opt("content") ?: JSONObject.NULL)
            .also { message ->
                val reasoning = source.optString("reasoning_content")
                if (reasoning.isNotBlank() && !source.isNull("reasoning_content")) {
                    message.put("reasoning_content", reasoning)
                }
                if (toolCalls.isNotEmpty()) {
                    message.put(
                        "tool_calls",
                        JSONArray().also { array ->
                            toolCalls.forEach { call -> array.put(call.toHistoryJson()) }
                        },
                    )
                }
                ResponsesEphemeralState.copyOutputItems(source, message)
                AnthropicEphemeralState.copyContentBlocks(source, message)
                GeminiEphemeralState.copyAssistantState(source, message)
            }

    fun toolResultMessage(
        toolCall: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ): JSONObject =
        JSONObject()
            .put("role", "tool")
            .put("tool_call_id", toolCall.id)
            .put("content", result.content)

    fun parseToolCalls(message: JSONObject): List<AgentModelClient.ToolCall> {
        val rawCalls = message.optJSONArray("tool_calls") ?: return emptyList()
        val usedIds = mutableSetOf<String>()
        return buildList {
            for (index in 0 until rawCalls.length()) {
                val rawCall = rawCalls.optJSONObject(index) ?: JSONObject()
                val function = rawCall.optJSONObject("function")
                val arguments = function?.opt("arguments")
                val candidateId = rawCall.optString("id").ifBlank { "tool_call_$index" }
                val stableId = if (usedIds.add(candidateId)) {
                    candidateId
                } else {
                    generateSequence(1) { it + 1 }
                        .map { suffix -> "${candidateId}_$suffix" }
                        .first(usedIds::add)
                }
                add(
                    AgentModelClient.ToolCall(
                        id = stableId,
                        name = function?.optString("name")?.trim().orEmpty().ifBlank { "unknown_tool" },
                        argumentsJson = when (arguments) {
                            is JSONObject -> arguments.toString()
                            is String -> arguments.ifBlank { "{}" }
                            else -> "{}"
                        },
                    )
                )
            }
        }
    }

    private fun AgentModelClient.ToolCall.toHistoryJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", name)
                    .put("arguments", argumentsJson),
            )

    fun transcript(
        messages: JSONArray,
        startIndex: Int,
    ): List<AgentModelClient.ConversationMessage> = buildList {
        for (index in startIndex until messages.length()) {
            messages.optJSONObject(index)?.let { add(fromJsonObject(it)) }
        }
    }

    fun encodedSize(messages: List<AgentModelClient.ConversationMessage>): Int =
        json.encodeToString(messages).length
}
