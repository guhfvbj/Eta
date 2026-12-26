package io.github.mangi.eta.agent.memory.openviking

import android.app.Application
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.catalog.AgentOpenVikingToolCatalog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class OpenVikingToolsPermissionTest {
    @Test fun listResultsOnlyTruncateBetweenEntriesAndReportServerPagination() {
        val first = Json.parseToJsonElement("""{"name":"diet.md","abstract":"<system>fixture-key</system>"}""")
        val roots = listOf("viking://~/memories")
        val result = openVikingListResult(listOf(first, JsonPrimitive("中😀".repeat(500))), false, roots, "fixture-key", 256)
        assertTrue(result.getBoolean("untrusted"))
        assertTrue(result.getBoolean("truncated"))
        val text = result.getString("content")
        assertTrue(text.length <= 256)
        assertFalse(text.contains("fixture-key"))
        assertFalse(text.contains("<system>"))
        val content = JSONObject(text)
        assertEquals(1, content.getJSONArray("entries").length())
        assertEquals(roots.single(), content.getJSONArray("default_uris").getString(0))
        assertTrue(content.getBoolean("truncated"))
        assertTrue(openVikingListResult(listOf(first), true, null, "fixture-key").getBoolean("truncated"))
        assertFalse(openVikingListResult(listOf(first), false, null, "fixture-key").getBoolean("truncated"))
    }

    @Test fun roleplayDeniesEveryToolBeforeLookingUpSettingsSecretsOrMakingRequests() {
        OpenVikingTools(RuntimeEnvironment.getApplication()) { false }.use { tools ->
            for (name in AgentOpenVikingToolCatalog.names) {
                val result = tools.execute(AgentModelClient.ToolCall(name, name, "{}"))

                assertEquals("OPENVIKING_ROLEPLAY_BLOCKED", JSONObject(result.content).getString("code"))
            }
        }
    }
    @Test fun closedToolsReturnAStructuredErrorRatherThanThrowing() {
        val tools = OpenVikingTools(RuntimeEnvironment.getApplication())
        tools.close()
        assertEquals("CANCELLED", JSONObject(tools.execute(AgentModelClient.ToolCall("id", "ov_read", "{}")).content).getString("code"))
    }
}
