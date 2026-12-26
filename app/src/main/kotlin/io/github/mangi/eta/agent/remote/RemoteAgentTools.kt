package io.github.mangi.eta.agent.remote

import android.os.SystemClock
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal object RemoteApproval {
    class Request(val device: RemoteDevice, val command: String, val timeoutMs: Int) {
        internal val result = CompletableDeferred<Boolean>()
    }

    private val active = MutableStateFlow<Request?>(null)
    val pending = active.asStateFlow()

    fun respond(request: Request, approved: Boolean) {
        if (active.value === request) request.result.complete(approved)
    }

    suspend fun confirm(request: Request): Boolean {
        if (!active.compareAndSet(null, request)) throw RemoteFailure("APPROVAL_BUSY")
        return try {
            withTimeoutOrNull(90_000) { request.result.await() } == true
        } finally {
            active.compareAndSet(request, null)
        }
    }
}

internal suspend fun RemoteEndpoint.probe(): RemoteInfo = withTimeout(14_000) {
    useConnection { link ->
        val start = System.nanoTime()
        val values = link.execute("getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.build.version.release", 1024)
            .checked().decodeToString().lines().map { it.trim().take(80) }
        if (values.size < 3 || values[1].isEmpty()) throw RemoteFailure("INVALID_DEVICE")
        RemoteInfo("${values[0]} ${values[1]}".trim(), values[2], (System.nanoTime() - start) / 1_000_000)
    }
}

