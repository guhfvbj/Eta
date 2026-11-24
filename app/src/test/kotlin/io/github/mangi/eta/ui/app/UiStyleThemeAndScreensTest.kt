package io.github.mangi.eta.ui.app

import android.os.Looper
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.agent.overlay.AgentOverlayPhase
import io.github.mangi.eta.agent.overlay.AgentOverlayState
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.agent.overlay.AgentResultCard
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.OpenVikingSettings
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.model.AppearanceUiStyle
import io.github.mangi.eta.ui.AppearanceSettingsScreen
import io.github.mangi.eta.ui.components.coui.CouiSwitchPreference
import io.github.mangi.eta.ui.SettingsScreen
import io.github.mangi.eta.ui.model.AgentMemoryUiState
import io.github.mangi.eta.ui.model.AgentSkillsUiState
import io.github.mangi.eta.ui.model.AgentToolsUiState
import io.github.mangi.eta.ui.model.PermissionHealthItemUi
import io.github.mangi.eta.ui.model.PermissionHealthUiState
import io.github.mangi.eta.ui.model.PermissionStatusUi
import io.github.mangi.eta.ui.model.SkillItemUi
import io.github.mangi.eta.ui.model.ToolGroupUi
import io.github.mangi.eta.ui.model.ToolItemUi
import io.github.mangi.eta.ui.pages.providers.CommunityCatalogScreen
import io.github.mangi.eta.ui.pages.providers.ModelProviderDetailScreen
import io.github.mangi.eta.ui.pages.providers.ModelProviderListScreen
import io.github.mangi.eta.ui.screens.backup.DataBackupScreen
import io.github.mangi.eta.ui.screens.browser.AgentBrowserScreen
import io.github.mangi.eta.ui.screens.characters.CharacterLibraryScreen
import io.github.mangi.eta.ui.screens.characters.CharacterMemoryScreen
import io.github.mangi.eta.ui.screens.characters.CharacterPersonaScreen
import io.github.mangi.eta.ui.screens.enhance.SystemEnhanceScreen
import io.github.mangi.eta.ui.screens.mcp.McpServersScreen
import io.github.mangi.eta.ui.screens.models.CompactionModelSettingsScreen
import io.github.mangi.eta.ui.screens.memory.AgentMemoryScreen
import io.github.mangi.eta.ui.screens.memory.OpenVikingSettingsPage
import io.github.mangi.eta.ui.screens.memory.OpenVikingSettingsStore
import io.github.mangi.eta.ui.screens.permissions.PermissionHealthScreen
import io.github.mangi.eta.ui.screens.settings.AssistantOverlaySettingsScreen
import io.github.mangi.eta.ui.screens.settings.ConversationTitleSettingsScreen
import io.github.mangi.eta.ui.screens.skills.AgentSkillsScreen
import io.github.mangi.eta.ui.screens.subagent.SubagentSettingsScreen
import io.github.mangi.eta.ui.screens.terminal.LinuxEnvironmentScreen
import io.github.mangi.eta.ui.screens.terminal.LinuxFilesScreen
import io.github.mangi.eta.ui.screens.terminal.SharedFoldersScreen
import io.github.mangi.eta.ui.screens.terminal.WorkspaceScreen
import io.github.mangi.eta.ui.screens.tools.AgentToolsScreen
import io.github.mangi.eta.ui.screens.tools.WebToolsSettingsScreen
import io.github.mangi.eta.ui.voice.SpeechOssScreen
import io.github.mangi.eta.ui.voice.SpeechRecognitionScreen
import io.github.mangi.eta.ui.voice.SpeechSettingsScreen
import io.github.mangi.eta.ui.voice.SpeechSynthesisScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = EtaApp::class, sdk = [36])
@LooperMode(LooperMode.Mode.PAUSED)
class UiStyleThemeAndScreensTest {

    @Test
    fun switchingUiStylePreservesStateAndSynchronizesPageAndDialogScaleWith100PercentBaseline() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val looper = shadowOf(Looper.getMainLooper())
        val baseDensity = activity.resources.configuration.densityDpi.toFloat() / DisplayMetrics.DENSITY_DEFAULT

