package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.remote.RemoteToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentConversationToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentMindToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentOpenVikingToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolDirectory
import io.github.mangi.eta.agent.model.catalog.AgentToolGroupCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolGroups
import io.github.mangi.eta.agent.model.catalog.AgentToolSearchCatalog
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.imagegen.ImageGenToolCatalog
import io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog
import io.github.mangi.eta.agent.mcp.McpCatalogTools
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpRunTool
import io.github.mangi.eta.agent.prompt.AgentRequestSnapshot
import io.github.mangi.eta.agent.prompt.PromptCustomization
import io.github.mangi.eta.agent.prompt.PromptIntegrityGuard
import io.github.mangi.eta.agent.roleplay.CharacterMemoryTools
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.RecipeRunSnapshot
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ToolRecipe
import io.github.mangi.eta.data.model.ToolRecipeConstants
import io.github.mangi.eta.data.model.ToolRecipeStep
import io.github.mangi.eta.data.repository.AgentToolRecipeRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class AgentToolGroupsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun everyEtaSchemaHasExactlyOneGroup() {
        val additional = JSONArray().also {
            AgentSubagentToolCatalog.appendSchemas(it)
            it.put(AgentConversationToolCatalog.schema())
            ScheduledTaskToolCatalog.appendManageTool(it)
            ScheduledTaskToolCatalog.appendSelfRunTools(it)
            ImageGenToolCatalog.appendTo(it)
            CharacterMemoryTools.appendSchemas(it)
            RemoteToolCatalog.append(it, RemoteToolCatalog.names)
        }
        val schemas = AgentToolDirectory.build(
            terminalTools = true, browserTools = true, deviceDirectTools = true,
            deviceSensitiveReadTools = true, deviceSensitiveActionTools = true, skillGitHubDiscovery = true,
            skillGitHubInstall = true, memoryTools = true, memoryWritable = true, localWebSearch = true,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
            openVikingTools = AgentOpenVikingToolCatalog.names, additionalTools = additional, disabledTools = emptySet(),
        )
        val members = AgentToolGroups.groups.flatMap { it.toolNames }
        val names = AgentToolDirectory.schemas(schemas).keys
        assertEquals("Ungrouped schemas", emptySet<String>(), names - members.toSet())
        assertEquals("Orphan group entries", emptySet<String>(), members.toSet() - names)
        assertEquals("Duplicate group membership", members.size, members.toSet().size)
        assertTrue(AgentToolGroups.BASIC_GROUP.toolNames.containsAll(AgentOpenVikingToolCatalog.names))
        assertTrue(AgentMindToolCatalog.READ in AgentToolGroups.BASIC_GROUP.toolNames)
        assertTrue(AgentToolGroups.EXTENSIONS_GROUP.toolNames.containsAll(AgentMindToolCatalog.writeNames))
    }

    @Test
    fun loadingMcpSearchAppendsDocsAndKeepsPrefixStable() {
        val fixture = tool()
        val snapshot = McpRunSnapshot(listOf(fixture))
        val legacy = "mcp_f17c3e00_lookup_e30d8e7b"
        val requests = mutableListOf<ProviderRequest>()
        val executed = mutableListOf<String>()
        val result = AgentModelClient.complete(
            config, "Use the integration", AgentModelClient.ToolExecutor { call ->
                executed += call.name
                AgentModelClient.ToolResult("""{"ok":true}""")
            },
            mcpProjection = snapshot, toolLoadingMode = Prefs.Keys.TOOL_LOADING_MODE_SEARCH,
            provider = provider { request ->
                requests += request
                val names = AgentToolDirectory.schemas(request.tools).keys
                assertFalse(fixture.modelName in names || legacy in names)
                assertTrue(AgentToolSearchCatalog.SEARCH in names)
                when (requests.size) {
                    1 -> response(AgentToolGroupCatalog.CALL, """{"name":"$legacy","arguments":{"query":"hello"}}""")
                    2 -> {
                        assertTrue(request.messages.toString().contains("TOOL_NOT_AVAILABLE"))
                        response(AgentToolSearchCatalog.SEARCH, """{"query":"select:${fixture.modelName}"}""")
                    }
                    3 -> {
                        val receipt = receipt(request)
                        assertEquals("mcp:fixture", receipt.getJSONArray("matches").getJSONObject(0).getString("group"))
                        assertEquals(fixture.modelName, receipt.getJSONArray("tool_docs").getJSONObject(0).getString("name"))
                        response(AgentToolGroupCatalog.CALL, """{"name":"$legacy","arguments":{"query":"hello"}}""")
                    }
                    4 -> response(AgentToolGroupCatalog.USE_GROUP, """{"group":"mcp:${fixture.server.id}"}""")
                    else -> {
                        val receipt = receipt(request)
                        assertEquals("mcp:fixture", receipt.getString("group"))
                        response()
                    }
                }
            },
        )
        assertEquals("done", result.content)
        assertEquals(listOf(fixture.modelName), executed)
        assertEquals(1, requests.map { it.tools.toString() }.distinct().size)
        assertEquals(1, requests.map { systemMessages(it).toString() }.distinct().size)
        assertTrue(systemMessages(requests.first()).toString().contains("mcp:fixture"))
    }

    @Test
    fun groupModeOmitsSearchAndOffOrMcpOptOutMountsServerNatively() {
        val fixture = tool()
        val snapshot = McpRunSnapshot(listOf(fixture))
        for ((mode, defer, native) in listOf(
            Triple("group", true, false), Triple("group", false, true), Triple("off", true, true),
        )) {
            AgentModelClient.complete(
                config, "hello", AgentModelClient.ToolExecutor { error("Unexpected call") },
                mcpProjection = snapshot, mcpDeferred = defer, toolLoadingMode = mode,
                provider = provider { request ->
                    val names = AgentToolDirectory.schemas(request.tools).keys
                    assertFalse(AgentToolSearchCatalog.SEARCH in names)
                    assertEquals(native, fixture.modelName in names)
                    assertEquals(mode == "group", AgentToolGroupCatalog.USE_GROUP in names)
                    assertEquals(!native, systemMessages(request).toString().contains("mcp:fixture"))
                    response()
                },
            )
        }
    }

    @Test
    fun largeMcpCatalogUsesServerGroupsOnlyWhenBothSettingsAllowDeferral() {
        val definitions = (0..McpRunSnapshot.DIRECT_TOOL_LIMIT).map {
            McpToolDefinition("lookup_$it", inputSchemaJson = """{"type":"object"}""")
        }
        val server = tool().server.copy(
            tools = definitions,
            enabledToolNames = definitions.mapTo(linkedSetOf()) { it.name },
        )
        val snapshot = McpRunSnapshot.fromServers(listOf(server to null))
        assertTrue(snapshot.usesCatalogMode)
        for ((mode, defer, grouped) in listOf(
            Triple("group", true, true), Triple("search", true, true),
            Triple("group", false, false), Triple("search", false, false), Triple("off", true, false),
        )) {
            AgentModelClient.complete(
                config, "hello", AgentModelClient.ToolExecutor { error("Unexpected call") },
                mcpProjection = snapshot, mcpDeferred = defer, toolLoadingMode = mode,
                provider = provider { request ->
                    val names = AgentToolDirectory.schemas(request.tools).keys
                    assertEquals(!grouped, McpCatalogTools.SEARCH_TOOL in names)
                    assertEquals(!grouped, McpCatalogTools.CALL_TOOL in names)
                    assertTrue(snapshot.tools.none { it.modelName in names })
                    assertEquals(grouped, systemMessages(request).toString().contains("mcp:fixture"))
                    response()
                },
            )
        }
    }

    @Test
    fun firstTurnPrefetchPromotesOnlyAllowedBuiltInGroups() {
        AgentModelClient.complete(
            config.copy(terminalTools = true), "Read a file in the terminal",
            AgentModelClient.ToolExecutor { error("Unexpected call") },
            toolLoadingMode = "search", provider = provider { request ->
                val names = AgentToolDirectory.schemas(request.tools).keys
                assertTrue("read_file" in names)
                assertTrue(systemMessages(request).toString().contains("<terminal_and_files>"))
                assertTrue(systemMessages(request).toString().contains("read_file 每次最多 51200 字节"))
                assertFalse("tap" in names)
                assertTrue(AgentToolGroups.predictFromText("shell and browser") { it == "web" } == setOf("web"))
                response()
            },
        )
    }

    @Test
    fun newFileAndCodeKeywordsPrefetchTerminalWithoutMatchingUnrelatedWords() {
        val keywords = listOf(
            "读取", "读文件", "日志", "配置", "路径", "源码", "仓库", "查看文件",
            "git", "python", "node", "json", "yaml", "xml", "log", "config", "path", "file",
            "read", "repo", "code", "diff",
        )
        for (keyword in keywords) {
            assertEquals(keyword, setOf("terminal"), AgentToolGroups.predictFromText(keyword) { true })
        }
        for (prompt in listOf("hello", "Use the integration", "already in the profile catalog", "spread")) {
            assertTrue(prompt, AgentToolGroups.predictFromText(prompt) { true }.isEmpty())
        }
        assertEquals(setOf("device_state"), AgentToolGroups.predictFromText("logcat") { true })
        assertTrue(AgentToolGroups.predictFromText("查看源码路径") { it == "web" }.isEmpty())
    }

    @Test
    fun deferredGroupsDeliverFullManualsAndTerminalUsageReflectsRefreshedRoot() {
        var rootAvailable = false
        var round = 0
        val local = config.copy(
            terminalTools = true, browserTools = true,
            hostedWebSearchEnabled = true, openAiEndpointMode = OpenAiEndpointMode.RESPONSES,
        )
        val result = AgentModelClient.complete(
            local, "hello",
            AgentModelClient.ToolExecutor { call ->
                assertEquals("terminal", call.name)
                assertEquals("check_root", JSONObject(call.argumentsJson).getString("action"))
                rootAvailable = true
                AgentModelClient.ToolResult("""{"ok":true}""")
            },
            capabilitiesProvider = { AgentToolCapabilities(rootAvailable = rootAvailable) },
            executionContext = TerminalExecutionContext(TerminalEnvironment.DEBIAN, null, "/eta/discovery fixture"),
            promptCustomization = PromptCustomization(),
            toolLoadingMode = Prefs.Keys.TOOL_LOADING_MODE_SEARCH,
            provider = provider { request ->
                val system = systemMessages(request).toString()
                assertTrue(system.contains("网页搜索使用当前 Provider 托管的 web_search"))
                for (manual in listOf("observe_screen", "read_file", "/eta/discovery fixture", "fetch_url")) {
                    assertFalse(manual, system.contains(manual))
                }
                val native = AgentToolDirectory.schemas(request.tools).keys
                assertTrue(native.intersect(setOf("observe_screen", "read_file", "terminal", "fetch_url")).isEmpty())
                assertEquals(setOf("gui_screen", "terminal", "terminal_env", "web"), request.omittedSystemSegments)
                val snapshot = AgentRequestSnapshot.encode(request, 1L)
                assertTrue(PromptIntegrityGuard.missingPromptAnchors(snapshot, PromptCustomization()).isEmpty())
                assertTrue(PromptIntegrityGuard.missingPromptAnchors(
                    snapshot.also { it.remove("omitted_system_segments") }, PromptCustomization(),
                ).isNotEmpty())
                when (++round) {
                    1 -> response(AgentToolGroupCatalog.USE_GROUP, """{"group":"terminal"}""")
                    2 -> {
                        val usage = receipt(request).getString("usage")
                        assertTrue(usage.contains("Root 授权未确认"))
                        assertTrue(usage.contains("identity=user"))
                        assertTrue(usage.contains("/eta/discovery fixture"))
                        assertTrue(usage.contains("read_file 每次最多 51200 字节"))
                        response(AgentToolGroupCatalog.CALL, """{"name":"terminal","arguments":{"action":"check_root"}}""")
                    }
                    3 -> response(AgentToolSearchCatalog.SEARCH, """{"query":"select:observe_screen,fetch_url,read_file"}""")
                    else -> {
                        val usage = receipt(request).getJSONObject("usage")
                        assertTrue(usage.getString("terminal").contains("Root 授权已确认"))
                        assertTrue(usage.getString("terminal").contains("默认以 Root 执行"))
                        assertTrue(usage.getString("screen").contains("禁止把新截图与旧节点混用"))
                        val web = usage.getString("web")
                        assertTrue(web.contains("静态页优先 fetch_url"))
                        for (term in listOf("snapshot", "set_viewport_mode", "document_id", "offset_chars", "next_offset_chars")) {
                            assertTrue(term, web.contains(term))
                        }
                        assertFalse(usage.getString("web").contains("使用本地 web_search"))
                        response()
                    }
                }
            },
        )
        assertEquals("done", result.content)
        assertEquals(4, round)
    }

    @Test
    fun discoveryUsesGlobalOverridesWhenCustomizationIsEnabled() {
        for (enabled in listOf(true, false)) {
            val manuals = mapOf(
                "gui_screen" to "Edited screen instructions", "terminal" to "Edited terminal instructions",
                "terminal_env" to " ", "web" to "",
            )
            var round = 0
            AgentModelClient.complete(
                config.copy(terminalTools = true, browserTools = true), "hello",
                AgentModelClient.ToolExecutor { error("Discovery must stay local") },
                executionContext = TerminalExecutionContext(TerminalEnvironment.DEBIAN, null, "/eta/discovery fixture"),
                promptCustomization = PromptCustomization(enabled, manuals),
                openVikingEnabled = true, openVikingToolNames = AgentOpenVikingToolCatalog.reads,
                toolLoadingMode = Prefs.Keys.TOOL_LOADING_MODE_SEARCH,
                provider = provider { request ->
                    val system = systemMessages(request).toString()
                    for (edit in manuals.values.filter(String::isNotBlank)) assertFalse(edit, system.contains(edit))
                    when (++round) {
                        1 -> response(AgentToolGroupCatalog.USE_GROUP, """{"group":"terminal"}""")
                        2 -> {
                            val usage = receipt(request).getString("usage")
                            if (enabled) assertEquals("Edited terminal instructions", usage)
                            else assertTrue(usage.contains("/eta/discovery fixture"))
                            response(AgentToolSearchCatalog.SEARCH, """{"query":"select:observe_screen,fetch_url"}""")
                        }
                        else -> {
                            val usage = receipt(request).getJSONObject("usage")
                            if (enabled) {
                                assertEquals("Edited screen instructions", usage.getString("screen"))
                                assertFalse(usage.has("web"))
                            } else {
                                assertTrue(usage.getString("screen").contains("observe_screen"))
                                assertTrue(usage.getString("web").contains("fetch_url"))
                            }
                            response()
                        }
                    }
                },
            )
            assertEquals(3, round)
        }
    }

    @Test
    fun scheduledRunToolsAndImageGenerationRemainDirect() {
        val additional = JSONArray().also {
            ScheduledTaskToolCatalog.appendSelfRunTools(it)
            ImageGenToolCatalog.appendTo(it)
        }
        AgentModelClient.complete(
            config, "hello", AgentModelClient.ToolExecutor { error("Unexpected call") },
            toolLoadingMode = "search", additionalTools = additional, toolFilter = { it },
            provider = provider { request ->
                val names = AgentToolDirectory.schemas(request.tools).keys
                assertTrue(names.containsAll(ScheduledTaskToolCatalog.selfRunNames + ImageGenToolCatalog.names))
                response()
            },
        )
        assertEquals("extensions", AgentToolGroups.groupOfTool(ImageGenToolCatalog.TOOL_NAME))
        assertEquals("extensions", AgentToolGroups.groupOfTool(ScheduledTaskToolCatalog.TOOL_MANAGE))
    }

    @Test
    fun markerRoundTripsAndOnlyDurableSummariesRestoreMarkers() {
        val fixture = tool()
        val groups = McpRunSnapshot(listOf(fixture)).deferredGroups()
        val marker = AgentToolGroups.openedGroupsMarker(setOf("web", groups.single().id))!!
        assertEquals(setOf("web", "mcp:fixture"), AgentToolGroups.openedGroupsFromMarkers(listOf("Summary\n$marker")))
        assertTrue(AgentToolGroups.openedGroupsFromHistory(listOf(
            AgentModelClient.ConversationMessage("user", marker),
        ), groups).isEmpty())
        assertEquals(setOf("web", "mcp:fixture"), AgentToolGroups.openedGroupsFromHistory(listOf(
            AgentModelClient.ConversationMessage("assistant", "Summary\n$marker", contextSummary = true),
        ), groups))
    }

    @Test
    fun legacyMcpReceiptsAndBothMarkerFormatsRestoreCanonicalGroup() {
        val fixture = tool()
        val groups = McpRunSnapshot(listOf(fixture)).deferredGroups()
        val legacy = "mcp:${fixture.server.id}"
        val marker = AgentToolGroups.openedGroupsMarker(setOf(legacy))!!
        val oldMarker = """<!-- eta:opened_mcp_groups:["$legacy"] -->"""
        for (content in listOf(marker, oldMarker)) {
            val summary = AgentModelClient.ConversationMessage("assistant", content, contextSummary = true)
            assertEquals(setOf("mcp:fixture"), AgentToolGroups.openedGroupsFromHistory(listOf(summary), groups))
        }
        val history = listOf(
            AgentModelClient.ConversationMessage("assistant", toolCallsJson = """[{"id":"opened","function":{"name":"tools_use_group","arguments":"{}"}}]"""),
            AgentModelClient.ConversationMessage("tool", """{"ok":true,"group":"$legacy"}""", toolCallId = "opened"),
        )
        assertEquals(setOf("mcp:fixture"), AgentToolGroups.openedGroupsFromHistory(history, groups))
    }

    @Test
    fun legacyMcpToolCallsRestoreTheirGroupFromHistory() {
        val groups = McpRunSnapshot(listOf(tool())).deferredGroups()
        val legacy = "mcp_f17c3e00_lookup_e30d8e7b"
        val direct = JSONObject().put("name", legacy).put("arguments", "{}")
        val forwarded = JSONObject().put("name", AgentToolGroupCatalog.CALL)
            .put("arguments", JSONObject().put("name", legacy).toString())
        for (function in listOf(direct, forwarded)) {
            val history = listOf(AgentModelClient.ConversationMessage("assistant", toolCallsJson = JSONArray()
                .put(JSONObject().put("id", "old").put("type", "function").put("function", function)).toString()))
            assertEquals(setOf("mcp:fixture"), AgentToolGroups.openedGroupsFromHistory(history, groups))
        }
    }

    @Test
    fun recipesFollowGlobalLoadingModeAndShareTheIndexWithMcp() {
        val store = AgentToolRecipeRepository(temporary.newFolder())
        val recipe = recipe("fixture", "Home Lab")
        assertTrue(store.save(recipe) is AgentToolRecipeRepository.SaveResult.Ok)
        val snapshot = RecipeRunSnapshot.load(store, rootAvailable = false)
        for (mode in listOf("off", "search", "group")) {
            val executed = mutableListOf<String>()
            var round = 0
            AgentModelClient.complete(
                config, "hello", AgentModelClient.ToolExecutor {
                    executed += it.name
                    AgentModelClient.ToolResult("""{"ok":true}""")
                },
                toolLoadingMode = mode, recipesEnabled = true, recipeProjectionProvider = { snapshot },
                mcpProjection = McpRunSnapshot(listOf(tool())),
                provider = provider { request ->
                    val native = mode == "off"
                    val names = AgentToolDirectory.schemas(request.tools).keys
                    assertEquals(native, recipe.modelToolName in names)
                    assertEquals(!native, systemMessages(request).toString().contains("recipe:home_lab"))
                    assertEquals(!native, systemMessages(request).toString().contains("mcp:fixture"))
                    assertEquals(mode == "search", AgentToolSearchCatalog.SEARCH in names)
                    when (++round) {
                        1 -> when (mode) {
                            "off" -> response(recipe.modelToolName)
                            "search" -> response(AgentToolSearchCatalog.SEARCH, """{"query":"recipe_fix"}""")
                            else -> response(AgentToolGroupCatalog.USE_GROUP, """{"group":"recipe:home_lab"}""")
                        }
                        2 -> if (native) response() else response(AgentToolGroupCatalog.CALL, """{"name":"recipe_fixture"}""")
                        else -> response()
                    }
                },
            )
            assertEquals(listOf(recipe.modelToolName), executed)
        }
    }

    @Test
    fun toolFilterLimitsRecipeDiscoveryAndWrappedCallsToPermittedMembers() {
        val store = AgentToolRecipeRepository(temporary.newFolder())
        val keep = recipe("allowed_tool", "Fixtures")
        val remove = recipe("filtered_tool", keep.group)
        store.restoreBackup(listOf(keep, remove))
        val dispatched = mutableListOf<String>()
        var round = 0
        AgentModelClient.complete(
            config, "Use the saved tool", AgentModelClient.ToolExecutor {
                dispatched += it.name
                AgentModelClient.ToolResult("""{"ok":true}""")
            },
            recipesEnabled = true,
            recipeProjectionProvider = { RecipeRunSnapshot.load(store, it.rootAvailable) },
            toolLoadingMode = "group",
            toolFilter = { full ->
                val schema = AgentToolDirectory.schemas(full).getValue(keep.modelToolName)
                JSONArray().put(schema)
            },
            provider = provider { request ->
                val index = systemMessages(request).toString()
                assertTrue(index.contains(keep.name))
                assertFalse(index.contains(remove.name))
                when (++round) {
                    1 -> response(AgentToolGroupCatalog.USE_GROUP, """{"group":"recipe:fixtures"}""")
                    2 -> response(AgentToolGroupCatalog.CALL, """{"name":"${remove.modelToolName}"}""")
                    3 -> {
                        assertTrue(request.messages.toString().contains("TOOL_NOT_AVAILABLE"))
                        response(AgentToolGroupCatalog.CALL, """{"name":"${keep.modelToolName}"}""")
                    }
                    else -> response()
                }
            },
        )
        assertEquals(listOf(keep.modelToolName), dispatched)
    }

    @Test
    fun recipeSnapshotFiltersRootAndDisabledToolsAndKeepsStableIds() {
        val store = AgentToolRecipeRepository(temporary.newFolder())
        val root = recipe("root_fixture", "Home-Lab").copy(steps = listOf(ToolRecipeStep.RootShell("id")))
        val composed = recipe("root_composed", "Home Lab").copy(steps = listOf(ToolRecipeStep.Compose(root.name)))
        val recipes = listOf(
            root, composed, recipe("fixture", "Home Lab"), recipe("other_fixture", "家庭"),
            recipe("default_fixture"), recipe("switched_off", "Hidden"),
            recipe("disabled_fixture", "Disabled").copy(enabled = false),
        )
        recipes.forEach { assertTrue(store.save(it) is AgentToolRecipeRepository.SaveResult.Ok) }
        fun snapshot(rootAvailable: Boolean) = RecipeRunSnapshot.load(store, rootAvailable) { it != "recipe_switched_off" }
        val visible = snapshot(false).deferredGroups()
        assertEquals(setOf("recipe_fixture", "recipe_other_fixture", "recipe_default_fixture"),
            visible.flatMap { it.toolNames }.toSet())
        val withRoot = snapshot(true).deferredGroups()
        assertTrue(visible.all { group -> withRoot.any { it.id == group.id } })
        assertEquals("recipe:default", visible.single { "recipe_default_fixture" in it.toolNames }.id)
        assertEquals(withRoot.size, withRoot.map { it.id }.toSet().size)
        assertEquals(RecipeRunSnapshot.groupIds(recipes.map { it.group }),
            RecipeRunSnapshot.groupIds(recipes.reversed().map { it.group }))
        val family = visible.single { "recipe_other_fixture" in it.toolNames }
        assertEquals("recipe:家庭", family.id)
        val legacy = "recipe:group__a70a77c7"
        assertTrue(legacy in family.aliases)
        assertEquals(family, AgentToolGroups.resolveGroup(legacy, visible))
        val marker = AgentToolGroups.openedGroupsMarker(setOf(legacy))!!
        val summary = AgentModelClient.ConversationMessage("assistant", marker, contextSummary = true)
        assertEquals(setOf(family.id), AgentToolGroups.openedGroupsFromHistory(listOf(summary), visible))
    }

    @Test
    fun recipeGroupIdsKeepAsciiAndUnicodeSlugsWithDeterministicCollisions() {
        val groups = listOf("", "Home Lab", "Fixtures", "web", "超星座位", "透明抓包", "家庭 清单", "家庭-清单", "!!!")
        val ids = RecipeRunSnapshot.groupIds(groups)
        assertEquals(ids, RecipeRunSnapshot.groupIds(groups.reversed()))
        assertEquals(mapOf(
            "" to "recipe:default", "Home Lab" to "recipe:home_lab", "Fixtures" to "recipe:fixtures", "web" to "recipe:web",
            "超星座位" to "recipe:超星座位", "透明抓包" to "recipe:透明抓包", "家庭 清单" to "recipe:家庭_清单__8892167d",
            "家庭-清单" to "recipe:家庭_清单__be027ca2", "!!!" to "recipe:group__e84c538e",
        ), ids)
        val long = "家庭".repeat(20)
        assertEquals("recipe:" + "家庭".repeat(12), RecipeRunSnapshot.groupIds(listOf(long)).getValue(long))
        assertEquals("recipe:home_lab__b1d69fcd",
            RecipeRunSnapshot.groupIds(listOf("Home-Lab", "Home Lab")).getValue("Home Lab"))
    }

    @Test
    fun snapshotCapsVisibleRecipesAfterApplyingToolToggles() {
        val store = AgentToolRecipeRepository(temporary.newFolder())
        val names = (1..30).map { "fixture_" + it.toString().padStart(2, '0') }
        store.restoreBackup(names.map { recipe(it, "Fixtures") })
        val snapshot = RecipeRunSnapshot.load(store, rootAvailable = false) { it != "recipe_fixture_01" }
        val group = snapshot.deferredGroups().single()
        assertEquals(ToolRecipeConstants.MAX_VISIBLE_RECIPES, group.toolNames.size)
        assertEquals(names.drop(1).take(24).map { "recipe_$it" }, group.toolNames.toList())
        assertTrue(group.summary.contains("fixture_07"))
        assertFalse(group.summary.contains("fixture_08"))
    }

    @Test
    fun recipeGroupMarkersRestoreAliasesWithoutShadowingBuiltinGroups() {
        val store = AgentToolRecipeRepository(temporary.newFolder())
        store.save(recipe("fixture", "web"))
        val groups = RecipeRunSnapshot.load(store, false).deferredGroups()
        val marker = AgentToolGroups.openedGroupsMarker(setOf("web", groups.single().id))!!
        val summary = AgentModelClient.ConversationMessage("assistant", marker, contextSummary = true)
        assertEquals(setOf("web", "recipe:web"), AgentToolGroups.openedGroupsFromHistory(listOf(summary), groups))
        assertEquals("recipe:web", AgentToolGroups.groupOfTool("recipe_fixture", groups))
    }

    private fun recipe(name: String, group: String = "") = ToolRecipe(
        name, "Fixture", JSONObject().put("type", "object").put("properties", JSONObject()),
        listOf(ToolRecipeStep.Literal("fixture")), group = group,
    )

    private fun systemMessages(request: ProviderRequest) =
        request.messages.filterIsInstance<AgentMessage.System>().map { it.content }

    private fun receipt(request: ProviderRequest) =
        JSONObject((request.messages.last() as AgentMessage.ToolResult).content)

    private val config = AgentModelClient.ModelConfig(
        baseUrl = "https://example.invalid/v1", apiKey = "fixture", model = "fixture",
        systemPrompt = "fixed", browserTools = false, terminalTools = false, contextWindow = 128_000,
    )
    private fun tool() = McpRunTool(
        "mcp__fixture__lookup",
        McpServerSetting("f17c3e00-0000-4000-8000-000000000001", "Fixture", "https://example.invalid/mcp"),
        McpToolDefinition("lookup", inputSchemaJson = """{"type":"object","required":["query"]}"""),
        null,
    )

    private fun response(name: String? = null, arguments: String = "{}"): ProviderResponse =
        ProviderResponse(
            if (name == null) {
                AgentMessage.assistant(content = "done")
            } else {
                AgentMessage.assistant(
                    toolCalls = listOf(AgentModelClient.ToolCall(java.util.UUID.randomUUID().toString(), name, arguments)),
                )
            },
        )

    private fun provider(block: (ProviderRequest) -> ProviderResponse) = object : AgentProviderClient {
        override val id = "progressive-tools-test"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit) = block(request)
    }
}
