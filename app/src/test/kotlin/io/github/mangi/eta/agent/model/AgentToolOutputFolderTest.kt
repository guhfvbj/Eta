package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentToolOutputFolderTest {
    @Test fun foldsOnlyOldLargeResultsAndKeepsJournalAndPairingIntact() {
        val messages = history()
        val journal = messages.toList()
        val pairing = AgentConversationCodec.transcript(messages, 1).map { it.role to it.toolCallId }
        assertTrue(AgentToolOutputFolder.fold(messages, 1).changedMessages > 0)
        assertEquals(pairing, AgentConversationCodec.transcript(messages, 1).map { it.role to it.toolCallId })
        assertTrue((messages[3] as AgentMessage.ToolResult).content.length <= AgentToolOutputFolder.MAX_READ_FILE_FOLDED_CHARS)
        for (i in 7..14) assertEquals(journal[i * 2 + 1], messages[i * 2 + 1])
        for (i in messages.indices) if (messages[i] !is AgentMessage.ToolResult) {
            assertSame(journal[i], messages[i])
        }
        assertEquals(0, AgentToolOutputFolder.fold(messages, 1).changedMessages)
    }

    @Test fun pressurePrunerCanFoldSameTurnButPreservesLastEightExchangesAnd120KTail() {
        // 12K 输出由字符尾部主导，20K 输出由最近八组交换主导；均按索引验证保护区。
        for (outputChars in listOf(12_000, 20_000)) {
            val rounds = 200
            val messages = history(rounds = rounds, output = "x".repeat(outputChars), endTurn = false)
            val before = messages.toList()
            val serializedLens = before.map {
                AgentConversationCodec.toHistoryEntryJson(AgentConversationCodec.toConversationMessage(it)).toString().length
            }
            var tailStart = messages.size
            var tailChars = 0
            while (tailStart > 1 && tailChars < 120_000) tailChars += serializedLens[--tailStart]
            val protectedAssistantStart = 2 + (rounds - 8) * 2
            assertTrue(AgentToolOutputFolder.fold(messages, 1).changedMessages > 0)
            assertTrue(JSONObject((messages[3] as AgentMessage.ToolResult).content).getBoolean("older_tool_output_folded"))
            for (index in minOf(tailStart, protectedAssistantStart) until messages.size) {
                assertEquals("protected message $index", before[index], messages[index])
            }
        }
    }

    @Test fun readFileKeepsThreeToSixThousandCharactersAndRangeMetadata() {
        val content = JSONObject().put("tool", "read_file").put("path", "src/File.kt")
            .put("start_line", 10).put("end_line", 900).put("offset", 9).put("limit", 891).put("total_chars", 12_000)
            .put("content", "CODE".repeat(3_000)).toString()
        val messages = history(output = content)
        val before = AgentTokenEstimator.live(messages)
        val folded = AgentToolOutputFolder.fold(messages, 1)
        assertTrue(folded.changedMessages > 0)
        assertEquals(before - AgentTokenEstimator.live(messages), folded.savedTokens)
        val result = JSONObject((messages[3] as AgentMessage.ToolResult).content)
        assertEquals("src/File.kt", result.getString("path"))
        assertEquals(10, result.getInt("start_line"))
        assertEquals(900, result.getInt("end_line"))
        assertEquals(9, result.getInt("offset"))
        assertEquals(891, result.getInt("limit"))
        assertEquals(12_000, result.getInt("total_chars"))
        assertTrue(result.getString("preview").length in 3_000..6_000)
        assertTrue(result.getString("preview").contains("不要从头重读"))
        assertFalse(result.getString("preview").contains("分段重读该文件"))
    }


    @Test fun smallContextWindowFoldsOldResultsWithinTheDefaultTail() {
        val messages = history(output = "x".repeat(7_000))
        val original = messages.toList()
        assertEquals(0, AgentToolOutputFolder.fold(messages, 1, contextWindow = null).changedMessages)
        assertEquals(original, messages)

        val expected = original.toMutableList()
        assertEquals(6, AgentToolOutputFolder.fold(expected, 1, contextWindow = 64_000).changedMessages)
        for (index in 14 until messages.size) {
            assertEquals(messages[index], expected[index])
        }
    }

    @Test fun protectsAtLeast120KOfTailAndDoesNotFoldSmallOrStructuredContent() {
        val short = history(rounds = 14, output = "x".repeat(6_001))
        assertEquals(0, AgentToolOutputFolder.fold(short, 1).changedMessages)
        val messages = history(rounds = 16, output = "x".repeat(12_000))
        val withImage = (messages[3] as AgentMessage.ToolResult).copy(
            images = listOf(AgentModelClient.ModelImage("data:image/png;base64,AA==", "image/png", 1)),
        )
        messages[3] = withImage
        messages[5] = (messages[5] as AgentMessage.ToolResult).copy(content = "s".repeat(6_000))
        assertTrue(AgentToolOutputFolder.fold(messages, 1).changedMessages > 0)
        assertSame(withImage, messages[3])
        assertEquals("s".repeat(6_000), (messages[5] as AgentMessage.ToolResult).content)
    }

    @Test fun serialisedEnvelopeIsBoundedAndPreservesExactMetadataAndUnicodeHeadTail() {
        val content = JSONObject().put("ok", false).put("tool", "read_file").put("path", "/a'b\nfile")
            .put("revision", "opaque-exact").put("next_offset_bytes", 16_000).put("code", "PARTIAL")
            .put("partial", true).put("next_cursor", "opaque-cursor")
            .put("content", "HEAD😀" + "\"\\\n\t😀".repeat(3_000) + "TAIL😀").toString()
        val messages = history(output = content)
        AgentToolOutputFolder.fold(messages, 1)
        val raw = (messages[3] as AgentMessage.ToolResult).content
        assertTrue(raw.length <= AgentToolOutputFolder.MAX_READ_FILE_FOLDED_CHARS)
        val folded = JSONObject(raw)
        assertEquals("opaque-exact", folded.getString("revision"))
        assertEquals("opaque-cursor", folded.getString("next_cursor"))
        assertEquals(16_000, folded.getInt("next_offset_bytes"))
        assertTrue(folded.getBoolean("partial"))
        val text = folded.getString("preview")
        assertTrue(content.startsWith(text.substringBefore("\n[...")))
        assertTrue(content.endsWith(text.substringAfter("...]\n")))
        text.forEachIndexed { i, c ->
            if (c.isHighSurrogate()) assertTrue(i + 1 < text.length && text[i + 1].isLowSurrogate())
            if (c.isLowSurrogate()) assertTrue(i > 0 && text[i - 1].isHighSurrogate())
        }
    }

    @Test fun oversizedMetadataNeverExpandsTheEnvelopeOrTruncatesAnOpaqueRevision() {
        val content = JSONObject().put("revision", "r".repeat(4_000)).put("path", "p".repeat(4_000))
            .put("content", "body".repeat(4_000)).toString()
        val messages = history(output = content)
        AgentToolOutputFolder.fold(messages, 1)
        val raw = (messages[3] as AgentMessage.ToolResult).content
        assertTrue(raw.length <= AgentToolOutputFolder.MAX_READ_FILE_FOLDED_CHARS)
        assertFalse(JSONObject(raw).has("revision"))
        assertFalse(JSONObject(raw).has("path"))
    }

    @Test fun foldingIsMonotonicAndLeavesPreviouslyFoldedPrefixByteStable() {
        val messages = history()
        val folded = linkedMapOf<Int, AgentMessage>()
        repeat(6) { turn ->
            AgentToolOutputFolder.fold(messages, 1)
            folded.forEach { (index, raw) -> assertEquals(raw, messages[index]) }
            for (i in 1 until messages.size) {
                val message = messages[i]
                if (message is AgentMessage.ToolResult && message.content.contains("older_tool_output_folded")) {
                    folded[i] = message
                }
            }
            appendExchange(messages, 15 + turn, "z".repeat(12_000))
            messages += AgentMessage.userText("next $turn")
        }
        assertTrue(folded.size >= 8)
    }

    @Test fun closedBatchBoundaryProtectsAllSiblingToolResults() {
        val messages = history(rounds = 14, output = "x".repeat(20_000))
        val assistantIndex = 2 + (14 - 8) * 2
        val assistant = messages[assistantIndex] as AgentMessage.Assistant
        val call = AgentModelClient.ToolCall("sibling", "read_file", "{}")
        val updatedAssistant = assistant.copy(
            blocks = assistant.blocks + AgentAssistantBlock.ToolCall(call.id, call.name, call.argumentsJson),
        )
        val sibling = AgentMessage.toolResult(call, AgentModelClient.ToolResult("s".repeat(10_000)))
        val expanded = mutableListOf<AgentMessage>()
        for (i in messages.indices) {
            expanded += if (i == assistantIndex) updatedAssistant else messages[i]
            if (i == assistantIndex + 1) expanded += sibling
        }
        val before = expanded.toList()
        AgentToolOutputFolder.fold(expanded, 1)
        // 边界落在最近八组交换之前，同一组内的兄弟结果必须一起保持原样。
        assertEquals(messages[assistantIndex + 1], expanded[assistantIndex + 1])
        assertSame(sibling, expanded[assistantIndex + 2])
        assertNotEquals(before, expanded)
    }

    @Test fun incompleteOrMalformedToolBatchesDisableFolding() {
        for (kind in listOf("missing", "orphan", "interleaved")) {
            val messages = history(endTurn = false)
            when (kind) {
                "missing" -> messages.removeAt(messages.lastIndex)
                "orphan" -> messages[3] = (messages[3] as AgentMessage.ToolResult).copy(toolCallId = "not-a-call")
                else -> messages[3] = AgentMessage.userText("interleaved")
            }
            val before = messages.toList()
            assertEquals(kind, 0, AgentToolOutputFolder.fold(messages, 1).changedMessages)
            assertEquals(before, messages)
        }
    }

    @Test fun allSignedProviderChainsLockTheWholePrefixUntilTheChainEnds() {
        val lockingStates = listOf(
            ProviderReplayState.AnthropicSignedTurn(hasToolCalls = true),
            ProviderReplayState.GeminiInteractions(
                stepsJson = listOf(JSONObject().put("type", "function_call").put("thought_signature", "exact-signature").toString()),
                hasFunctionCall = true,
            ),
            ProviderReplayState.GeminiGenerateContent(
                partsJson = listOf(JSONObject().put("thoughtSignature", "exact-signature").toString()),
                hasFunctionCall = true,
                hasSignedFunctionCall = true,
            ),
            ProviderReplayState.VertexGenerateContent(
                partsJson = listOf(JSONObject().put("thoughtSignature", "exact-signature").toString()),
                hasFunctionCall = true,
            ),
        )
        for (replayState in lockingStates) {
            val messages = history()
            messages.removeAt(messages.lastIndex) // 签名工具链仍在当前用户轮次
            val signedIndex = messages.size - 2
            val signed = (messages[signedIndex] as AgentMessage.Assistant).copy(replayState = replayState)
            messages[signedIndex] = signed
            val before = messages.toList()
            assertEquals(0, AgentToolOutputFolder.fold(messages, 1).changedMessages)
            assertEquals(before, messages)
            messages += AgentMessage.assistant(content = "done")
            messages += AgentMessage.userText("next")
            assertTrue(AgentToolOutputFolder.fold(messages, 1).changedMessages > 0)
            assertEquals(signed, messages[signedIndex])
        }
    }

    @Test fun normalRequestsNeverFoldEvenInLongSingleTurnsOrWhenCompactionIsDisabled() {
        for ((window, enabled) in listOf(575_000 to true, 575_000 to false, 10_000 to false, null to true)) {
            val messages = history(rounds = 45, output = "CODE".repeat(5_000), endTurn = false)
            val before = messages.toList()
            val config = config(window, enabled)
            val session = AgentContextSession(config, messages, 1, "stable", unusedProvider(), AgentRunController(),
                {}, {})
            session.captureRequest()
            session.observeInputTokens(328_000)
            repeat(3) {
                session.prepareRequest(emptyList())
                session.compact()
                assertEquals(before, messages)
                assertEquals(328_000, session.effectiveTokens())
            }
            session.checkpoint()
            val snapshot = checkNotNull(session.snapshot())
            assertFalse(snapshot.messages.any { it.content.contains("older_tool_output_folded") })
            assertTrue(snapshot.tokenBaseline!!.matches(snapshot.messages, config))
        }
    }

    @Test fun foldingAloneCanMeetThePressureTargetWithoutASummary() {
        val messages = history(rounds = 32, output = "CODE".repeat(5_000), endTurn = false)
        val journal = messages.toList()
        val session = AgentContextSession(config(), messages, 1, "pressure", unusedProvider(), AgentRunController(),
            {}, {}, { journal.size }, enableCacheReuse = true)
        session.captureRequest()
        session.observeInputTokens(459_999)
        session.compact()
        assertEquals(journal, messages)

        session.captureRequest()
        session.observeInputTokens(460_000)
        session.compact()
        session.compact()
        val snapshot = checkNotNull(session.snapshot())
        assertFalse(snapshot.messages.any { it.contextSummary })
        assertTrue(snapshot.messages.any { it.content.contains("older_tool_output_folded") })
        assertTrue(snapshot.tokenBaseline!!.matches(snapshot.messages, config()))
        assertTrue(session.effectiveTokens() <= 345_000)
        assertEquals(journal.size, messages.size)
    }

    @Test fun pressureCompactionUsesTheOriginalPrefixAndRetainsRecentToolResultsVerbatim() {
        val output = "CODE".repeat(5_000)
        val messages = mutableListOf<AgentMessage>(AgentMessage.system("fixed"))
        repeat(6) { turn ->
            messages += AgentMessage.userText("task $turn")
            repeat(6) { exchange -> appendExchange(messages, turn * 6 + exchange, output) }
        }
        val journal = messages.toList()
        val snapshots = mutableListOf<AgentContextSnapshot>()
        var requests = 0
        val summaryProvider = summaryProvider { request ->
            requests++
            assertEquals(journal, messages)
            assertFalse(request.messages.toString().contains("older_tool_output_folded"))
            assertEquals(AgentUserTurnOrigin.COMPACTION_PROMPT, (request.messages.last() as AgentMessage.User).origin)
        }
        val session = AgentContextSession(config(), messages, 1, "pressure", summaryProvider, AgentRunController(),
            {}, snapshots::add, { journal.size }, enableCacheReuse = true)
        session.observeInputTokens(640_000)
        session.compact()
        assertEquals(1, requests)
        val snapshot = snapshots.single()
        assertTrue(snapshot.messages.any { it.contextSummary })
        val tail = snapshot.messages.filter { it.role == "tool" }
        assertEquals("call-35", tail.last().toolCallId)
        assertTrue(tail.all { it.content == output })
        assertTrue(tail.sumOf { it.content.length } <= 60_000)
        assertEquals(36, journal.count { it is AgentMessage.ToolResult })
        assertEquals(journal.size, snapshot.consumedTranscriptMessages)
    }

    @Test fun overflowSummarizesTheFullPrefixAndPreservesTheJournal() {
        val messages = history(rounds = 32, output = "CODE".repeat(5_000), endTurn = false)
        val journal = messages.toList()
        assertTrue(AgentToolOutputFolder.fold(messages.toMutableList(), 1, 575_000).changedMessages > 0)
        val snapshots = mutableListOf<AgentContextSnapshot>()
        val summaryProvider = summaryProvider { request ->
            assertEquals(journal, messages)
            assertFalse(request.messages.toString().contains("older_tool_output_folded"))
        }
        val session = AgentContextSession(config(), messages, 1, "emergency", summaryProvider, AgentRunController(),
            {}, snapshots::add, { journal.size }, enableCacheReuse = true)
        session.captureRequest()
        session.observeInputTokens(580_000)
        session.compact(force = true, retainRecentTail = false)

        assertTrue(snapshots.single().messages.any { it.contextSummary })
        assertFalse(snapshots.single().messages.any { it.role == "tool" })
        assertEquals(journal.size, snapshots.single().consumedTranscriptMessages)
    }

    @Test fun overflowPersistenceFailureLeavesLivePrefixAndUsageUntouched() {
        val messages = history(rounds = 32, output = "CODE".repeat(5_000), endTurn = false)
        val original = messages.toList()
        val session = AgentContextSession(config(), messages, 1, "atomic", summaryProvider {}, AgentRunController(),
            {}, { error("storage unavailable") })
        session.captureRequest()
        session.observeInputTokens(580_000)
        assertThrows(IllegalStateException::class.java) { session.compact(force = true, retainRecentTail = false) }
        assertEquals(original, messages)
        assertEquals(580_000, session.effectiveTokens())
        assertNull(session.snapshot())
    }

    @Test fun cancelledOverflowCompactionAndFailedFinalSummaryKeepTheLivePrefix() {
        val controller = AgentRunController()
        val messages = history(rounds = 32, output = "CODE".repeat(5_000), endTurn = false)
        val original = messages.toList()
        val cancelled = AgentContextSession(config(), messages, 1, "cancelled", unusedProvider(), controller,
            {}, { fail("cancelled pruning must not persist") })
        controller.cancel()
        assertThrows(Exception::class.java) { cancelled.compact(force = true, retainRecentTail = false) }
        assertEquals(original, messages)

        val finalSession = AgentContextSession(config(), messages, 1, "final", summaryProvider {}, AgentRunController(),
            {}, { error("storage unavailable") })
        finalSession.captureRequest()
        finalSession.observeInputTokens(460_000)
        finalSession.compact(final = true)
        assertEquals(original, messages)
        assertNotNull(finalSession.snapshot())
    }

    private fun summaryProvider(checkRequest: (ProviderRequest) -> Unit) = object : AgentProviderClient by unusedProvider() {
        override fun complete(request: ProviderRequest, runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit): ProviderResponse {
            checkRequest(request)
            return ProviderResponse(AgentMessage.assistant(content = "Completed tasks"))
        }
    }

    private fun config(window: Int? = 575_000, enabled: Boolean = true) = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid", apiKey = "key", model = "fixture", systemPrompt = "",
        contextWindow = window, autoCompactionEnabled = enabled,
    )

    private fun unusedProvider() = object : AgentProviderClient {
        override val id = "unused"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)
        override fun complete(request: ProviderRequest, runController: AgentRunController,
            onEvent: (ProviderEvent) -> Unit): ProviderResponse = error("No summary expected")
    }

    private fun history(rounds: Int = 14, output: String = "x".repeat(12_000), endTurn: Boolean = true): MutableList<AgentMessage> =
        mutableListOf<AgentMessage>(
            AgentMessage.system("fixed"),
            AgentMessage.userText("one task"),
        ).also { messages ->
            for (i in 1..rounds) appendExchange(messages, i, output)
            if (endTurn) messages += AgentMessage.userText("next task")
        }

    private fun appendExchange(messages: MutableList<AgentMessage>, round: Int, output: String) {
        val call = AgentModelClient.ToolCall("call-$round", "read_file", "{}")
        messages += AgentMessage.assistant(toolCalls = listOf(call))
        messages += AgentMessage.toolResult(call, AgentModelClient.ToolResult(output))
    }
}