        var appearance by mutableStateOf(
            AppearanceSettings(
                uiStyle = AppearanceUiStyle.COUI,
                interfaceScale = 1.0f,
            ),
        )
        var observedStyle by mutableStateOf<AppearanceUiStyle?>(null)
        var pageDensity by mutableStateOf(0f)
        var dialogDensity by mutableStateOf(0f)
        var mountCount = 0
        var latestDraft = ""

        try {
            activity.setContent {
                AgentAppTheme(
                    appearance = appearance,
                    applyInterfaceScale = true,
                ) {
                    var draftText by rememberSaveable { mutableStateOf("initial-draft") }
                    var counter by remember { mutableIntStateOf(1) }
                    LaunchedEffect(Unit) {
                        mountCount += 1
                        draftText = "edited-draft-$counter"
                    }
                    latestDraft = draftText
                    observedStyle = LocalUiStyle.current
                    pageDensity = LocalDensity.current.density
                    Box(Modifier.size(100.dp))
                    Dialog(onDismissRequest = {}) {
                        dialogDensity = LocalDensity.current.density
                        Box(Modifier.size(40.dp))
                    }
                }
            }
            looper.idle()
            measureAndLayoutActivity(activity)
            looper.idle()

            assertEquals(AppearanceUiStyle.COUI, observedStyle)
            assertEquals(1, mountCount)
            assertEquals("edited-draft-1", latestDraft)
            assertEquals(baseDensity, pageDensity, 0.001f)
            assertEquals(baseDensity, dialogDensity, 0.001f)

            // 切换到 90% 缩放并切换 UI 样式到 Miuix：草稿与组合树状态保持不丢失，页面与独立窗口缩放一致
            appearance = appearance.copy(
                uiStyle = AppearanceUiStyle.MIUIX,
                interfaceScale = 0.9f,
            )
            looper.idle()
            measureAndLayoutActivity(activity)
            looper.idle()

            assertEquals(AppearanceUiStyle.MIUIX, observedStyle)
            assertEquals(1, mountCount)
            assertEquals("edited-draft-1", latestDraft)
            assertEquals(baseDensity * 0.9f, pageDensity, 0.001f)
            assertEquals(baseDensity * 0.9f, activity.resources.displayMetrics.density, 0.001f)

            // 再切回 COUI：状态依然保持不变
            appearance = appearance.copy(uiStyle = AppearanceUiStyle.COUI)
            looper.idle()
            measureAndLayoutActivity(activity)
            looper.idle()

            assertEquals(AppearanceUiStyle.COUI, observedStyle)
            assertEquals(1, mountCount)
            assertEquals("edited-draft-1", latestDraft)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun primaryAndSecondaryScreensComposeAndInteractAcrossCouiAndMiuix() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val looper = shadowOf(Looper.getMainLooper())

        var uiStyle by mutableStateOf(AppearanceUiStyle.COUI)
        var screenIndex by mutableIntStateOf(0)
        var backPressedCount = 0

        val toolsState = AgentToolsUiState(
            groups = listOf(
                ToolGroupUi(
                    id = "device",
                    title = "设备控制",
                    tools = listOf(
                        ToolItemUi(id = "terminal", title = "终端", summary = "执行命令"),
                    ),
                ),
            ),
        )
        val skillsState = AgentSkillsUiState(
            isLoading = false,
            skills = listOf(
                SkillItemUi(
                    id = "demo-skill",
                    name = "Demo Skill",
                    description = "测试技能描述",
                    source = "builtin",
                    installed = true,
                    enabled = true,
                    capabilities = emptyList(),
                ),
            ),
        )
        val permissionsState = PermissionHealthUiState(
            items = listOf(
                PermissionHealthItemUi(
                    id = "overlay",
                    title = "悬浮窗权限",
                    summary = "用于显示运行胶囊",
                    status = PermissionStatusUi.Available,
                    primaryActionLabel = "已授权",
                ),
            ),
        )
        val memoryState = AgentMemoryUiState(
            isLoading = false,
            enabled = true,
            savedContent = "# Memory",
            draft = "# Memory",
        )
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val characterStore = CharacterLibraryStore(activity, storeScope)
        val catalogStore = CommunityCatalogStore(activity, storeScope)
        val browserSession = BrowserSessionRegistry.get("test-session")

        try {
            activity.setContent {
                AgentAppTheme(
                    appearance = AppearanceSettings(uiStyle = uiStyle),
                    applyInterfaceScale = true,
                ) {
                    when (screenIndex) {
                        0 -> AppearanceSettingsScreen(onBack = { backPressedCount++ })
                        1 -> SettingsScreen(context = activity, onNavigate = {}, onBack = { backPressedCount++ })
                        2 -> ModelProviderListScreen(onNavigate = {}, onBack = { backPressedCount++ })
                        3 -> ModelProviderDetailScreen(
                            newType = io.github.mangi.eta.ui.navigation.NewProviderType.OpenAiCompatible,
                            onBack = { backPressedCount++ },
                        )
                        4 -> AgentToolsScreen(state = toolsState, onAction = {})
                        5 -> WebToolsSettingsScreen(onBack = { backPressedCount++ })
                        6 -> AgentSkillsScreen(state = skillsState, onAction = {})
                        7 -> SubagentSettingsScreen(onBack = { backPressedCount++ })
                        8 -> McpServersScreen(onNavigate = {}, onBack = { backPressedCount++ })
                        9 -> PermissionHealthScreen(state = permissionsState, onAction = {})
                        10 -> SystemEnhanceScreen(onAction = {})
                        11 -> DataBackupScreen(
                            context = activity,
                            onBack = { backPressedCount++ },
                            onExport = { error("unused") },
                            onImport = { error("unused") },
                        )
                        12 -> AgentMemoryScreen(state = memoryState, onAction = {})
                        13 -> SpeechSettingsScreen(onBack = { backPressedCount++ }, onNavigate = {})
                        14 -> SpeechRecognitionScreen(onBack = { backPressedCount++ }, onOpenOss = {})
                        15 -> SpeechSynthesisScreen(onBack = { backPressedCount++ })
                        16 -> SpeechOssScreen(onBack = { backPressedCount++ })
                        17 -> CommunityCatalogScreen(store = catalogStore, onNavigate = {}, onBack = { backPressedCount++ })
                        18 -> CharacterLibraryScreen(store = characterStore, onNavigate = {}, onBack = { backPressedCount++ })
                        19 -> CharacterPersonaScreen(store = characterStore, onBack = { backPressedCount++ })
                        20 -> CharacterMemoryScreen(id = "char-1", store = characterStore, onBack = { backPressedCount++ })
                        21 -> LinuxEnvironmentScreen(context = activity, onNavigate = {}, onBack = { backPressedCount++ })
                        22 -> LinuxFilesScreen(context = activity, distribution = "alpine", onBack = { backPressedCount++ })
                        23 -> SharedFoldersScreen(context = activity, onBack = { backPressedCount++ })
                        24 -> WorkspaceScreen(onBack = { backPressedCount++ })
                        25 -> AgentBrowserScreen(session = browserSession, onBack = { backPressedCount++ })
                        26 -> AgentResultCard(
                            state = AgentOverlayState(
                                phase = AgentOverlayPhase.FINISHED,
                                status = AgentOverlayStatus.ResultReady,
                                detailText = "Task completed",
                            ),
                            onClose = {},
                            onOpenEta = {},
                        )
                        27 -> AgentAppRoot()
                        28 -> ConversationTitleSettingsScreen(onBack = { backPressedCount++ })
                        29 -> AssistantOverlaySettingsScreen(onBack = { backPressedCount++ })
                        30 -> CompactionModelSettingsScreen(onBack = { backPressedCount++ })
                    }
                }
            }

            for (index in 0..30) {
                screenIndex = index
                for (style in listOf(AppearanceUiStyle.COUI, AppearanceUiStyle.MIUIX)) {
                    uiStyle = style
                    looper.idle()
                    measureAndLayoutActivity(activity)
                    looper.idle()
                    val nodes = collectSemanticsNodes(activity.window.decorView)
                    assertTrue(
                        "Expected non-empty semantics tree for screenIndex=$index, style=$style",
                        nodes.isNotEmpty(),
                    )
                }
            }

            // 验证 AppearanceSettingsScreen 在 COUI 模式下的返回按钮语义点击可触发 onBack
            screenIndex = 0
            uiStyle = AppearanceUiStyle.COUI
            looper.idle()
            measureAndLayoutActivity(activity)
            looper.idle()
            val backButtons = collectSemanticsNodes(activity.window.decorView).filter { node ->
                node.config.contains(SemanticsActions.OnClick) &&
                    node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.isNotBlank() } == true
            }
            assertTrue(backButtons.isNotEmpty())
            val clicked = backButtons.first().config[SemanticsActions.OnClick].action?.invoke()
            assertEquals(true, clicked)
            assertEquals(1, backPressedCount)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun openVikingShowsLoadingThenLaysOutSavedEnabledFormAcrossStyles() {
        val original = runBlocking { SettingsDataStore.openVikingSettings() }
        runBlocking { SettingsDataStore.setOpenVikingSettings(OpenVikingSettings(enabled = true)) }
        try {
            for (style in AppearanceUiStyle.entries) {
                val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
                val activity = controller.get()
                val looper = shadowOf(Looper.getMainLooper())
                val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
                val store = OpenVikingSettingsStore(activity, scope)
                val composition = FrameDrivenComposition(activity)
                try {
                    composition.setContent {
                        AgentAppTheme(appearance = AppearanceSettings(uiStyle = style), applyInterfaceScale = false) {
                            OpenVikingSettingsPage(store, onBack = {})
                        }
                    }
                    looper.idle()
                    measureAndLayoutActivity(activity)
                    looper.idle()
                    assertTrue(nodesWithText(activity, R.string.openviking_loading).isNotEmpty())
                    assertFalse(collectSemanticsNodes(activity.window.decorView).any {
                        it.config.contains(SemanticsProperties.ToggleableState)
                    })

                    store.start()
                    val deadline = System.nanoTime() + 5_000_000_000L
                    while (!store.state.loaded && System.nanoTime() < deadline) {
                        looper.idle()
                        if (!store.state.loaded) Thread.sleep(5)
                    }
                    assertTrue("OpenViking settings failed to load for $style", store.state.loaded)
                    assertTrue("Saved settings should be enabled for $style", store.state.settings.enabled)
                    composition.advanceUntil("OpenViking $style") {
                        nodesWithText(activity, R.string.openviking_enabled).isNotEmpty()
                    }
                    val toggles = collectSemanticsNodes(activity.window.decorView)
                        .mapNotNull { it.config.getOrNull(SemanticsProperties.ToggleableState) }
                    assertTrue("Saved OpenViking switch should be on for $style, found $toggles", ToggleableState.On in toggles)
                    val notice = nodesWithText(activity, R.string.openviking_capability_notice).firstOrNull()
                    assertTrue("Enabled form missing on the first content frame for $style", notice != null)
                    val noticeBounds = checkNotNull(notice).boundsInRoot
                    assertTrue("Enabled form should be visible on its first layout for $style", noticeBounds.height > 0f)
                    assertTrue(nodesWithText(activity, R.string.openviking_loading).isEmpty())
                    assertTrue(nodesWithText(activity, R.string.openviking_deadline).isEmpty())

                    composition.advanceFrames(30)
                    assertEquals(noticeBounds, nodesWithText(activity, R.string.openviking_capability_notice).first().boundsInRoot)
                } finally {
                    composition.close()
                    store.close()
                    scope.cancel()
                    controller.pause().stop().destroy()
                }
            }
        } finally {
            runBlocking { SettingsDataStore.setOpenVikingSettings(original) }
        }
    }

    @Test
    fun rejectedCouiSwitchKeepsItsLastAcceptedValue() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val looper = shadowOf(Looper.getMainLooper())
        val composition = FrameDrivenComposition(activity)
        val requests = mutableListOf<Boolean>()
        var accepted by mutableStateOf(false)
        try {
            composition.setContent {
                AgentAppTheme(appearance = AppearanceSettings(uiStyle = AppearanceUiStyle.COUI), applyInterfaceScale = false) {
                    CouiSwitchPreference(title = "Controlled switch", checked = accepted, onCheckedChange = { requests += it })
                }
            }
            looper.idle()
            measureAndLayoutActivity(activity)
            looper.idle()

            fun row() = collectSemanticsNodes(activity.window.decorView).first {
                it.config.contains(SemanticsActions.OnClick) && it.config.contains(SemanticsProperties.ToggleableState)
            }

            row().config[SemanticsActions.OnClick].action?.invoke()
            composition.advanceFrames(4)
            assertEquals(listOf(true), requests)
            assertEquals(ToggleableState.Off, row().config[SemanticsProperties.ToggleableState])

            accepted = true
            composition.advanceUntil { row().config[SemanticsProperties.ToggleableState] == ToggleableState.On }
            assertEquals(ToggleableState.On, row().config[SemanticsProperties.ToggleableState])
        } finally {
            composition.close()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun settingsDoesNotComposeOffscreenGroupsInEitherStyle() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val looper = shadowOf(Looper.getMainLooper())
        var style by mutableStateOf(AppearanceUiStyle.COUI)
        try {
            activity.setContent {
                AgentAppTheme(appearance = AppearanceSettings(uiStyle = style), applyInterfaceScale = false) {
                    SettingsScreen(context = activity, onNavigate = {}, onBack = {})
                }
            }
            for (activeStyle in AppearanceUiStyle.entries) {
                style = activeStyle
                looper.idleFor(Duration.ofMillis(32))
                measureAndLayoutActivity(activity, height = 600)
                looper.idle()
                val nodes = collectSemanticsNodes(activity.window.decorView)
                assertTrue(nodes.any { it.config.contains(SemanticsActions.ScrollToIndex) })
                assertTrue(nodesWithText(activity, R.string.ui_about_github_star_title).isEmpty())
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private inner class FrameDrivenComposition(private val activity: ComponentActivity) {
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        private val recomposer = Recomposer(scope.coroutineContext)
        private val looper = shadowOf(Looper.getMainLooper())
        private val composeView = ComposeView(activity)
        private var frameTime = 0L

        fun setContent(content: @Composable () -> Unit) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
            activity.setContentView(composeView.apply {
                setParentCompositionContext(recomposer)
                setContent(content)
            })
        }

        fun advanceUntil(description: String = "Compose content", ready: () -> Boolean) {
            repeat(10) {
                advanceFrames(1)
                if (ready()) return
            }
            val nodes = collectSemanticsNodes(activity.window.decorView)
            val labels = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            assertTrue("Expected $description within ten frames, found $labels", ready())
        }

        fun advanceFrames(count: Int) {
            repeat(count) {
                Snapshot.sendApplyNotifications()
                looper.idle()
                frameTime += 16_666_667L
                clock.sendFrame(frameTime)
                looper.idle()
                measureAndLayoutActivity(activity)
                // Match the Compose test rule's layout pass when Robolectric skips a window traversal.
                val owner = composeView.getChildAt(0)
                owner.javaClass.getMethod("measureAndLayoutForTest").invoke(owner)
            }
        }

        fun close() {
            recomposer.cancel()
            scope.cancel()
        }
    }

    private fun nodesWithText(activity: ComponentActivity, resource: Int): List<SemanticsNode> {
        val expected = activity.getString(resource)
        return collectSemanticsNodes(activity.window.decorView).filter {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == expected } == true
        }
    }

    private fun measureAndLayoutActivity(activity: ComponentActivity, height: Int = 2400) {
        val decor = activity.window.decorView
        val widthSpec = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        decor.measure(widthSpec, heightSpec)
        decor.layout(0, 0, 1080, height)
    }

    private fun collectSemanticsNodes(root: View): List<SemanticsNode> {
        val result = mutableListOf<SemanticsNode>()
        fun visitView(view: View) {
            if (view is AbstractComposeView) {
                val child = view.getChildAt(0)
                if (child != null) {
                    runCatching {
                        val ownerField = child.javaClass.getMethod("getSemanticsOwner")
                        val semanticsOwner = ownerField.invoke(child)
                        val unmergedRoot = semanticsOwner.javaClass
                            .getMethod("getUnmergedRootSemanticsNode")
                            .invoke(semanticsOwner) as SemanticsNode
                        fun collect(node: SemanticsNode) {
                            result.add(node)
                            node.children.forEach(::collect)
                        }
                        collect(unmergedRoot)
                    }
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    visitView(view.getChildAt(i))
                }
            }
        }
        visitView(root)
        return result
    }
}
