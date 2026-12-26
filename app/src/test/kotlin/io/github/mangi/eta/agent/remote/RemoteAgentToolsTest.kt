package io.github.mangi.eta.agent.remote

import io.github.mangi.eta.agent.mcp.server.McpServerToolPolicy
import io.github.mangi.eta.agent.model.AgentProgressiveTools
import io.github.mangi.eta.agent.model.AgentToolDefinition
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.subagent.SubagentToolGuard
import io.github.mangi.eta.agent.tool.ToolExecutionDecision
import io.github.mangi.eta.config.Prefs
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.PublicKey
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAgentToolsTest {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val device = RemoteDevice(
        "abc123def456", "Tablet", "10.126.126.2", 22, "SHA256:" + "A".repeat(43),
        enabled = true, control = true, terminal = true,
    )
    private val second = device.copy(id = "abc123def457", name = "Phone", host = "10.126.126.3", terminal = false)
    private val controller = AgentRunController()
    private var terminalEnabled = true
    private var approvals = 0
    private var connections = 0
    private val commands = mutableListOf<String>()
    private var execute: suspend (String) -> RemoteOutput = { RemoteOutput(0, byteArrayOf()) }
    private val peer = RemoteEndpoint(device, scope) {
        connections++
        object : RemoteConnection {
            override var connected = true
            override suspend fun close() { connected = false }
            override suspend fun execute(command: String, limit: Int): RemoteOutput {
                commands.add(command)
                return this@RemoteAgentToolsTest.execute(command)
            }
        }
    }

    private val otherPeer = RemoteEndpoint(second, scope) { error("no connection expected") }

    private fun tools(
        approve: suspend (RemoteApproval.Request) -> Boolean = { approvals++; true },
    ) = RemoteAgentTools(
        listOf(device, second), { if (it == device) peer else otherPeer }, "run", controller, vision = false,
        terminalEnabled = { terminalEnabled }, enabled = { true }, approve = approve, now = { 1000 },
    )

    private fun call(name: String, args: JSONObject) = AgentModelClient.ToolCall("call", name, args.toString())
    private fun command(id: String = device.id) = call(RemoteToolCatalog.TERMINAL, JSONObject()
        .put("device_id", id).put("command", "getprop ro.product.model"))

    @After fun cleanup() { scope.cancel() }

    @Test fun addressAndPinMustBeCanonical() {
        device.validate()
        for (ip in listOf("10.0.0.1", "192.168.1.1", "172.31.255.1", "100.64.0.1")) {
            assertTrue(ip, RemoteDevice.isOverlayAddress(ip))
        }
        for (ip in listOf("10.1", "010.0.0.1", "10.0.1.256", "127.0.0.1", "172.32.0.1", "100.128.0.1",
            "example.org", "10.0.0.1:22", "169.254.169.254", "8.8.8.8", "::1", "10.0.1.-1")) {
            assertFalse(ip, RemoteDevice.isOverlayAddress(ip))
        }
        assertThrows(IllegalArgumentException::class.java) { device.copy(port = 65536).validate() }
        assertThrows(IllegalArgumentException::class.java) { device.copy(fingerprint = "SHA256:abc").validate() }
        assertThrows(IllegalArgumentException::class.java) { device.copy(name = "a\u202eb").validate() }
    }

    @Test fun hostPinIsBoundToAlgorithmAndWireBytes() = runBlocking {
        val key = PublicKey("ssh-ed25519", byteArrayOf(1, 2, 3))
        val pin = "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key.encoded))
        assertTrue(PinnedHost(pin).verify(key))
        assertFalse(PinnedHost(pin).verify(key.copy(type = "ssh-rsa")))
        assertFalse(PinnedHost(pin).verify(key.copy(encoded = byteArrayOf(1, 2, 4))))
    }

    @Test fun remoteDirectoryIsOptInAndNeverExposedToChildrenOrMcp() {
        assertTrue(RemoteToolCatalog.allowed(listOf(device.copy(enabled = false)), true).isEmpty())
        assertEquals(setOf(RemoteToolCatalog.LIST, RemoteToolCatalog.OBSERVE),
            RemoteToolCatalog.allowed(listOf(device.copy(control = false)), false))
        for (name in RemoteToolCatalog.names) {
            assertTrue(name in McpServerToolPolicy.excludedToolNames)
            assertTrue(SubagentToolGuard.evaluate(name, "{}", readonly = false) is ToolExecutionDecision.Reject)
        }
        val definitions = AgentToolDefinition.fromJsonArray(JSONArray().also { tools().appendTo(it) })
        val projection = AgentProgressiveTools(Prefs.Keys.TOOL_LOADING_MODE_GROUP, emptyList(), emptySet(), emptySet())
        val published = projection.project(definitions)
        assertTrue(published.none { it.name in RemoteToolCatalog.names })
        assertEquals(setOf("remote"), projection.deferredGroupIds())
        val forward = call("tool_call", JSONObject().put("name", RemoteToolCatalog.LIST))
        val blocked = projection.execute(forward) { error("group still closed") }
        assertEquals("TOOL_NOT_AVAILABLE", JSONObject(blocked.content).getString("code"))
        val open = projection.execute(call("tools_use_group", JSONObject().put("group", "remote"))) { error("discovery") }
        assertTrue(JSONObject(open.content).getBoolean("ok"))
        val list = projection.execute(forward, tools()::execute)
        assertEquals(2, JSONObject(list.content).getJSONArray("devices").length())
        assertEquals(0, connections)
    }

    @Test fun editedDeviceCannotAppearInAnExistingRunOrInheritItsApproval() {
        val updated = RemoteEndpoint(device.copy(revision = "edited", terminal = false), scope) {
            error("a stale run must not connect")
        }
        val tools = RemoteAgentTools(
            listOf(device, second), { if (it == device) updated else otherPeer }, "run", controller, vision = false,
            terminalEnabled = { true }, enabled = { true }, approve = { error("cannot ask for stale approval") },
        )
        val list = JSONObject(tools.execute(call(RemoteToolCatalog.LIST, JSONObject())).content).getJSONArray("devices")
        assertEquals(1, list.length())
        assertEquals(second.id, list.getJSONObject(0).getString("device_id"))
        assertEquals("DEVICE_CHANGED", JSONObject(tools.execute(command()).content).getString("code"))
    }

    @Test fun unknownDisabledAndUnapprovedTargetsNeverConnect() {
        val tools = tools { approvals++; false }
        assertEquals("UNKNOWN_DEVICE", JSONObject(tools.execute(command("10.126.126.2")).content).getString("code"))
        assertEquals("TERMINAL_DISABLED", JSONObject(tools.execute(command(second.id)).content).getString("code"))
        assertEquals("APPROVAL_DENIED", JSONObject(tools.execute(command()).content).getString("code"))
        assertEquals(1, approvals)
        assertEquals(0, connections)
    }

    @Test fun changedPermissionsAfterApprovalBlockExecution() {
        val tools = tools { terminalEnabled = false; true }
        val result = JSONObject(tools.execute(command()).content)
        assertEquals("TOOL_DISABLED", result.getString("code"))
        assertTrue(commands.isEmpty())
    }

    @Test fun remoteFailureIsNotRetriedAndNextRequestReconnects() {
        val tools = tools()
        execute = { throw IOException("private transport details") }
        val lost = tools.execute(command()).content
        assertFalse(lost.contains("private transport details"))
        assertEquals(1, commands.size)
        execute = { RemoteOutput(2, "a".toByteArray(), "b".toByteArray(), stderrTruncated = true) }
        val failed = JSONObject(tools.execute(command()).content)
        assertEquals(2, failed.getInt("exit_code"))
        assertFalse(failed.getBoolean("ok"))
        assertEquals("a", failed.getString("stdout"))
        assertEquals("b", failed.getString("stderr"))
        assertTrue(failed.getBoolean("output_truncated"))
        tools.execute(command())
        assertEquals(3, approvals)
        assertEquals(3, commands.size)
        assertEquals(2, connections)
    }

    @Test fun frameOwnershipBoundsAndSingleUse() {
        val frame = RemoteFrame("run", 1200, 1920, false, "window", 1000)
        val args = JSONObject().put("action", "tap").put("observation_id", frame.id)
            .put("device_id", device.id).put("x", 999).put("y", 0).put("coordinate_space", "normalized")
        assertEquals("/system/bin/input tap 1199 0", frame.input(args, "run", 1001))
        assertThrows(RemoteFailure::class.java) { frame.input(args, "another", 1001) }
        assertThrows(RemoteFailure::class.java) { frame.input(args, "run", 61_001) }
        assertThrows(IllegalArgumentException::class.java) { frame.input(args.put("x", -1), "run", 1001) }
        args.put("x", 4)
        peer.observed(frame)
        execute = { RemoteOutput(0, "window".toByteArray()) }
        val tools = tools()
        val tap = call(RemoteToolCatalog.INPUT, args)
        assertTrue(JSONObject(tools.execute(tap).content).getBoolean("ok"))
        assertEquals("STALE_OBSERVATION", JSONObject(tools.execute(tap).content).getString("code"))
        assertEquals(1, commands.count { it.startsWith("/system/bin/input") })
    }

    @Test fun nodeActionsUseOnlyCentersFromTheCurrentObservation() {
        val frame = RemoteFrame("run", 1200, 1920, false, "window", 1000, centers = listOf(40 to 60, 1200 to 90))
        val args = JSONObject().put("action", "tap_element").put("index", 0).put("observation_id", frame.id)
        assertEquals("/system/bin/input tap 40 60", frame.input(args, "run", 1001))
        args.put("action", "long_press_element").put("duration_ms", 800)
        assertEquals("/system/bin/input swipe 40 60 40 60 800", frame.input(args, "run", 1001))
        assertThrows(IllegalArgumentException::class.java) { frame.input(args.put("index", 1), "run", 1001) }
        assertThrows(RemoteFailure::class.java) { frame.input(args.put("index", 2), "run", 1001) }
        assertThrows(RemoteFailure::class.java) { frame.copy(centers = emptyList()).input(args.put("index", 0), "run", 1001) }
    }

    @Test fun failedPostActionObservationDoesNotReplayOrMisreportTheInput() {
        val frame = RemoteFrame("run", 1200, 1920, false, "window", 1000)
        peer.observed(frame)
        execute = {
            if (commands.size > 2) throw IOException("offline")
            RemoteOutput(0, "window".toByteArray())
        }
        val args = JSONObject().put("action", "press_key").put("button", "BACK")
            .put("observation_id", frame.id).put("device_id", device.id).put("observe_after", true)
        val result = JSONObject(tools().execute(call(RemoteToolCatalog.INPUT, args)).content)
        assertEquals("sent", result.getString("status"))
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.has("observation_error"))
        assertEquals(1, commands.count { it.startsWith("/system/bin/input") })
        assertEquals(null, peer.frame)
    }

    @Test fun observationFromAnotherDeviceCannotAuthorizeInput() {
        val frame = RemoteFrame("run", 1200, 1920, false, "window", 1000)
        val otherFrame = frame.copy(id = "phone-observation")
        peer.observed(frame)
        val args = JSONObject().put("action", "press_key").put("button", "BACK")
            .put("observation_id", otherFrame.id).put("device_id", device.id)
        val result = tools().execute(call(RemoteToolCatalog.INPUT, args))
        assertEquals("STALE_OBSERVATION", JSONObject(result.content).getString("code"))
        assertTrue(commands.isEmpty())
        assertEquals(frame, peer.frame)
    }

    @Test fun changedFocusAndRevokedProfilesFailClosed() {
        val frame = RemoteFrame("run", 1080, 2400, false, "old", 1000)
        peer.observed(frame)
        execute = { RemoteOutput(0, "new".toByteArray()) }
        val key = call(RemoteToolCatalog.INPUT, JSONObject().put("action", "press_key")
            .put("button", "BACK").put("device_id", device.id).put("observation_id", frame.id))
        assertEquals("SCREEN_CHANGED", JSONObject(tools().execute(key).content).getString("code"))
        peer.revoke()
        assertEquals("DEVICE_CHANGED", JSONObject(tools().execute(command()).content).getString("code"))
        assertEquals(1, commands.size)
    }

    @Test fun boundedCollectorDrainsToEof() = runBlocking {
        val source = Channel<ByteArray>(3)
        repeat(3) { source.send("abc".toByteArray()) }
        source.close()
        val (bytes, truncated) = collectOutput(source, 4)
        assertEquals("abca", bytes.decodeToString())
        assertTrue(truncated)
        assertTrue(source.tryReceive().isClosed)
    }

    @Test fun cancellationClosesActiveWork() = runBlocking {
        val started = CountDownLatch(1)
        execute = { started.countDown(); awaitCancellation() }
        val task = async(Dispatchers.IO) { runCatching { tools().execute(command()) }.exceptionOrNull() }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        controller.cancel()
        assertTrue(withTimeout(5_000) { task.await() } is AgentRunCancelledException)
    }

    @Test fun approvalCannotBeReusedForAnotherCommand() = runBlocking {
        val first = RemoteApproval.Request(device, "id", 1000)
        val next = RemoteApproval.Request(second, "id", 1000)
        val task = async { RemoteApproval.confirm(first) }
        withTimeout(5_000) { RemoteApproval.pending.filterNotNull().first() }
        RemoteApproval.respond(next, true)
        RemoteApproval.respond(first, false)
        assertFalse(task.await())
        assertEquals(null, RemoteApproval.pending.value)
    }
}
