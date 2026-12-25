package io.github.mangi.eta.ui.state

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.catalog.AgentOpenVikingToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentRecipeToolCatalog
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Document
import top.yukonga.miuix.kmp.icon.symbol.GlobalVpn
import top.yukonga.miuix.kmp.icon.symbol.Maintenance
import top.yukonga.miuix.kmp.icon.symbol.MoreConnections
import top.yukonga.miuix.kmp.icon.symbol.Search
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolGroupCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolGroups
import io.github.mangi.eta.agent.overlay.toolActivityDisplayName
import io.github.mangi.eta.agent.overlay.toolDisplayName
import io.github.mangi.eta.agent.overlay.toolDisplayNameResource
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolNaming
import io.github.mangi.eta.agent.tool.RootRequirement
import io.github.mangi.eta.data.model.ToolRecipeConstants
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.components.iconForTool
import io.github.mangi.eta.ui.model.projectToolGroups
import io.github.mangi.eta.ui.model.toolCardRequirement
import io.github.mangi.eta.ui.screens.mcp.collapseDescriptionPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ToolCatalogUiTest {
    @Test
    fun openVikingToolsAppearInMemoryCardsAndBasicToolGroup() {
        val names = AgentOpenVikingToolCatalog.names
        val memoryCards = buildToolsState(RuntimeEnvironment.getApplication()).groups.first { it.id == "memory" }.tools.map { it.id }
        assertTrue(memoryCards.containsAll(names))
        assertTrue(AgentToolGroups.BASIC_GROUP.toolNames.containsAll(names))
        names.forEach { name ->
            assertEquals(RootRequirement.NONE, toolCardRequirement(name).rootRequirement)
            assertNotEquals(MiuixIcons.Symbol.Maintenance, iconForTool(name))
            assertTrue(toolDisplayNameResource(name) != null)
        }
    }

    @Test
    fun everyRuntimeToolAndDisplayedCardHasASpecificIcon() {
        val tools = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            skillGitHubDiscovery = true,
            skillGitHubInstall = true,
            memoryTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
        )
        val runtimeNames = (0 until tools.length()).map {
            tools.getJSONObject(it).getJSONObject("function").getString("name")
        }
        val context = RuntimeEnvironment.getApplication()
        val cardIds = buildToolsState(context).groups
            .flatMap { it.tools }.map { it.id }
        assertEquals(1, cardIds.count { it == "app_functions" })
        assertTrue("app_functions" in runtimeNames)
        assertEquals(R.string.tool_app_functions, toolDisplayNameResource("app_functions"))
        assertTrue(cardIds.containsAll(AgentRecipeToolCatalog.names))
        val progressiveAndRecipeTools =
            AgentToolGroupCatalog.discoveryNames + AgentToolGroupCatalog.CALL + AgentRecipeToolCatalog.names
        val recipeName = "fixture_tool"
        val recipeToolName = ToolRecipeConstants.TOOL_PREFIX + recipeName
        (runtimeNames + cardIds + progressiveAndRecipeTools + recipeToolName).distinct().forEach { name ->
            assertNotEquals(name, MiuixIcons.Symbol.Maintenance, iconForTool(name))
        }
        progressiveAndRecipeTools.forEach { name ->
            assertTrue(name, toolDisplayNameResource(name) != null)
        }
        assertEquals(recipeName, toolDisplayName(context.resources, recipeToolName))
    }

    @Test
    fun hostedSearchNamesAndDynamicMcpNamesUseTheirToolIcons() {
        assertEquals(MiuixIcons.Symbol.Search, iconForTool("网页搜索"))
        assertEquals(iconForTool("网页搜索"), iconForTool("web_search"))
        assertEquals(MiuixIcons.Symbol.GlobalVpn, iconForTool("browser_use"))
        assertEquals(MiuixIcons.Symbol.Document, iconForTool("fetch_url"))
        assertEquals(MiuixIcons.Symbol.MoreConnections, iconForTool("mcp_server_search_012345"))
        assertEquals(MiuixIcons.Symbol.MoreConnections, iconForTool("mcp__server_one__search"))
        assertEquals(MiuixIcons.Symbol.MoreConnections, iconForTool("mcp:server_one"))
        assertEquals(MiuixIcons.Symbol.Maintenance, iconForTool("unknown_tool"))
    }

    @Test
    fun dynamicToolLabelsAreReadableInTheCatalogOverlayAndActivity() {
        val resources = RuntimeEnvironment.getApplication().resources
        val canonical = "mcp__server_one__findUserByName_abcdef"
        val legacy = "mcp_556067a3_findUserByName_693f5160"
        assertEquals("server one · findUserByName", toolDisplayName(resources, canonical))
        assertEquals("MCP · findUserByName", toolDisplayName(resources, legacy))
        assertEquals("server_one", toolDisplayName(resources, "mcp:server_one"))
        assertEquals("家庭", toolDisplayName(resources, "recipe:家庭"))
        assertEquals("server one · findUserByName", AgentToolNaming.face(canonical).label)
        for (name in listOf(canonical, legacy, "mt_workspace_open_0659234f")) {
            assertEquals(AgentToolNaming.CATEGORY_MCP, AgentToolNaming.face(name).category)
        }
        assertEquals("MCP · findUserByName", toolActivityDisplayName(resources, legacy, "准备执行"))
        assertEquals("group", toolActivityDisplayName(resources, AgentToolGroupCatalog.USE_GROUP, "recipe:group__a70a77c7"))
    }

    @Test
    fun publicWebCardsHaveNamesAndStayInTheWebGroup() {
        val web = buildToolsState(RuntimeEnvironment.getApplication()).groups.first { it.id == "web" }
        assertTrue(web.tools.map { it.id }.containsAll(listOf("web_search", "fetch_url", "browser_use")))
        assertEquals(R.string.tool_web_search, toolDisplayNameResource("web_search"))
        assertEquals(R.string.tool_fetch_url, toolDisplayNameResource("fetch_url"))
    }

    @Test
    fun openVikingToolsHaveMemoryCardsAndLocalizedOverlayNames() {
        val names = io.github.mangi.eta.agent.model.catalog.AgentOpenVikingToolCatalog.names
        val tools = buildToolsState(RuntimeEnvironment.getApplication()).groups
            .single { it.id == "memory" }.tools
        assertTrue(tools.map { it.id }.containsAll(names))
        for (name in names) {
            assertTrue(toolDisplayNameResource(name) != null)
            assertEquals(RootRequirement.NONE, toolCardRequirement(name).rootRequirement)
        }
    }

    @Test
    fun terminalToolsExposeSeparateLifecyclesInTheSameGroup() {
        val terminal = buildToolsState(RuntimeEnvironment.getApplication()).groups.first { it.id == "terminal" }
        assertTrue(terminal.tools.map { it.id }.containsAll(listOf("terminal", "terminal_job", "terminal_daemon")))
        assertEquals(R.string.tool_terminal_job, toolDisplayNameResource("terminal_job"))
        assertEquals(R.string.tool_terminal_daemon, toolDisplayNameResource("terminal_daemon"))
        assertEquals(R.string.tool_subagent, toolDisplayNameResource("subagent"))
        assertEquals(R.string.tool_subagent_profile, toolDisplayNameResource("subagent_profile"))
    }

    @Test
    fun personalQueriesAndNativeOperationsHaveSeparateGroups() {
        val group = buildToolsState(RuntimeEnvironment.getApplication()).groups.first { it.id == "personal_data" }
        assertEquals(
            listOf("personal_search", "personal_activity", "read_credentials", "read_personal_item", "summarize_bills"),
            group.tools.map { it.id },
        )
        assertTrue(group.tools.none { it.id == "personal_context" || it.id == "create_note" })
        val operations = buildToolsState(RuntimeEnvironment.getApplication()).groups.first { it.id == "device_direct" }
        assertEquals(
            listOf("device_info", "device_control", "calendar", "alarm", "note"),
            operations.tools.map { it.id },
        )
        assertEquals(RootRequirement.REQUIRED, toolCardRequirement("read_credentials").rootRequirement)
        assertEquals(RootRequirement.REQUIRED, toolCardRequirement("note").rootRequirement)
        assertTrue(toolCardRequirement("note").colorOs)
        assertEquals(RootRequirement.REQUIRED, toolCardRequirement("search_bills").rootRequirement)
        assertTrue(toolCardRequirement("search_bills").colorOs)
    }

    @Test
    fun everyDisplayedCardHasExplicitMetadataAndKeepsItsOriginalOrder() {
        val groups = buildToolsState(RuntimeEnvironment.getApplication()).groups
        val allCards = groups.flatMap { it.tools }
        allCards.forEach { toolCardRequirement(it.id) }
        assertEquals(allCards.size, allCards.map { it.id }.distinct().size)
        assertEquals(groups, projectToolGroups(groups, true, false, false))
        assertEquals(groups, projectToolGroups(groups, false, true, true))

        val ordinaryCards = projectToolGroups(groups, false, false, false).flatMap { it.tools }
        assertTrue(ordinaryCards.isNotEmpty())
        assertEquals(allCards.filter { card ->
            val requirement = toolCardRequirement(card.id)
            requirement.rootRequirement != RootRequirement.REQUIRED && !requirement.colorOs
        }, ordinaryCards)
    }

    @Test
    fun disabledToolsAreOmittedFromModelCatalogAndPersistInPrefs() {
        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        Prefs.setToolsEnabled(listOf("read_sms_code", "tap_area"), false)
        assertFalse(Prefs.isToolEnabled("read_sms_code"))
        assertFalse(Prefs.isToolEnabled("tap"))
        assertFalse(Prefs.isToolEnabled("tap_area"))
        assertTrue(Prefs.isToolEnabled("list_alarms"))

        val tools = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true, lsposedAvailable = true),
            disabledTools = Prefs.disabledTools(),
        )
        val names = (0 until tools.length()).map {
            tools.getJSONObject(it).getJSONObject("function").getString("name")
        }.toSet()
        assertFalse("read_credentials" in names)
        assertFalse("read_sms_code" in names)
        assertFalse("tap" in names)
        assertFalse("tap_area" in names)
        assertTrue("alarm" in names)
        assertTrue("tap_element" in names)

        Prefs.setToolsEnabled(listOf("read_credentials", "tap_area"), true)
        assertTrue(Prefs.isToolEnabled("read_credentials"))
        assertTrue(Prefs.isToolEnabled("read_sms_code"))
        assertTrue(Prefs.isToolEnabled("tap"))
    }

    @Test
    fun mcpDescriptionPreviewCollapsesHeadingsAndBulletLines() {
        val raw = """
            # Search Tool
            - First capability
            * Second capability
        """.trimIndent()
        assertEquals(
            "Search Tool · First capability · Second capability",
            collapseDescriptionPreview(raw),
        )
    }
}
