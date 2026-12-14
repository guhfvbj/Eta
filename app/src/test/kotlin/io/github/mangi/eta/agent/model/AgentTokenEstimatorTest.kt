package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentTokenEstimatorTest {
    private val config = AgentModelClient.ModelConfig(baseUrl = "https://fixture.invalid", apiKey = "fixture",
        model = "fixture", systemPrompt = "system", contextWindow = 256_000)

    @Test
    fun textJsonCodeCjkAndImagesHaveConservativeBoundedEstimates() {
        assertTrue(AgentTokenEstimator.text("中文日本語한글".repeat(100)) >= 700)
        assertTrue(AgentTokenEstimator.text("val x = foo(\"bar\");\n".repeat(100)) >= 700)
        val tools = JSONArray("""[{"type":"function","function":{"name":"fixture","parameters":{"type":"object"}}}]""")
        assertTrue(AgentTokenEstimator.json(tools) > 20)
        val image = JSONObject().put("type", "image_url").put("image_url", JSONObject()
            .put("url", "data:image/png;base64," + "A".repeat(100_000)))
        assertEquals(8_192, AgentTokenEstimator.json(image)) // encoded bytes are not text tokens
        assertEquals(0, AgentTokenEstimator.text(""))
        assertEquals(Int.MAX_VALUE, AgentTokenEstimator.bounded(Long.MAX_VALUE))
    }

    @Test
    fun cjkAsciiAndJsonSymbolsUseExplicitWeights() {
        assertEquals(6, AgentTokenEstimator.text("中文漢字测试"))
        assertEquals(2, AgentTokenEstimator.text("abc123"))
        assertEquals(4, AgentTokenEstimator.text("{}[]:,"))
        assertEquals(24, AgentTokenEstimator.text("{\"name\":\"中文\",\"n\":123}".repeat(2)))
    }

    @Test
    fun observedUsageCalibratesLocalFallbackAndOldBaselinesKeepDefaults() {
        val messages = mutableListOf<AgentMessage>(AgentMessage.userText("中".repeat(4_000)))
        val observed = session(messages, systemCount = 0)
        val local = observed.effectiveTokens()
        observed.captureRequest()
        observed.observeInputTokens(local / 2)
        observed.checkpoint()
        val saved = AgentContextSnapshot.decode(observed.snapshot()!!.encode())!!.tokenBaseline!!
        assertEquals(0.75, saved.estimateScale, 0.001)
        assertEquals(local / 2, saved.lastContextTokens)
        messages[0] = AgentMessage.userText("文".repeat(4_000)) // 指纹改变后仍沿用已学到的系数。
        assertFalse(saved.matches(AgentConversationCodec.transcript(messages, 0), config))
        val fallback = session(messages, saved, systemCount = 0).effectiveTokens()
        assertEquals((local * saved.estimateScale).toInt(), fallback)
        val legacy = kotlinx.serialization.json.Json.decodeFromString<AgentContextTokenBaseline>(
            """{"lastContextTokens":1,"messageCount":0,"fingerprint":"","prefixTokens":0,"modelKey":""}""",
        )
        assertEquals(1.0, legacy.estimateScale, 0.0)
        assertEquals(0, legacy.compactionCooldownRemaining)
        assertEquals(0.1, saved.copy(estimateScale = -10.0).boundedEstimateScale, 0.0)
        assertEquals(2.0, saved.copy(estimateScale = 100.0).boundedEstimateScale, 0.0)
    }

    @Test
    fun observedBaselineAddsNewMessagesToolsAndSystemChangesAndSurvivesEncoding() {
        val messages = mutableListOf<AgentMessage>(
            AgentMessage.system("system"),
            AgentMessage.userText("initial"),
        )
        val session = session(messages)
        session.prepareRequest(emptyList())
        session.captureRequest()
        session.observeInputTokens(100_000)
        assertEquals(100_000, session.effectiveTokens())
        messages += AgentMessage.assistant(content = "中文代码".repeat(1_000))
        val withOutput = session.effectiveTokens()
        assertTrue(withOutput >= 104_000)
        val tools = listOf(AgentToolDefinition.of(name = "fixture", description = "tool contract ".repeat(200)))
        session.prepareRequest(tools)
        assertTrue(session.effectiveTokens() > withOutput)
        messages[0] = AgentMessage.system("新增系统提示".repeat(200))
        val expected = session.effectiveTokens()
        session.checkpoint()
        val saved = AgentContextSnapshot.decode(session.snapshot()!!.encode())!!
        assertEquals(expected, saved.lastContextTokens)
        val restored = session(messages.toMutableList(), saved.tokenBaseline)
        restored.prepareRequest(tools)
        assertEquals(expected, restored.effectiveTokens())
        messages += AgentMessage.userText("继续")
        val continued = session(messages.toMutableList(), saved.tokenBaseline)
        continued.prepareRequest(tools)
        assertTrue(continued.effectiveTokens() > expected)
    }

    @Test
    fun legacyPrefixWeightsAreRebasedWithoutSubtractingRealObservedUsage() {
        val messages = mutableListOf<AgentMessage>(
            AgentMessage.system("中文提示".repeat(2_000)),
            AgentMessage.userText("历史正文"),
        )
        val history = AgentConversationCodec.transcript(messages, 1)
        val legacyPrefix = (AgentTokenEstimator.live(messages, legacy = true) -
            AgentTokenEstimator.messages(history, legacy = true)).coerceAtLeast(0) +
            AgentTokenEstimator.tools(emptyList(), legacy = true)
        val old = AgentContextTokenBaseline(36_885, history.size, AgentTokenEstimator.fingerprint(history),
            legacyPrefix, AgentTokenEstimator.modelKey(config))
        assertEquals(0, old.estimatorVersion)
        val restored = session(messages, old)
        restored.prepareRequest(emptyList())
        assertEquals(36_885, restored.effectiveTokens())
        restored.checkpoint()
        val rebased = AgentContextSnapshot.decode(restored.snapshot()!!.encode())!!.tokenBaseline!!
        assertEquals(AgentTokenEstimator.VERSION, rebased.estimatorVersion)
        assertTrue(rebased.prefixTokens < legacyPrefix)
        val restarted = session(messages.toMutableList(), rebased)
        restarted.prepareRequest(emptyList())
        assertEquals(36_885, restarted.effectiveTokens())
    }

    @Test
    fun editingHistoryInvalidatesBaselineEvenWhenMessageCountIsUnchanged() {
        val messages = mutableListOf<AgentMessage>(AgentMessage.userText("old"))
        val session = session(messages, systemCount = 0)
        session.observeInputTokens(1_000_000)
        session.checkpoint()
        val saved = session.snapshot()!!.tokenBaseline!!
        messages[0] = AgentMessage.userText("edited")
        val edited = session(messages, saved, systemCount = 0)
        assertTrue(edited.effectiveTokens() < 100)
        assertFalse(saved.matches(AgentConversationCodec.transcript(messages, 0), config))
    }

    @Test
    fun projectedSystemContextIsIncludedInTheRequestEstimate() {
        val messages = mutableListOf<AgentMessage>(AgentMessage.userText("initial"))
        val ordinary = session(messages, systemCount = 0).effectiveTokens()
        val projected = session(messages, systemCount = 0, projection = { source ->
            source + AgentMessage.system("世界设定".repeat(1_000))
        }).effectiveTokens()
        assertTrue(projected >= ordinary + 4_000)
    }

    @Test
    fun temporaryImageRemovalDoesNotStayInPersistedObservedUsage() {
        val messages = mutableListOf<AgentMessage>(AgentMessage.userText("initial"))
        messages += AgentMessage.user(
            text = "observation",
            images = listOf(AgentModelClient.ModelImage("data:image/png;base64,AAAA", "image/png", 3)),
            origin = AgentUserTurnOrigin.OBSERVATION,
        )
        val session = session(messages, systemCount = 0)
        session.captureRequest()
        messages.removeAt(1)
        session.observeInputTokens(10_000)
        assertTrue(session.effectiveTokens() in 1_000..2_000)
    }

    private fun session(messages: MutableList<AgentMessage>, baseline: AgentContextTokenBaseline? = null, systemCount: Int = 1,
        projection: (List<AgentMessage>) -> List<AgentMessage> = AssistantScreenContextProjection::project,
    ) =
        AgentContextSession(config, messages, systemCount, "test", object : AgentProviderClient {
            override val id = "fixture"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)
            override fun complete(request: ProviderRequest, runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit): ProviderResponse = error("estimation must not call provider")
        }, AgentRunController(), {}, {}, initialTokenBaseline = baseline, messageProjector = projection)
}