internal class RemoteAgentTools(
    private val devices: List<RemoteDevice>,
    private val endpoint: (RemoteDevice) -> RemoteEndpoint,
    private val runId: String,
    private val controller: AgentRunController,
    private val vision: Boolean,
    private val terminalEnabled: () -> Boolean,
    private val enabled: (String) -> Boolean,
    private val approve: suspend (RemoteApproval.Request) -> Boolean = RemoteApproval::confirm,
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
) : AgentModelClient.ToolExecutor {
    private val initial = RemoteToolCatalog.allowed(devices, terminalEnabled())

    fun appendTo(tools: JSONArray) = RemoteToolCatalog.append(tools, initial)

    private fun checkAllowed(name: String) {
        if (name !in initial || !enabled(name) || name == RemoteToolCatalog.TERMINAL && !terminalEnabled()) {
            throw RemoteFailure("TOOL_DISABLED")
        }
    }

    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        controller.throwIfCancelled()
        val result = JSONObject().put("tool", toolCall.name)
        return try {
            runBlocking(Dispatchers.IO) {
                val task = currentCoroutineContext().job
                val binding = controller.register { task.cancel() }
                try {
                    checkAllowed(toolCall.name)
                    perform(toolCall.name, JSONObject(toolCall.argumentsJson.ifBlank { "{}" }), result)
                } finally {
                    binding.close()
                }
            }
        } catch (failure: Exception) {
            controller.throwIfCancelled()
            val code = when (failure) {
                is AgentRunCancelledException -> throw failure
                is RemoteFailure -> failure.code
                is TimeoutCancellationException -> "REMOTE_TIMEOUT"
                is CancellationException -> "DEVICE_CHANGED"
                is IllegalArgumentException, is JSONException -> "INVALID_ARGUMENT"
                else -> "CONNECTION_FAILED"
            }
            if (result.optString("status") == "sent") {
                return AgentModelClient.ToolResult(result.put("ok", true).put("observation_error", code)
                    .put("retry", "Input sent. Observe again without repeating the action.").toString())
            }
            result.put("ok", false).put("code", code)
                .put("timed_out", code == "REMOTE_TIMEOUT")
            if (toolCall.name == RemoteToolCatalog.INPUT || toolCall.name == RemoteToolCatalog.TERMINAL) {
                result.put("retry", "Do not replay. Verify the device state first.")
            }
            AgentModelClient.ToolResult(result.toString())
        }
    }

    private suspend fun perform(name: String, args: JSONObject, result: JSONObject): AgentModelClient.ToolResult {
        if (name == RemoteToolCatalog.LIST && !args.has("device_id")) {
            val list = JSONArray()
            devices.filter { it.enabled }.forEach { device ->
                // Never list a revoked or edited target from the run snapshot.
                try {
                    if (endpoint(device).device != device) return@forEach
                } catch (failure: RemoteFailure) {
                    if (failure.code == "DEVICE_CHANGED") return@forEach
                    throw failure
                }
                list.put(JSONObject().put("device_id", device.id).put("name", device.name)
                    .put("control", device.control && enabled(RemoteToolCatalog.INPUT))
                    .put("terminal", device.terminal && terminalEnabled() && enabled(RemoteToolCatalog.TERMINAL)))
            }
            return AgentModelClient.ToolResult(result.put("ok", true).put("devices", list).toString())
        }
        val device = devices.singleOrNull { it.enabled && it.id == args.opt("device_id") }
            ?: throw RemoteFailure("UNKNOWN_DEVICE")
        result.put("device_id", device.id).put("device_name", device.name)
        val peer = endpoint(device)
        if (peer.device != device) throw RemoteFailure("DEVICE_CHANGED")
        if (name == RemoteToolCatalog.LIST) {
            val info = peer.probe()
            return AgentModelClient.ToolResult(result.put("ok", true).put("model", info.model)
                .put("android", info.android).put("latency_ms", info.latencyMs).toString())
        }
        if (name == RemoteToolCatalog.INPUT && !device.control) throw RemoteFailure("CONTROL_DISABLED")
        val command = if (name == RemoteToolCatalog.TERMINAL) {
            if (!device.terminal) throw RemoteFailure("TERMINAL_DISABLED")
            val text = args.opt("command") as? String ?: throw RemoteFailure("INVALID_ARGUMENT")
            require(text.isNotBlank() && text.length <= 4096 && text.none {
                it.isISOControl() && it != '\n' || it.category == CharCategory.FORMAT
            })
            val timeout = args.integer("timeout_ms", 30_000)
            require(timeout in 1000..120_000)
            val request = RemoteApproval.Request(device, text, timeout)
            if (!approve(request)) throw RemoteFailure("APPROVAL_DENIED")
            request
        } else null

        controller.throwIfCancelled()
        checkAllowed(name)
        return withTimeout(12_000L + (command?.timeoutMs ?: 22_000)) {
            peer.useConnection { link ->
                // Re-check after approval, connection setup and any wait for another conversation.
                checkAllowed(name)
                if (endpoint(device) !== peer) throw RemoteFailure("DEVICE_CHANGED")
                currentCoroutineContext().ensureActive()
                when (name) {
                    RemoteToolCatalog.OBSERVE -> RemoteScreen.observe(peer, link, args, runId, vision, result, now)
                    RemoteToolCatalog.INPUT -> {
                        val observeAfter = args.optBoolean("observe_after", false)
                        if (observeAfter) checkAllowed(RemoteToolCatalog.OBSERVE)
                        val frame = peer.frame ?: throw RemoteFailure("STALE_OBSERVATION")
                        val action = frame.input(args, runId, now())
                        peer.observed(null)
                        if (RemoteScreen.window(link) != frame.window) throw RemoteFailure("SCREEN_CHANGED")
                        checkAllowed(name)
                        if (endpoint(device) !== peer) throw RemoteFailure("DEVICE_CHANGED")
                        frame.requireFresh(args, runId, now())
                        currentCoroutineContext().ensureActive()
                        link.execute(action).checked()
                        result.put("ok", true).put("status", "sent").put("action", args.getString("action"))
                        if (observeAfter && enabled(RemoteToolCatalog.OBSERVE)) {
                            // A failed post-action read must not cause a second tap.
                            delay(180)
                            val next = JSONObject().put("include_screenshot", vision)
                                .put("include_ui_tree", !vision).put("max_nodes", 30)
                            RemoteScreen.observe(peer, link, next, runId, vision, result, now)
                        } else AgentModelClient.ToolResult(result.toString())
                    }
                    RemoteToolCatalog.TERMINAL -> {
                        peer.observed(null)
                        terminal(link, checkNotNull(command), result)
                    }
                    else -> throw RemoteFailure("TOOL_DISABLED")
                }
            }
        }
    }

    private suspend fun terminal(
        link: RemoteConnection, request: RemoteApproval.Request, result: JSONObject,
    ): AgentModelClient.ToolResult {
        val seconds = (request.timeoutMs + 999) / 1000
        val output = withTimeout(request.timeoutMs + 1500L) {
            link.execute("/system/bin/timeout -k 1 $seconds /system/bin/sh -c " + shellQuote(request.command))
        }
        val timedOut = output.exit == 124
        result.put("ok", output.exit == 0).put("identity", "root")
            .put("status", if (timedOut) "timed_out" else if (output.exit == 0) "exited" else "failed")
            .put("exit_code", output.exit).put("timed_out", timedOut)
            .put("stdout", output.stdout.decodeToString()).put("stderr", output.stderr.decodeToString())
            .put("stdout_truncated", output.stdoutTruncated).put("stderr_truncated", output.stderrTruncated)
            .put("output_truncated", output.stdoutTruncated || output.stderrTruncated)
        return AgentModelClient.ToolResult(result.toString())
    }
}
