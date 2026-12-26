package io.github.mangi.eta.agent.mcp

import android.util.Base64
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.agent.model.catalog.AgentToolGroup
import io.github.mangi.eta.agent.model.catalog.AgentToolGroups
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal class McpRunTool(
    val modelName: String,
    val server: McpServerSetting,
    val definition: McpToolDefinition,
    val bearerToken: String?,
)

/**
 * 一次 run 使用冻结的 MCP 工具目录，设置变更从下一次 run 生效。
 *
 * 启用工具数在 [DIRECT_TOOL_LIMIT] 以内时直接展开到模型工具数组；
 * 超出时自动切入 [McpCatalogTools] 目录模式，兼顾 Provider 工具上限与全量可达性。
 * 渐进加载（deferred 暴露模式）下它同时充当 [AgentModelClient.DynamicToolGroupProjection]：
 * 每个「有可用工具」的 server 折叠成一个动态延迟组（id 取自服务器名称），
 * 未打开的 server 只在组索引里占一行。打开后，快照提供参数文档与转发所用的 schema。
 */
internal class McpRunSnapshot private constructor(
    val tools: List<McpRunTool>,
    private val groupIds: Map<String, String>,
    val truncated: Boolean = false,
) : AgentModelClient.DynamicToolGroupProjection {
    constructor(tools: List<McpRunTool>) : this(tools, assignGroupIds(tools.map { it.server }))

    private val byModelName = tools.associateBy(McpRunTool::modelName)

    init {
        require(byModelName.size == tools.size && byModelName.keys.all(modelNamePattern::matches))
    }

    private val byLegacyName = tools.groupBy { legacyModelToolName(it.server.id, it.definition.name) }
        .filterKeys { it !in byModelName }
        .mapNotNull { (name, matches) -> matches.singleOrNull()?.let { name to it } }
        .toMap()

    fun resolve(modelName: String): McpRunTool? = byModelName[modelName] ?: byLegacyName[modelName]

    private val toolAliasesByServer = byLegacyName.entries.groupBy { it.value.server.id }
    private val toolGroups = tools.groupBy { it.server.id }.map { (serverId, serverTools) ->
        val server = serverTools.first().server
        val groupId = groupIds.getValue(serverId)
        AgentToolGroup(
            id = groupId,
            summary = buildString {
                append("MCP 服务器「").append(server.name).append("」的 ")
                    .append(serverTools.size).append(" 个工具：")
                append(serverTools.take(MCP_SUMMARY_TOOL_LIMIT).joinToString("、") { it.definition.name })
                if (serverTools.size > MCP_SUMMARY_TOOL_LIMIT) append(" 等")
            },
            toolNames = serverTools.map { it.modelName }.toSet(),
            label = "MCP 服务器「${server.name}」",
            aliases = setOf("mcp:$serverId", server.name, "mcp:${server.name}") - groupId,
            toolAliases = toolAliasesByServer[serverId].orEmpty().associate { (legacy, tool) ->
                legacy to tool.modelName
            },
        )
    }

    val usesCatalogMode: Boolean get() = tools.size > DIRECT_TOOL_LIMIT

    fun serverSummaries(): List<Pair<String, Int>> {
        val counts = LinkedHashMap<String, Int>()
        tools.forEach { tool ->
            counts[tool.server.name] = (counts[tool.server.name] ?: 0) + 1
        }
        return counts.entries.map { it.key to it.value }
    }

    fun groupIdForServer(serverId: String): String? = groupIds[serverId]

    override fun deferredGroups(): List<AgentToolGroup> = toolGroups

    override fun appendTools(destination: JSONArray, openedGroupIds: Set<String>?) {
        val projected = if (openedGroupIds == null) {
            tools
        } else {
            val opened = openedGroupIds.mapNotNullTo(hashSetOf()) { key ->
                AgentToolGroups.resolveGroup(key, toolGroups)?.id
            }
            tools.filter { groupIds.getValue(it.server.id) in opened }
        }
        projected.forEach { tool ->
            val description = buildString {
                append("MCP 服务器「").append(tool.server.name).append("」提供的工具")
                tool.definition.description.trim().takeIf { it.isNotBlank() }?.let {
                    append("。 ").append(it)
                }
            }
            destination.put(
                AgentToolSchema.function(
                    name = tool.modelName,
                    description = description,
                    parameters = parseSchemaObject(tool.definition.inputSchemaJson),
                ),
            )
        }
    }

    override fun appendModelTools(destination: JSONArray) {
        if (usesCatalogMode) McpCatalogTools.appendSchemas(this, destination)
        else appendTools(destination, openedGroupIds = null)
    }

    companion object {
        /** 组索引一行的工具名摘录上限：索引的价值在短，全量名字交给搜索。 */
        private const val MCP_SUMMARY_TOOL_LIMIT = 6
        private const val MAX_MODEL_NAME_LENGTH = 64
        // Keeps UUID group IDs usable and leaves room for a tool name and collision suffix.
        private const val MAX_SERVER_SLUG_LENGTH = 36
        private val nonSlugChars = Regex("[^a-z0-9]+")
        private val nonToolNameChars = Regex("[^A-Za-z0-9_-]+")
        private val legacyNonToolNameChars = Regex("[^A-Za-z0-9_-]")
        private val modelNamePattern = Regex("[A-Za-z0-9_-]{1,$MAX_MODEL_NAME_LENGTH}")
        private val serverSlugPattern = Regex("[a-z0-9_-]{1,$MAX_SERVER_SLUG_LENGTH}")

        val EMPTY = McpRunSnapshot(emptyList())
        private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val refreshing: MutableSet<String> = ConcurrentHashMap.newKeySet()

        suspend fun loadCached(): McpRunSnapshot =
            fromServers(McpServerRepository.enabledServers().map { it to null })

        const val DIRECT_TOOL_LIMIT = 64
        const val MAX_SNAPSHOT_TOOLS = 4_096

        suspend fun load(deferred: Boolean = false): McpRunSnapshot {
            val now = System.currentTimeMillis()
            val configured = McpServerRepository.enabledServers()
            val loaded = coroutineScope {
                configured.map { server ->
                    async(Dispatchers.IO) {
                        val token = runCatching { McpOAuthManager.resolveAccessToken(server) }.getOrElse { failure ->
                            if (failure is CancellationException) throw failure
                            if (failure is McpOAuthException) {
                                AndroidAgentLogger.warn(
                                    "MCP OAuth token unavailable for run: serverId=${server.id} code=${failure.code}",
                                )
                            }
                            null
                        }
                        val canRefresh = server.authorizationType != McpAuthorizationType.OAUTH || !token.isNullOrBlank()
                        if (!canRefresh || !needsRefresh(server, now)) return@async server to token
                        if (deferred && server.tools.isNotEmpty()) {
                            // Keep this run frozen and refresh the next run's directory off the critical path.
                            scheduleRefresh(server.id)
                            return@async server to token
                        }
                        val refreshed = try {
                            val discovery = McpServerManager.discover(server, token) { rejected ->
                                McpOAuthManager.refreshOnUnauthorized(server, rejected)
                            }
                            McpServerRepository.updateDiscovery(server, discovery, token)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                        (refreshed ?: server) to token
                    }
                }.awaitAll()
            }
            val snapshot = fromServers(loaded)
            if (!deferred && snapshot.usesCatalogMode) {
                AndroidAgentLogger.info(
                    "MCP run tools catalog mode: enabled=${snapshot.tools.size} " +
                        "servers=${snapshot.serverSummaries().size} direct_limit=$DIRECT_TOOL_LIMIT",
                )
            }
            if (snapshot.truncated) {
                AndroidAgentLogger.warn(
                    "MCP run tools snapshot truncated at safety limit=$MAX_SNAPSHOT_TOOLS",
                )
            }
            return snapshot
        }

        internal fun parseSchemaObject(rawSchema: String): JSONObject =
            runCatching { JSONObject(rawSchema) }.getOrElse { JSONObject().put("type", "object") }

        internal fun fromServers(configured: List<Pair<McpServerSetting, String?>>): McpRunSnapshot {
            val candidatesWithOverflow = configured.asSequence().flatMap { (server, token) ->
                server.activeTools.asSequence().map { Triple(server, it, token) }
            }.distinctBy { (server, tool) -> server.id to tool.name }.take(MAX_SNAPSHOT_TOOLS + 1).toList()
            val active = candidatesWithOverflow.take(MAX_SNAPSHOT_TOOLS)
            val groupIds = assignGroupIds(active.map { it.first })
            val candidates = active.associate { (server, tool) ->
                val slug = groupIds.getValue(server.id).removePrefix("mcp:")
                val operation = tool.name.replace(nonToolNameChars, "_").trim('_').ifBlank { "tool" }
                (server.id to tool.name) to "mcp__${slug}__${operation}"
            }
            val counts = candidates.values.groupingBy { it }.eachCount()
            val used = candidates.values.filterTo(hashSetOf()) { it.length <= MAX_MODEL_NAME_LENGTH }
            // Reserve clean names before allocating suffixes in a stable order.
            val toolOrder = compareBy<Pair<String, String>>({ it.first }, { it.second })
            val modelNames = candidates.toSortedMap(toolOrder).mapValues { (key, name) ->
                if (name.length <= MAX_MODEL_NAME_LENGTH && counts.getValue(name) == 1) name
                else {
                    val (serverId, toolName) = key
                    val digest = digest8("$serverId\u0000$toolName").take(6)
                    generateSequence(1) { it + 1 }.map { attempt ->
                        val suffix = if (attempt == 1) "_$digest" else "_${digest}__$attempt"
                        name.take(MAX_MODEL_NAME_LENGTH - suffix.length).trimEnd('_') + suffix
                    }.first(used::add)
                }
            }
            return McpRunSnapshot(active.map { (server, tool, token) ->
                McpRunTool(modelNames.getValue(server.id to tool.name), server, tool, token)
            }, groupIds, truncated = candidatesWithOverflow.size > MAX_SNAPSHOT_TOOLS)
        }

        private fun assignGroupIds(servers: List<McpServerSetting>): Map<String, String> {
            val byId = servers.associateBy { it.id }.toSortedMap()
            val legacyOwners = byId.keys.associateBy { "mcp:$it" }
            fun preservesLegacyIds(serverId: String, groupId: String) = (legacyOwners[groupId] ?: serverId) == serverId
            val idParts = byId.keys.associateWith { it.lowercase().filter { ch -> ch in 'a'..'z' || ch in '0'..'9' } }
            val bases = byId.mapValues { (id, server) ->
                val slug = server.name.lowercase().replace(nonSlugChars, "_").trim('_').take(24).trimEnd('_')
                    .ifEmpty { idParts.getValue(id).take(8).ifEmpty { "server" } }
                "mcp:$slug"
            }
            val baseCounts = bases.values.groupingBy { it }.eachCount()
            val uniqueBases = bases.filter { (id, base) ->
                baseCounts.getValue(base) == 1 && preservesLegacyIds(id, base)
            }
            val suffixed = (bases - uniqueBases.keys).mapValues { (id, base) ->
                val suffix = idParts.getValue(id).take(6).ifEmpty { digest8(id).take(6) }
                "${base}_$suffix"
            }
            val suffixCounts = suffixed.values.groupingBy { it }.eachCount()
            val reserved = uniqueBases.values.toSet()
            val uniqueSuffixes = suffixed.filter { (id, groupId) ->
                suffixCounts.getValue(groupId) == 1 && groupId !in reserved && preservesLegacyIds(id, groupId)
            }
            val assigned = uniqueBases + uniqueSuffixes
            val used = assigned.values.toMutableSet()
            return assigned + (bases - assigned.keys).mapValues { (id, base) ->
                val legacy = "mcp:$id"
                if (serverSlugPattern.matches(id) && "__" !in id && !id.endsWith('_') && used.add(legacy)) legacy
                else {
                    val digest = digest8(id)
                    generateSequence(1) { it + 1 }.map { attempt ->
                        val suffix = if (attempt == 1) "_$digest" else "_${digest}_$attempt"
                        base.take("mcp:".length + MAX_SERVER_SLUG_LENGTH - suffix.length).trimEnd('_') + suffix
                    }.first { preservesLegacyIds(id, it) && used.add(it) }
                }
            }
        }

        private fun needsRefresh(server: McpServerSetting, now: Long): Boolean =
            server.lastProtocolVersion == null ||
                server.lastProtocolVersion == McpProtocolMode.LATEST &&
                (server.toolsExpireAt == null || server.toolsExpireAt <= now)

        private fun scheduleRefresh(serverId: String) {
            if (!refreshing.add(serverId)) return
            refreshScope.launch {
                try {
                    McpServerManager.refresh(serverId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Best effort: the frozen run keeps the cached catalog either way.
                } finally {
                    refreshing.remove(serverId)
                }
            }
        }

        internal fun legacyModelToolName(serverId: String, toolName: String): String {
            val serverPart = serverId.filter(Char::isLetterOrDigit).take(8).ifBlank { "server" }
            val normalized = toolName
                .replace(legacyNonToolNameChars, "_")
                .trim('_')
                .take(30)
                .ifBlank { "tool" }
            val digest = digest8("$serverId\u0000$toolName")
            return "mcp_${serverPart}_${normalized}_$digest"
        }

        private fun digest8(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .take(4)
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}

internal class McpToolExecutor(
    private val snapshot: McpRunSnapshot,
) : AgentModelClient.ToolExecutor, AutoCloseable {
    private val lifecycleLock = Any()
    private val clients = mutableMapOf<String, McpHttpClient>()
    private var closed = false

    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        if (snapshot.usesCatalogMode) {
            when (toolCall.name) {
                McpCatalogTools.SEARCH_TOOL -> return executeCatalogSearch(toolCall.argumentsJson)
                McpCatalogTools.CALL_TOOL -> return executeCatalogCall(toolCall.argumentsJson)
            }
        }
        val tool = snapshot.resolve(toolCall.name) ?: return failure(
            code = "UNKNOWN_MCP_TOOL",
            message = "MCP 工具未在本次运行中启用",
        )
        val arguments = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "MCP 工具参数不是 JSON object") }
        return invokeTool(tool, arguments)
    }

    fun contains(toolName: String): Boolean =
        snapshot.resolve(toolName) != null ||
            (snapshot.usesCatalogMode && McpCatalogTools.isMetaTool(toolName))

    override fun close() {
        val closing = synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            clients.values.toList().also { clients.clear() }
        }
        closing.forEach { runCatching { it.close() } }
    }

    private fun executeCatalogSearch(argumentsJson: String): AgentModelClient.ToolResult {
        if (synchronized(lifecycleLock) { closed }) {
            return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
        }
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "搜索参数不是 JSON object") }
        return AgentModelClient.ToolResult(content = McpCatalogTools.search(snapshot, args).toString())
    }

    private fun executeCatalogCall(argumentsJson: String): AgentModelClient.ToolResult {
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "调用参数不是 JSON object") }
        val targetName = args.optString("tool").trim()
        if (targetName.isEmpty()) {
            return failure("INVALID_ARGUMENT", "缺少必填参数 tool，请先通过 ${McpCatalogTools.SEARCH_TOOL} 查询")
        }
        val serverFilter = args.optString("server").trim().takeIf(String::isNotEmpty)
        val toolArguments = when (val raw = args.opt("arguments")) {
            null, JSONObject.NULL -> JSONObject()
            is JSONObject -> raw
            else -> return failure("INVALID_ARGUMENT", "参数 arguments 必须是 JSON object")
        }
        return when (val resolution = McpCatalogTools.resolveTarget(snapshot, targetName, serverFilter)) {
            is McpCatalogTools.Resolution.Matched -> invokeTool(resolution.tool, toolArguments)
            is McpCatalogTools.Resolution.Ambiguous -> AgentModelClient.ToolResult(
                content = McpCatalogTools.ambiguousPayload(resolution.candidates).toString(),
            )
            McpCatalogTools.Resolution.NotFound -> failure(
                code = "UNKNOWN_MCP_TOOL",
                message = "未找到已启用的 MCP 工具，请先调用 ${McpCatalogTools.SEARCH_TOOL} 确认名称",
            )
        }
    }

    private fun invokeTool(tool: McpRunTool, arguments: JSONObject): AgentModelClient.ToolResult {
        if (tool.server.authorizationType == McpAuthorizationType.OAUTH && tool.bearerToken.isNullOrBlank()) {
            return failure(
                code = "MCP_OAUTH_REAUTH_REQUIRED",
                message = "MCP 服务器「${tool.server.name}」的 OAuth 授权已失效或未完成，请前往「设置 → MCP 服务器」重新授权",
            )
        }
        return runCatching {
            val client = synchronized(lifecycleLock) {
                if (closed) return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
                clients[tool.server.id] ?: McpHttpClient(
                    server = tool.server,
                    bearerToken = tool.bearerToken,
                    onUnauthorizedRefresh = if (tool.server.authorizationType == McpAuthorizationType.OAUTH) {
                        { rejected -> McpOAuthManager.refreshOnUnauthorized(tool.server, rejected) }
                    } else {
                        null
                    },
                ).also { clients[tool.server.id] = it }
            }
            adaptResult(tool, client.callTool(tool.definition, arguments))
        }.getOrElse { failure ->
            when {
                failure is McpOAuthException && failure.requiresReauthorization -> failure(
                    code = "MCP_OAUTH_REAUTH_REQUIRED",
                    message = "MCP 服务器「${tool.server.name}」的 OAuth 授权已过期，请前往「设置 → MCP 服务器」重新授权",
                )
                failure is McpHttpStatusException && isOAuthAuthFailure(tool.server, failure) -> failure(
                    code = "MCP_OAUTH_REAUTH_REQUIRED",
                    message = "MCP 服务器「${tool.server.name}」需要重新完成 OAuth 授权，请前往「设置 → MCP 服务器」重新授权",
                )
                else -> failure("MCP_CALL_FAILED", "MCP 工具调用失败")
            }
        }
    }

    private fun isOAuthAuthFailure(server: McpServerSetting, failure: McpHttpStatusException): Boolean {
        if (server.authorizationType != McpAuthorizationType.OAUTH) return false
        if (failure.code == 401) return true
        if (failure.code == 403) {
            val challenge = failure.wwwAuthenticate?.let { McpOAuthClient.parseBearerChallenge(it.lines()) }
            return challenge?.error == "insufficient_scope"
        }
        return false
    }

    private fun adaptResult(tool: McpRunTool, result: JSONObject): AgentModelClient.ToolResult {
        val resultType = result.optString("resultType")
        if (resultType == "input_required") {
            return failure(
                code = "MCP_INPUT_REQUIRED_UNSUPPORTED",
                message = "当前版本暂不支持 MCP 工具在执行中请求补充输入",
            )
        }
        if (tool.server.lastProtocolVersion == McpProtocolMode.LATEST && resultType != "complete") {
            return failure(
                code = "MCP_RESULT_TYPE_UNSUPPORTED",
                message = "MCP 工具返回了不支持的结果类型",
            )
        }
        val content = result.optJSONArray("content") ?: JSONArray()
        val textItems = JSONArray()
        val images = mutableListOf<AgentModelClient.ModelImage>()
        var textBytes = 0
        var imageBytes = 0
        var truncated = false
        var omittedItems = 0
        for (index in 0 until content.length()) {
            val item = content.optJSONObject(index) ?: continue
            when (item.optString("type")) {
                "text" -> {
                    val text = item.optString("text")
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (remaining > 0) {
                        val bounded = text.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < text.length) truncated = true
                    } else if (text.isNotEmpty()) {
                        truncated = true
                    }
                }
                "image" -> {
                    val mimeType = item.optString("mimeType")
                    val data = item.optString("data")
                    if (!mimeType.startsWith("image/") || data.isBlank()) {
                        omittedItems += 1
                        continue
                    }
                    val bytes = runCatching { Base64.decode(data, Base64.DEFAULT).size }.getOrNull()
                    if (bytes == null || bytes <= 0 || imageBytes + bytes > MAX_IMAGE_BYTES) {
                        omittedItems += 1
                        continue
                    }
                    images += AgentModelClient.ModelImage(
                        reference = "data:$mimeType;base64,$data",
                        mimeType = mimeType,
                        bytes = bytes,
                        source = "mcp",
                    )
                    imageBytes += bytes
                }
                "resource" -> {
                    val resource = item.optJSONObject("resource")
                    val resourceText = resource?.optString("text").orEmpty()
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (resourceText.isNotBlank() && remaining > 0) {
                        val bounded = resourceText.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < resourceText.length) truncated = true
                    } else if (resource?.has("blob") == true || resourceText.isNotBlank()) {
                        omittedItems += 1
                    }
                }
                "resource_link" -> {
                    val uri = item.optString("uri")
                    if (uri.isNotBlank()) {
                        val label = item.optString("name").ifBlank { item.optString("title") }
                        val rendered = if (label.isBlank()) uri else "$label: $uri"
                        val remaining = MAX_TEXT_BYTES - textBytes
                        if (remaining > 0) {
                            val bounded = rendered.takeUtf8Bytes(remaining)
                            textItems.put(bounded)
                            textBytes += bounded.toByteArray().size
                            if (bounded.length < rendered.length) truncated = true
                        } else {
                            truncated = true
                        }
                    } else {
                        omittedItems += 1
                    }
                }
                "audio" -> omittedItems += 1
                else -> omittedItems += 1
            }
        }
        val payload = JSONObject()
            .put("ok", !result.optBoolean("isError", false))
            .put("server", tool.server.name)
            .put("tool", tool.definition.name)
            .put("content", textItems)
        result.opt("structuredContent")?.takeUnless { it == JSONObject.NULL }?.let { structured ->
            val encoded = structured.toString()
            if (encoded.toByteArray().size <= MAX_STRUCTURED_BYTES) {
                payload.put("structured_content", structured)
            } else {
                truncated = true
            }
        }
        if (truncated) payload.put("truncated", true)
        if (omittedItems > 0) payload.put("omitted_items", omittedItems)
        if (result.optBoolean("isError", false)) payload.put("code", "MCP_TOOL_ERROR")
        return AgentModelClient.ToolResult(
            content = payload.toString(),
            images = images,
        )
    }

    private fun failure(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    private companion object {
        const val MAX_TEXT_BYTES = 64 * 1024
        const val MAX_STRUCTURED_BYTES = 64 * 1024
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    }
}

internal fun String.takeUtf8Bytes(maxBytes: Int): String {
    if (toByteArray().size <= maxBytes) return this
    var low = 0
    var high = length
    while (low < high) {
        val middle = (low + high + 1) / 2
        if (substring(0, middle).toByteArray().size <= maxBytes) low = middle else high = middle - 1
    }
    return substring(0, low)
}

internal class RoutingToolExecutor(
    private val local: AgentModelClient.ToolExecutor,
    private val mcp: McpToolExecutor,
) : AgentModelClient.ToolExecutor, AutoCloseable {
    override fun execute(toolCall: AgentModelClient.ToolCall): AgentModelClient.ToolResult =
        if (mcp.contains(toolCall.name)) mcp.execute(toolCall) else local.execute(toolCall)

    override fun close() {
        runCatching { mcp.close() }
        (local as? AutoCloseable)?.let { runCatching { it.close() } }
    }
}
