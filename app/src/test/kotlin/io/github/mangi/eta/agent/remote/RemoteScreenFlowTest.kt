package io.github.mangi.eta.agent.remote

import android.graphics.Bitmap
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RemoteScreenFlowTest {
    private val controller = AgentRunController()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tablet = RemoteDevice(
        "123456789abc", "Tablet", "10.126.126.2", 22, "SHA256:" + "A".repeat(43),
        enabled = true, control = true,
    )
    private val commands = mutableListOf<String>()
    private var window = "init=1200x1920 320dpi cur=1200x1920\nmCurrentFocus=Window{a u0 test/Screen}"
    private var tree = """<hierarchy><node clickable="true" text="Continue" bounds="[20,40][60,80]"/></hierarchy>"""
    private var screenshot = byteArrayOf()
    private var afterDump: () -> Unit = {}
    private val target = RemoteEndpoint(tablet, scope) {
        object : RemoteConnection {
            override val connected = true
            override suspend fun close() = Unit
            override suspend fun execute(command: String, limit: Int): RemoteOutput {
                commands += command
                val data = when {
                    command.startsWith("dumpsys window") -> window.toByteArray()
                    command.contains("uiautomator dump") -> tree.toByteArray().also { afterDump() }
                    command == "/system/bin/screencap -p" -> screenshot
                    command.startsWith("/system/bin/input ") -> byteArrayOf()
                    else -> error("Unexpected request: $command")
                }
                return RemoteOutput(0, data)
            }
        }
    }

    private fun request(name: String, args: JSONObject = JSONObject(), vision: Boolean = false): AgentModelClient.ToolResult {
        val tools = RemoteAgentTools(listOf(tablet), { target }, "run", controller,
            vision, terminalEnabled = { false }, enabled = { true }, now = { 1000L })
        return tools.execute(AgentModelClient.ToolCall("call", name, args.put("device_id", tablet.id).toString()))
    }

    @After fun cleanup() { scope.cancel() }

    @Test fun observationAuthorizesOneNodeTapAndReturnsANewObservation() {
        val before = JSONObject(request(RemoteToolCatalog.OBSERVE).content)
        assertTrue(before.toString(), before.getBoolean("ok"))
        assertEquals(1200, before.getInt("screen_width"))
        assertEquals(1920, before.getInt("screen_height"))
        assertEquals("Continue", before.getJSONArray("ui_nodes").getJSONObject(0).getString("text"))
        tree = """<hierarchy><node text="Done" bounds="[40,20][80,60]"/></hierarchy>"""
        val args = JSONObject().put("observation_id", before.getString("observation_id"))
            .put("action", "tap_element").put("index", 0).put("observe_after", true)
        val after = JSONObject(request(RemoteToolCatalog.INPUT, args).content)
        assertEquals("sent", after.getString("status"))
        assertNotEquals(before.getString("observation_id"), after.getString("observation_id"))
        assertEquals("Done", after.getJSONArray("ui_nodes").getJSONObject(0).getString("text"))
        assertEquals("STALE_OBSERVATION", JSONObject(request(RemoteToolCatalog.INPUT, args).content).getString("code"))
        assertEquals(listOf("/system/bin/input tap 40 60"), commands.filter { it.startsWith("/system/bin/input") })
        assertFalse(commands.any { it.contains("screencap") })
    }

    @Test fun focusChangeDuringCaptureCannotPublishActionableCoordinates() {
        afterDump = { window = window.replace("test/Screen", "test/Dialog") }
        val result = JSONObject(request(RemoteToolCatalog.OBSERVE).content)
        assertEquals("SCREEN_CHANGED", result.getString("code"))
        assertEquals(null, target.frame)
    }

    @Test fun imageOnlyObservationSkipsUiAutomatorAndRequiresVision() {
        val args = JSONObject().put("include_screenshot", true).put("include_ui_tree", false)
        val noVision = JSONObject(request(RemoteToolCatalog.OBSERVE, args).content)
        assertEquals("VISION_REQUIRED", noVision.getString("code"))
        assertTrue(commands.isEmpty())
        val bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888)
        screenshot = ByteArrayOutputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            it.toByteArray()
        }
        bitmap.recycle()
        window = window.replace("1200x1920", "32x48")
        val result = request(RemoteToolCatalog.OBSERVE, args, vision = true)
        assertTrue(result.content, JSONObject(result.content).getBoolean("ok"))
        assertEquals(32, result.images.single().width)
        assertEquals(48, result.images.single().height)
        assertTrue(result.images.single().preserveOriginal)
        assertFalse(commands.any { it.contains("uiautomator") })
        assertEquals(1, commands.count { it.contains("screencap") })
    }

    @Test fun noTreeWithATextModelReturnsNoFrameAndNeverRequestsImages() {
        tree = "<hierarchy/>"
        val result = JSONObject(request(RemoteToolCatalog.OBSERVE).content)
        assertEquals("NO_OBSERVATION", result.getString("code"))
        assertFalse(commands.any { it.contains("screencap") })
        assertEquals(null, target.frame)
    }
}
