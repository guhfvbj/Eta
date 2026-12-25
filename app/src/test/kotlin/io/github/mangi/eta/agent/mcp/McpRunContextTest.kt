package io.github.mangi.eta.agent.mcp

import android.app.Application
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.subagent.SubagentToolGuard
import io.github.mangi.eta.agent.tool.ToolExecutionDecision
import io.github.mangi.eta.agent.model.catalog.AgentToolGroups
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.McpDiscoveryTruncation
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.repository.McpServerRepository
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class McpRunContextTest {
    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("eta.db")
        McpServerRepository.init(context)
        runBlocking {
            McpServerRepository.servers().forEach { McpServerRepository.delete(it.id) }
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            runCatching { McpServerRepository.servers().forEach { McpServerRepository.delete(it.id) } }
        }
        EtaDatabase.closeForTests()
    }

    @Test
    fun loadRetainsAllActiveToolsAcrossFourServers() = runBlocking {
        val servers = storeLargeCatalog()
        McpServerRepository.add(servers.first().copy(id = "disabled", enabled = false), bearerToken = "")

        val snapshot = McpRunSnapshot.load(deferred = true)
        val expected = servers.flatMap { server -> server.activeTools.map { server.id to it.name } }

        assertEquals(96, snapshot.tools.size)
        assertEquals(expected, snapshot.tools.map { it.server.id to it.definition.name })
        assertEquals(96, snapshot.tools.map { it.modelName }.toSet().size)
        assertEquals("mcp__server_one__read_one_1", snapshot.tools.first().modelName)
        assertEquals("three", snapshot.tools[63].server.id)
        assertEquals("three", snapshot.tools[64].server.id)
        assertEquals("four", snapshot.tools[72].server.id)
        val groups = snapshot.deferredGroups()
        assertEquals(listOf("mcp:server_one", "mcp:server_two", "mcp:server_three", "mcp:server_four"), groups.map { it.id })
        servers.zip(groups).forEach { (server, group) ->
            assertEquals(24, group.toolNames.size)
            assertEquals(snapshot.tools.filter { it.server.id == server.id }
                .map { it.modelName }.toSet(), group.toolNames)
        }
        val lateTools = listOf(snapshot.tools[64], snapshot.tools[71], snapshot.tools[72], snapshot.tools.last())
        lateTools.forEach { tool -> assertEquals(tool, snapshot.resolve(tool.modelName)) }
        assertEquals(setOf("mcp:server_three", "mcp:server_four"), AgentToolGroups.deferredGroupsOf(lateTools.map { it.modelName }, groups))
        assertFalse(snapshot.tools.any { it.definition.name == "disabled_tool" || it.server.id == "disabled" })
    }

    @Test
    fun directViewUsesCatalogWhileDeferredGroupsKeepAllActiveMcpTools() = runBlocking {
        storeLargeCatalog()
        val snapshot = McpRunSnapshot.load(deferred = true)
        val allNames = snapshot.tools.map { it.modelName }
        fun JSONArray.names() = (0 until length()).map { getJSONObject(it).getJSONObject("function").getString("name") }

        val upfront = JSONArray().also(snapshot::appendModelTools)
        val catalog = listOf(McpCatalogTools.SEARCH_TOOL, McpCatalogTools.CALL_TOOL)
        assertEquals(catalog, upfront.names())
        val withLocal = JSONArray().put(JSONObject().put("function", JSONObject().put("name", "local")))
        snapshot.appendModelTools(withLocal)
        assertEquals(listOf("local") + catalog, withLocal.names())

        val permitted = JSONArray().also { snapshot.appendTools(it, openedGroupIds = null) }
        assertEquals(96, permitted.length())
        assertEquals(allNames, permitted.names())
        val opened = snapshot.deferredGroups().mapTo(linkedSetOf()) { it.id }
        val progressive = JSONArray().also { snapshot.appendTools(it, opened) }
        assertEquals(96, progressive.length())
        assertEquals(allNames, progressive.names())
        val lateOnly = JSONArray().also { snapshot.appendTools(it, setOf("mcp:server_three", "mcp:four")) }
        assertEquals(allNames.drop(48), lateOnly.names())
        assertEquals(0, JSONArray().also { snapshot.appendTools(it, emptySet()) }.length())
    }

    @Test
    fun deferredGroupIdsUseShortSlugsAndResolveCollisionsIndependentlyOfOrder() {
        val github = "12345678-0000-4000-8000-000000000001"
        val nonAscii = "ABCDEF01-0000-4000-8000-000000000002"
        val hooknext = "33333300-0000-4000-8000-000000000003"
        val duplicate = "44444400-0000-4000-8000-000000000004"
        val collidingFirst = "55555500-0000-4000-8000-000000000005"
        val collidingSecond = "55555500-0000-4000-8000-000000000006"
        val long = "77777700-0000-4000-8000-000000000007"
        val definition = McpToolDefinition("lookup", inputSchemaJson = """{"type":"object"}""")
        val tools = listOf(
            github to "GitHub", nonAscii to "工具！", hooknext to " HookNext!! ", duplicate to "hooknext",
            collidingFirst to "Protohub", collidingSecond to "Protohub", long to "abcdefghijklmnopqrstuvwxyz",
            "---" to "!!!",
        ).map { (id, name) -> McpRunTool(id, McpServerSetting(id, name, "https://example.invalid/mcp"), definition, null) }
        val snapshot = McpRunSnapshot(tools)
        val expected = mapOf(
            github to "mcp:github", nonAscii to "mcp:abcdef01", hooknext to "mcp:hooknext_333333",
            duplicate to "mcp:hooknext_444444", collidingFirst to "mcp:$collidingFirst",
            collidingSecond to "mcp:$collidingSecond", long to "mcp:abcdefghijklmnopqrstuvwx", "---" to "mcp:server",
        )
        fun groupsByTool(snapshot: McpRunSnapshot) = snapshot.deferredGroups().associate { it.toolNames.single() to it.id }
        assertEquals(expected, groupsByTool(snapshot))
        assertEquals(expected, groupsByTool(McpRunSnapshot(tools.reversed())))
        val canonical = JSONArray().also { snapshot.appendTools(it, setOf("mcp:github")) }
        val legacy = JSONArray().also { snapshot.appendTools(it, setOf("mcp:$github")) }
        assertEquals(github, canonical.getJSONObject(0).getJSONObject("function").getString("name"))
        assertEquals(canonical.toString(), legacy.toString())
        assertEquals(canonical.toString(), JSONArray().also { snapshot.appendTools(it, setOf("GitHub")) }.toString())
        assertEquals(0, JSONArray().also { snapshot.appendTools(it, setOf("Protohub")) }.length())
    }

    @Test
    fun modelNamesUseGroupSlugsAndResolveLegacyNames() {
        val nuke = modelServer("556067a3-0000-4000-8000-000000000001", "Nuke", "findUserByName")
        val github = modelServer("github-id", "GitHub", "create_branch")
        val firecrawl = modelServer("fire-id", "Firecrawl", "firecrawl_scrape")
        val unicode = modelServer("ABCDEF01-0000-4000-8000-000000000002", "工具！", "查找")
        val snapshot = McpRunSnapshot.fromServers(listOf(nuke, github, firecrawl, unicode).map { it to null })
        assertEquals(listOf(
            "mcp__nuke__findUserByName", "mcp__github__create_branch", "mcp__firecrawl__firecrawl_scrape",
            "mcp__abcdef01__tool",
        ), snapshot.tools.map { it.modelName })
        val legacy = "mcp_556067a3_findUserByName_fc2943b0"
        assertEquals(legacy, McpRunSnapshot.legacyModelToolName(nuke.id, "findUserByName"))
        assertEquals(snapshot.tools.first(), snapshot.resolve(legacy))
        assertEquals(setOf("mcp:nuke"), AgentToolGroups.deferredGroupsOf(listOf(legacy), snapshot.deferredGroups()))
    }

    @Test
    fun toolCollisionsAndTruncationAreStableAndReserveCleanNames() {
        val longTool = "read_" + "query".repeat(15)
        val first = modelServer("12345678-0000-4000-8000-000000000001", "Server One",
            "read.item", "read item", "read_item_222827", longTool)
        val second = modelServer("abcdef01-0000-4000-8000-000000000002", "Server One", "read.item")

        fun snapshot(vararg servers: McpServerSetting) = McpRunSnapshot.fromServers(servers.map { it to null })
        fun modelNames(snapshot: McpRunSnapshot) =
            snapshot.tools.associate { (it.server.id to it.definition.name) to it.modelName }

        val original = snapshot(first, second)
        val names = modelNames(original)
        assertEquals(names, modelNames(snapshot(second, first.copy(tools = first.tools.reversed()))))
        assertEquals(names.size, names.values.toSet().size)
        assertTrue(names.values.all { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) })
        assertEquals("mcp__server_one_123456__read_item_222827__2", names[first.id to "read.item"])
        assertEquals("mcp__server_one_123456__read_item_288570", names[first.id to "read item"])
        assertEquals("mcp__server_one_123456__read_item_222827", names[first.id to "read_item_222827"])
        assertEquals("mcp__server_one_abcdef__read_item", names[second.id to "read.item"])
        val truncated = names.getValue(first.id to longTool)
        assertEquals(64, truncated.length)
        assertTrue(truncated.endsWith("_532f44"))
        original.deferredGroups().forEach { group ->
            assertTrue(group.toolNames.all { it.startsWith("mcp__${group.id.removePrefix("mcp:")}__") })
        }
    }

    @Test
    fun abnormalServerIdsStillProduceBoundedAsciiSlugs() {
        val common = "12345678" + "a".repeat(80)
        val servers = listOf(modelServer(common + "一", "工具", "lookup"), modelServer(common + "二", "工具", "lookup"))
        val snapshot = McpRunSnapshot.fromServers(servers.map { it to null })
        val groups = snapshot.deferredGroups()
        assertEquals(2, groups.map { it.id }.distinct().size)
        groups.forEach { group ->
            val slug = group.id.removePrefix("mcp:")
            assertTrue(slug.matches(Regex("[a-z0-9_-]{1,36}")))
            assertEquals("mcp__${slug}__lookup", group.toolNames.single())
        }
    }

    @Test
    fun equalDigestsGetUniqueCanonicalNamesAndDoNotExposeAmbiguousLegacyAliases() {
        val server = modelServer("collision-id", "Collision", "lookup!!&: ", "lookup@=/,^")
        val snapshot = McpRunSnapshot.fromServers(listOf(server to null))
        val reversed = McpRunSnapshot.fromServers(listOf(server.copy(tools = server.tools.reversed()) to null))
        assertEquals(listOf("mcp__collision__lookup_6c8594", "mcp__collision__lookup_6c8594__2"),
            snapshot.tools.map { it.modelName })
        assertEquals(snapshot.tools.map { it.modelName }, reversed.tools.reversed().map { it.modelName })
        val legacy = "mcp_collisio_lookup_6c8594d7"
        snapshot.tools.forEach { assertEquals(legacy, McpRunSnapshot.legacyModelToolName(server.id, it.definition.name)) }
        assertEquals(null, snapshot.resolve(legacy))
        assertTrue(AgentToolGroups.deferredGroupsOf(listOf(legacy), snapshot.deferredGroups()).isEmpty())
    }

    @Test
    fun firstDiscoveryRunsEnabledServersInParallel() = runBlocking {
        val arrivals = CountDownLatch(2)
        val concurrent = AtomicBoolean(true)
        val handler: (HttpExchange) -> Unit = { exchange ->
            arrivals.countDown()
            if (!arrivals.await(3, TimeUnit.SECONDS)) concurrent.set(false)
            exchange.respondDiscovery("lookup")
        }
        val first = localServer(handler)
        val second = localServer(handler)
        try {
            for ((id, server) in listOf("first" to first, "second" to second)) {
                McpServerRepository.add(McpServerSetting(
                    id, id, server.url(), enabledToolNames = setOf("lookup"),
                ), bearerToken = "")
            }
            val snapshot = McpRunSnapshot.load(deferred = true)
            assertTrue(concurrent.get())
            assertEquals(listOf("first", "second"), snapshot.tools.map { it.server.id })
            assertEquals(listOf("mcp:first", "mcp:second"), snapshot.deferredGroups().map { it.id })
            assertEquals(listOf("mcp__first__lookup", "mcp__second__lookup"), snapshot.tools.map { it.modelName })
        } finally {
            first.stop(0)
            second.stop(0)
        }
    }

    @Test
    fun expiredCatalogRemainsFrozenWhileRefreshPreservesCurrentToolSelection() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val service = localServer { exchange ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            exchange.respondDiscovery("cached", "new")
        }
        try {
            McpServerRepository.add(McpServerSetting(
                "cached", "cached", service.url(),
                tools = listOf(McpToolDefinition("cached", inputSchemaJson = """{"type":"object"}""")),
                enabledToolNames = setOf("cached"),
                lastProtocolVersion = McpProtocolMode.LATEST,
                toolsExpireAt = 0L,
            ), bearerToken = "")
            val cached = McpRunSnapshot.loadCached()
            assertEquals(listOf("cached"), cached.tools.map { it.definition.name })
            assertFalse(started.await(100, TimeUnit.MILLISECONDS))
            val snapshot = McpRunSnapshot.load(deferred = true)
            assertEquals(listOf("cached"), snapshot.tools.map { it.definition.name })
            assertEquals(snapshot.deferredGroups(), cached.deferredGroups())
            assertTrue(started.await(3, TimeUnit.SECONDS))
            McpServerRepository.setToolEnabled("cached", "cached", false)
            release.countDown()
            withTimeout(5_000) {
                while (McpServerRepository.serverById("cached")!!.tools.size != 2) delay(10)
            }
            assertTrue(McpServerRepository.serverById("cached")!!.activeTools.isEmpty())
            assertEquals(listOf("cached"), snapshot.tools.map { it.definition.name })
        } finally {
            release.countDown()
            service.stop(0)
        }
    }

    @Test
    fun discoveryUpdateStoresTruncationWithTheCurrentToolSelection() = runBlocking {
        val tool = McpToolDefinition("cached", inputSchemaJson = """{"type":"object"}""")
        val source = McpServerRepository.add(
            McpServerSetting("truncated", "Truncated", "https://example.invalid/mcp", tools = listOf(tool)),
            bearerToken = "",
        )
        McpServerRepository.setToolEnabled(source.id, tool.name, true)
        val discovery = source.copy(lastRefreshedAt = 1, toolsTruncationReason = McpDiscoveryTruncation.PAGE_LIMIT)
        val refreshed = checkNotNull(McpServerRepository.updateDiscovery(source, discovery, null))
        assertEquals(McpDiscoveryTruncation.PAGE_LIMIT, refreshed.toolsTruncationReason)
        assertEquals(McpDiscoveryTruncation.PAGE_LIMIT, McpServerRepository.serverById(source.id)?.toolsTruncationReason)
        assertEquals(listOf(tool), refreshed.activeTools)
    }

    @Test
    fun executorCallsLoadedToolsPast64OnStraddlingAndFourthServers() = runBlocking {
        val requestedMethods = ConcurrentLinkedQueue<String>()
        val requestedNames = ConcurrentLinkedQueue<String>()
        val server = localServer { exchange ->
            val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
            requestedMethods.add(request.getString("method"))
            val name = request.getJSONObject("params").getString("name")
            requestedNames.add(name)
            exchange.respond(JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
                .put("result", JSONObject().put("resultType", "complete").put("content", JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "executed $name")))).toString())
        }
        try {
            storeLargeCatalog(server.url())
            val snapshot = McpRunSnapshot.load(deferred = true)
            assertEquals(96, snapshot.tools.size)
            val targets = listOf(snapshot.tools[64], snapshot.tools[71], snapshot.tools[72], snapshot.tools.last())
            val executor = McpToolExecutor(snapshot)
            try {
                targets.forEachIndexed { index, tool ->
                    assertTrue(executor.contains(tool.modelName))
                    val name = if (index == 0) McpRunSnapshot.legacyModelToolName(tool.server.id, tool.definition.name)
                        else tool.modelName
                    val result = executor.execute(AgentModelClient.ToolCall("late-$index", name, "{}"))
                    val payload = JSONObject(result.content)
                    assertTrue(payload.getBoolean("ok"))

                    assertEquals(tool.server.name, payload.getString("server"))
                    assertEquals(tool.definition.name, payload.getString("tool"))
                    assertEquals("executed ${tool.definition.name}", payload.getJSONArray("content").getString(0))
                }
                assertEquals(List(targets.size) { "tools/call" }, requestedMethods.toList())
                assertEquals(targets.map { it.definition.name }, requestedNames.toList())
            } finally {
                executor.close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun enabledToolIsActiveRegardlessOfSchemaKeywords() {
        val definition = McpToolDefinition(
            name = "create_task",
            inputSchemaJson = """{"type":"object","anyOf":[]}""",
        )
        val server = McpServerSetting(
            id = "server",
            name = "Server",
            url = "https://example.com/mcp",
            tools = listOf(definition),
            enabledToolNames = setOf(definition.name),
        )

        assertEquals(listOf(definition), server.activeTools)
    }

    @Test
    fun snapshotUsesFrozenTokenAndReportsTruncatedOrUnsupportedContent() {
        val authorization = AtomicReference<String>()
        val server = localServer { exchange ->
            authorization.set(exchange.requestHeaders.getFirst("Authorization"))
            exchange.respond(
                """{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[{"type":"resource_link","name":"Docs","uri":"https://example.com/docs"},{"type":"audio","mimeType":"audio/wav","data":"AA=="},{"type":"text","text":"${"x".repeat(70_000)}"}]}}""",
            )
        }
        try {
            val definition = McpToolDefinition(
                name = "search",
                inputSchemaJson = """{"type":"object"}""",
            )
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
                tools = listOf(definition),
                enabledToolNames = setOf(definition.name),
            )
            val executor = McpToolExecutor(
                McpRunSnapshot(
                    listOf(McpRunTool("mcp_server_search", setting, definition, "run-token"))
                )
            )

            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_search", "{}")
            )
            executor.close()
            val payload = JSONObject(result.content)

            assertEquals("Bearer run-token", authorization.get())
            assertTrue(payload.getBoolean("truncated"))
            assertEquals(1, payload.getInt("omitted_items"))
            assertTrue(payload.getJSONArray("content").getString(0).contains("https://example.com/docs"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun closedExecutorDoesNotStartFirstRemoteCall() {
        val requests = AtomicInteger()
        val server = localServer { exchange ->
            requests.incrementAndGet()
            exchange.respond("""{"jsonrpc":"2.0","id":1,"result":{"resultType":"complete","content":[]}}""")
        }
        try {
            val definition = McpToolDefinition("search", inputSchemaJson = """{"type":"object"}""")
            val setting = McpServerSetting(
                id = "server",
                name = "Server",
                url = server.url(),
                lastProtocolVersion = McpProtocolMode.LATEST,
            )
            val executor = McpToolExecutor(
                McpRunSnapshot(
                    listOf(McpRunTool("mcp_server_search", setting, definition, null))
                )
            )
            executor.close()

            val result = executor.execute(
                AgentModelClient.ToolCall("call-1", "mcp_server_search", "{}")
            )

            assertEquals("MCP_EXECUTOR_CLOSED", JSONObject(result.content).getString("code"))
            assertEquals(0, requests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun upToDirectLimitProjectsAllToolsDirectlyWithoutCatalogMetaTools() {
        val server = syntheticServer("srv", "Alpha", count = McpRunSnapshot.DIRECT_TOOL_LIMIT)
        val snapshot = McpRunSnapshot.fromServers(listOf(server to null))
        val tools = JSONArray().also(snapshot::appendModelTools)
        val executor = McpToolExecutor(snapshot)

        assertFalse(snapshot.usesCatalogMode)
        assertFalse(snapshot.truncated)
        assertEquals(McpRunSnapshot.DIRECT_TOOL_LIMIT, tools.length())
        assertFalse(executor.contains(McpCatalogTools.SEARCH_TOOL))
        assertFalse(executor.contains(McpCatalogTools.CALL_TOOL))
    }

    @Test
    fun exceedingDirectLimitSwitchesToCatalogModeAndKeepsTailToolsReachable() {
        val calledName = AtomicReference<String>()
        val calledPath = AtomicReference<String>()
        val local = localServer { exchange ->
            val request = JSONObject(exchange.requestBody.bufferedReader().readText())
            val requestId = request.getInt("id")
            val params = request.getJSONObject("params")
            calledName.set(params.getString("name"))
            calledPath.set(params.getJSONObject("arguments").optString("path"))
            exchange.respond(
                """{"jsonrpc":"2.0","id":$requestId,"result":{"resultType":"complete","content":[{"type":"text","text":"extracted ok"}]}}""",
            )
        }
        try {
            val servers = listOf(
                syntheticServer("srv-a", "RemoteA", count = 5) to null,
                syntheticServer("srv-b", "RemoteB", count = 9) to null,
                syntheticServer("srv-c", "RemoteC", count = 3) to null,
                syntheticServer(
                    id = "srv-d",
                    name = "LocalMT",
                    count = 67,
                    url = local.url(),
                    nameAt = { index ->
                        when (index) {
                            65 -> "mt_zip_extract"
                            66 -> "mt_file_transfer_cancel"
                            else -> "mt_tool_$index"
                        }
                    },
                    descriptionAt = { index ->
                        if (index == 65) "Extract files from a zip archive" else "Tool number $index"
                    },
                ) to "secret-token",
            )
            val snapshot = McpRunSnapshot.fromServers(servers)
            val modelTools = JSONArray().also(snapshot::appendModelTools)

            assertTrue(snapshot.usesCatalogMode)
            assertEquals(84, snapshot.tools.size)
            assertEquals(2, modelTools.length())
            val searchTool = modelTools.getJSONObject(0).getJSONObject("function")
            val callTool = modelTools.getJSONObject(1).getJSONObject("function")
            assertEquals(McpCatalogTools.SEARCH_TOOL, searchTool.getString("name"))
            assertEquals(McpCatalogTools.CALL_TOOL, callTool.getString("name"))
            assertTrue(searchTool.getString("description").contains("84"))
            assertTrue(searchTool.getString("description").contains("LocalMT（67 个）"))

            val executor = McpToolExecutor(snapshot)
            val routing = RoutingToolExecutor(
                local = AgentModelClient.ToolExecutor { error("不应路由到本地工具") },
                mcp = executor,
            )
            try {
                // 搜索位于原 64 截断线之后的尾部工具，并验证默认返回 input_schema。
                val searchResult = routing.execute(
                    AgentModelClient.ToolCall(
                        "call-search",
                        McpCatalogTools.SEARCH_TOOL,
                        JSONObject().put("server", "LocalMT").put("query", "zip extract").toString(),
                    ),
                )
                val searchPayload = JSONObject(searchResult.content)
                assertTrue(searchPayload.getBoolean("ok"))
                assertEquals(84, searchPayload.getInt("total_enabled"))
                assertEquals(1, searchPayload.getInt("matched"))
                val matchedEntry = searchPayload.getJSONArray("tools").getJSONObject(0)
                val targetModelName = matchedEntry.getString("tool")
                assertEquals("mt_zip_extract", matchedEntry.getString("name"))
                assertTrue(matchedEntry.has("input_schema"))

                // 通过 mcp_call_tool 调用尾部第 83 号工具，确认实际可达。
                val callResult = routing.execute(
                    AgentModelClient.ToolCall(
                        "call-exec",
                        McpCatalogTools.CALL_TOOL,
                        JSONObject()
                            .put("tool", targetModelName)
                            .put("arguments", JSONObject().put("path", "/tmp/demo.zip"))
                            .toString(),
                    ),
                )
                val callPayload = JSONObject(callResult.content)
                assertTrue(callPayload.getBoolean("ok"))
                assertEquals("mt_zip_extract", calledName.get())
                assertEquals("/tmp/demo.zip", calledPath.get())
                assertEquals("extracted ok", callPayload.getJSONArray("content").getString(0))

                // 唯一原始工具名也可直接调用。
                val rawNameResult = routing.execute(
                    AgentModelClient.ToolCall(
                        "call-raw",
                        McpCatalogTools.CALL_TOOL,
                        JSONObject().put("tool", "mt_file_transfer_cancel").toString(),
                    ),
                )
                assertTrue(JSONObject(rawNameResult.content).getBoolean("ok"))
                assertEquals("mt_file_transfer_cancel", calledName.get())
            } finally {
                routing.close()
            }

            // 只读子分身仍通过 mcp_ 前缀护栏拦截目录元工具。
            assertTrue(
                SubagentToolGuard.evaluate(McpCatalogTools.CALL_TOOL, "{}", readonly = true)
                    is ToolExecutionDecision.Reject,
            )
            assertTrue(
                SubagentToolGuard.evaluate(McpCatalogTools.SEARCH_TOOL, "{}", readonly = true)
                    is ToolExecutionDecision.Reject,
            )
        } finally {
            local.stop(0)
        }
    }

    @Test
    fun catalogSearchPaginatesRespectsByteBudgetAndDisambiguatesDuplicateNames() {
        val largeSchema = JSONObject()
            .put("type", "object")
            .put("description", "x".repeat(20_000))
            .toString()
        val serverA = syntheticServer(
            id = "srv-a",
            name = "ServerA",
            count = 35,
            nameAt = { index -> if (index == 0) "shared_ping" else "alpha_$index" },
            schemaAt = { index -> if (index in 1..4) largeSchema else """{"type":"object"}""" },
        )
        val serverB = syntheticServer(
            id = "srv-b",
            name = "ServerB",
            count = 35,
            nameAt = { index -> if (index == 0) "shared_ping" else "beta_$index" },
        )
        val snapshot = McpRunSnapshot.fromServers(listOf(serverA to null, serverB to null))
        val executor = McpToolExecutor(snapshot)
        try {
            // 超大 schema 时按 48 KB 预算提前分页并给出 next_offset。
            val budgeted = JSONObject(
                executor.execute(
                    AgentModelClient.ToolCall(
                        "s1",
                        McpCatalogTools.SEARCH_TOOL,
                        JSONObject().put("server", "ServerA").put("offset", 1).put("limit", 10).toString(),
                    ),
                ).content,
            )
            assertTrue(budgeted.getBoolean("ok"))
            assertTrue(budgeted.getBoolean("truncated"))
            assertTrue(budgeted.getBoolean("has_more"))
            assertEquals(2, budgeted.getInt("returned"))
            assertEquals(3, budgeted.getInt("next_offset"))

            // include_schema=false 允许紧凑浏览名称列表。
            val compact = JSONObject(
                executor.execute(
                    AgentModelClient.ToolCall(
                        "s2",
                        McpCatalogTools.SEARCH_TOOL,
                        JSONObject().put("limit", 20).put("include_schema", false).toString(),
                    ),
                ).content,
            )
            assertEquals(20, compact.getInt("returned"))
            assertFalse(compact.getJSONArray("tools").getJSONObject(0).has("input_schema"))

            // 混合分隔符查询（如 shared-ping）可召回下划线工具名，且精确名称命中优先排前。
            val crossStyle = JSONObject(
                executor.execute(
                    AgentModelClient.ToolCall(
                        "s3",
                        McpCatalogTools.SEARCH_TOOL,
                        JSONObject().put("query", "shared-ping").put("include_schema", false).toString(),
                    ),
                ).content,
            )
            assertEquals(2, crossStyle.getInt("matched"))
            assertEquals("shared_ping", crossStyle.getJSONArray("tools").getJSONObject(0).getString("name"))

            // 跨服务器重名时返回 AMBIGUOUS_MCP_TOOL 与候选项。
            val ambiguous = JSONObject(
                executor.execute(
                    AgentModelClient.ToolCall(
                        "c1",
                        McpCatalogTools.CALL_TOOL,
                        JSONObject().put("tool", "shared_ping").toString(),
                    ),
                ).content,
            )
            assertFalse(ambiguous.getBoolean("ok"))
            assertEquals("AMBIGUOUS_MCP_TOOL", ambiguous.getString("code"))
            assertEquals(2, ambiguous.getJSONArray("candidates").length())

            // 指定 server 可唯一消歧。
            val matched = McpCatalogTools.resolveTarget(snapshot, "shared_ping", "ServerB")
            assertTrue(matched is McpCatalogTools.Resolution.Matched)
            assertEquals("ServerB", (matched as McpCatalogTools.Resolution.Matched).tool.server.name)

            // arguments 不是 JSON object 时明确报错。
            val badArgs = JSONObject(
                executor.execute(
                    AgentModelClient.ToolCall(
                        "c2",
                        McpCatalogTools.CALL_TOOL,
                        JSONObject().put("tool", "alpha_1").put("arguments", "not-object").toString(),
                    ),
                ).content,
            )
            assertEquals("INVALID_ARGUMENT", badArgs.getString("code"))
        } finally {
            executor.close()
        }
    }

    @Test
    fun snapshotFlagsTruncationAtSafetyUpperBound() {
        val hugeServer = syntheticServer("huge", "Huge", count = McpRunSnapshot.MAX_SNAPSHOT_TOOLS + 5)
        val snapshot = McpRunSnapshot.fromServers(listOf(hugeServer to null))

        assertEquals(McpRunSnapshot.MAX_SNAPSHOT_TOOLS, snapshot.tools.size)
        assertTrue(snapshot.truncated)
        assertTrue(snapshot.usesCatalogMode)
    }

    private fun syntheticServer(
        id: String,
        name: String,
        count: Int,
        url: String = "https://example.com/$id",
        nameAt: (Int) -> String = { index -> "${id}_tool_$index" },
        descriptionAt: (Int) -> String = { index -> "Description $index" },
        schemaAt: (Int) -> String = { """{"type":"object"}""" },
    ): McpServerSetting {
        val definitions = (0 until count).map { index ->
            McpToolDefinition(
                name = nameAt(index),
                description = descriptionAt(index),
                inputSchemaJson = schemaAt(index),
            )
        }
        return McpServerSetting(
            id = id,
            name = name,
            url = url,
            lastProtocolVersion = McpProtocolMode.LATEST,
            tools = definitions,
            enabledToolNames = definitions.mapTo(linkedSetOf()) { it.name },
        )
    }

    private fun modelServer(id: String, label: String, vararg tools: String) = McpServerSetting(
        id, label, "https://example.invalid/mcp",
        tools = tools.map { McpToolDefinition(it, inputSchemaJson = """{"type":"object"}""") },
        enabledToolNames = tools.toSet(),
    )

    private suspend fun storeLargeCatalog(url: String = "https://example.invalid/mcp"): List<McpServerSetting> =
        listOf("one", "two", "three", "four").map { id ->
            // Server three straddles tool 64; server four starts at tool 73.
            val active = (1..24).map { index ->
                McpToolDefinition("read_${id}_$index", inputSchemaJson = """{"type":"object"}""")
            }
            McpServerRepository.add(McpServerSetting(
                id = id,
                name = "Server $id",
                url = url,
                tools = active + McpToolDefinition("disabled_tool", inputSchemaJson = """{"type":"object"}"""),
                enabledToolNames = active.mapTo(linkedSetOf()) { it.name },
                lastProtocolVersion = McpProtocolMode.LATEST,
                toolsExpireAt = Long.MAX_VALUE,
            ), bearerToken = "")
        }

    private fun localServer(handler: (HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/mcp", handler)
            start()
        }

    private fun HttpServer.url(): String = "http://127.0.0.1:${address.port}/mcp"

    private fun HttpExchange.respondDiscovery(vararg names: String) {
        val request = JSONObject(requestBody.bufferedReader().use { it.readText() })
        val tools = JSONArray(names.map { name ->
            JSONObject().put("name", name).put("inputSchema", JSONObject().put("type", "object"))
        })
        respond(JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
            .put("result", JSONObject().put("resultType", "complete").put("ttlMs", 30_000)
                .put("tools", tools)).toString())
    }

    private fun HttpExchange.respond(body: String) {
        responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
