package io.github.mangi.eta.ui

import io.github.mangi.eta.ui.screens.models.rememberFeatureSettings
import io.github.mangi.eta.agent.model.AgentFeaturePreferences
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FilterAlt
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.ImportContacts
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Inventory
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SettingsVoice
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.SportsBar
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.SwipeUp
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.itos.coui.dialog.CouiDialogDefaults
import com.itos.coui.layout.CouiPageDefaults
import com.itos.coui.layout.Group
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text as CouiText
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.config.PowerAssistantTarget
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.app.rememberLocalAgentSetting
import io.github.mangi.eta.data.model.AppearanceUiStyle
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.data.update.AppLatestRelease
import io.github.mangi.eta.data.update.AppUpdateChecker
import io.github.mangi.eta.systemizer.GoogleAppSystemizerInstaller
import io.github.mangi.eta.systemizer.RootManager
import io.github.mangi.eta.systemizer.SystemizerInstallResult
import io.github.mangi.eta.ui.app.EnhancementSettingsHistory
import io.github.mangi.eta.ui.app.LocalUiStyle
import io.github.mangi.eta.ui.app.rememberDeviceCapabilities
import io.github.mangi.eta.ui.components.LanguagePreference
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.components.StatusWarning
import io.github.mangi.eta.ui.components.coui.CouiConfirmDialog
import io.github.mangi.eta.ui.components.coui.CouiDropdownPreference
import io.github.mangi.eta.ui.components.coui.CouiIconDivider
import io.github.mangi.eta.ui.components.coui.CouiPreference
import io.github.mangi.eta.ui.components.coui.CouiLazyScaffoldPage
import io.github.mangi.eta.ui.components.coui.CouiSettingsIcon
import io.github.mangi.eta.ui.components.coui.CouiSwitchPreference
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

private object SettingsIconColors {
    val Blue = Color(0xFF4285F4)
    val Green = StatusSuccess
    val Orange = Color(0xFFFA7B17)
    val Yellow = StatusWarning
}

@Composable
private fun SettingsGroupCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier
            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp),
    ) {
        content()
    }
}

@Composable
private fun SettingsIcon(
    icon: ImageVector,
    tint: Color,
    enabled: Boolean = true,
) {
    val glyphSize = when (icon) {
        Icons.AutoMirrored.Rounded.MenuBook -> 22.dp
        else -> 24.dp
    }
    Box(
        modifier = Modifier
            .padding(end = 8.dp)
            .size(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(glyphSize),
            tint = if (enabled) tint else MiuixTheme.colorScheme.disabledOnSecondaryVariant,
        )
    }
}

/**
 * 模块配置界面。
 *
 * 开关默认值由 [Prefs.Keys.BOOLEAN_DEFAULTS] 统一定义。Eta Runtime 自己消费的开关写入
 * App 本地配置；仅 Hook 消费的开关通过 RemotePreferences 提交到 LSPosed。
 */
@Composable
internal fun SettingsScreen(
    context: Context,
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    SettingsPageContent(context = context, onNavigate = onNavigate, onBack = onBack)
}

@Composable
private fun SettingsPageContent(
    context: Context,
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
) {
    val toolLoadingMode by rememberLocalAgentSetting(Prefs.Keys.AGENT_TOOL_LOADING_MODE) { Prefs.toolLoadingMode() }
    val toolLoadingModes = listOf(Prefs.Keys.TOOL_LOADING_MODE_SEARCH, Prefs.Keys.TOOL_LOADING_MODE_GROUP, Prefs.Keys.TOOL_LOADING_MODE_OFF)
    val toolLoadingLabels = listOf(
        stringResource(R.string.tools_loading_mode_search),
        stringResource(R.string.tools_loading_mode_group),
        stringResource(R.string.tools_loading_mode_off),
    )
    val toolLoadingIndex = toolLoadingModes.indexOf(toolLoadingMode).coerceAtLeast(0)
    val toolLoadingSummary = stringResource(when (toolLoadingMode) {
        Prefs.Keys.TOOL_LOADING_MODE_GROUP -> R.string.tools_loading_mode_group_effect
        Prefs.Keys.TOOL_LOADING_MODE_OFF -> R.string.tools_loading_mode_off_effect
        else -> R.string.tools_loading_mode_search_effect
    })
    val changeToolLoadingMode: (Int) -> Unit = { Prefs.setToolLoadingMode(toolLoadingModes[it]) }
    val coroutineScope = rememberCoroutineScope()
    val capabilities = rememberDeviceCapabilities(captureTools = false)
    val appContext = context.applicationContext
    val enhancementHistory = remember(appContext) { EnhancementSettingsHistory(appContext) }
    var hasUsedSystemizer by remember(appContext) { mutableStateOf(false) }
    var showSystemizerDialog by remember { mutableStateOf(false) }
    var installingSystemizer by remember { mutableStateOf(false) }
    var permissions by remember(appContext) { mutableStateOf<SettingsPermissions?>(null) }
    val overlayGranted = permissions?.overlayGranted
    val accessibilityGranted = permissions?.accessibilityGranted
    var protectionResult by remember(appContext) { mutableStateOf<Boolean?>(null) }
    val accessibilityProtectionEnabled = protectionResult ?: permissions?.protectionEnabled ?: false
    var accessibilityProtectionPending by remember { mutableStateOf(false) }
    val openAssistantSettings: () -> Unit = {
        val failed = runCatching {
            context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
        }.isFailure
        if (failed) {
            Toast.makeText(context, context.getString(R.string.settings_open_assistant_failed), Toast.LENGTH_SHORT).show()
        }
    }

    // 关于组：版本信息与更新检查。结果对话框在列表外渲染，状态需要页面级 owner。
    val appVersionName = BuildConfig.VERSION_NAME
    val appVersionSummary = "$appVersionName (${BuildConfig.VERSION_CODE})"
    val openUrl: (String) -> Unit = { url ->
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }
    var checkingUpdate by remember { mutableStateOf(false) }
    var availableUpdate by remember { mutableStateOf<AppLatestRelease?>(null) }
    val checkForUpdate: () -> Unit = {
        if (!checkingUpdate) {
            checkingUpdate = true
            coroutineScope.launch {
                val release = runCatching {
                    withContext(Dispatchers.IO) { AppUpdateChecker.fetchLatest() }
                }.getOrNull()
                checkingUpdate = false
                when {
                    release == null -> Toast.makeText(
                        context.applicationContext,
                        context.getString(R.string.ui_update_check_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                    AppUpdateChecker.isNewer(release.version, appVersionName) -> availableUpdate = release
                    else -> Toast.makeText(
                        context.applicationContext,
                        context.getString(R.string.ui_update_already_latest),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, appContext) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            permissions = withContext(Dispatchers.IO) { readSettingsPermissions(appContext) }
        }
    }

    // Provider / Model 选中状态展示
    val providers by remember { ProviderRepository.providersFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val selectedProviderId by remember { RuntimeConfigRepository.selectedProviderIdFlow() }
        .collectAsStateWithLifecycle(initialValue = null)
    val selectedModelId by remember { RuntimeConfigRepository.selectedModelIdFlow() }
        .collectAsStateWithLifecycle(initialValue = null)
    val selectedProvider = remember(providers, selectedProviderId) {
        providers.find { it.id == selectedProviderId }
    }
    val selectedModel = remember(selectedProvider, selectedModelId) {
        selectedProvider?.models?.find { it.id == selectedModelId }
    }
    val providerSummary = selectedProvider?.let { provider ->
        "${provider.name} / ${selectedModel?.displayName ?: stringResource(R.string.settings_model_not_selected)}"
    } ?: stringResource(R.string.settings_not_configured)

    val featureSettings = rememberFeatureSettings().value
    val compactionProvider = providers.firstOrNull { it.id == featureSettings.optString("compaction_custom_provider_id") && it.isEnabled }
    val compactionModel = compactionProvider?.models?.firstOrNull {
        it.id == featureSettings.optString("compaction_custom_model_id") && it.isEnabled && AgentFeaturePreferences.isTextModel(it)
    }
    val compactionModelSummary = if (featureSettings.optBoolean("compaction_custom") && compactionProvider != null && compactionModel != null) {
        "${compactionProvider.name} · ${compactionModel.displayName}"
    } else stringResource(R.string.compaction_model_follow_current)

    val preferenceState = rememberSettingsPreferences(enhancementHistory)
    val prefs = preferenceState?.remote
    val agentPrefs = preferenceState?.local
    val showSystemizer = hasUsedSystemizer || preferenceState?.hasUsedSystemizer == true
    val hasConnectedFramework = preferenceState?.hasConnected == true
    val powerAssistantTarget = preferenceState?.powerTarget ?: PowerAssistantTarget.OEM
    var changingPowerTarget by remember { mutableStateOf(false) }
    val powerAssistantTargets = PowerAssistantTarget.entries
    val powerAssistantItems = powerAssistantTargets.map { it.displayName(context) }
    val onPowerTargetSelect: (Int) -> Unit = { index ->
        val target = powerAssistantTargets.getOrNull(index)
        if (target != null && prefs != null && !changingPowerTarget) {
            changingPowerTarget = true
            coroutineScope.launch {
                try {
                    val saved = withContext(Dispatchers.IO) {
                        putStringSync(prefs, Prefs.Keys.POWER_KEY_ASSISTANT_TARGET, target.persistedValue).also {
                            if (it) enhancementHistory.recordCommittedTarget(target)
                        }
                    }
                    if (!saved) showSettingsWriteFailure(context)
                } finally {
                    changingPowerTarget = false
                }
            }
        }
    }
    val pendingBooleanWrites = remember { mutableSetOf<String>() }
    val onBooleanChange: (SharedPreferences?, String, Boolean) -> Unit = { targetPrefs, key, value ->
        if (targetPrefs != null && pendingBooleanWrites.add(key)) {
            coroutineScope.launch {
                try {
                    val saved = withContext(Dispatchers.IO) {
                        putBooleanSync(targetPrefs, key, value).also { committed ->
                            if (committed) {
                                enhancementHistory.recordCommittedBoolean(key, value)
                                if (key in Prefs.Keys.LOCAL_AGENT_KEYS) {
                                    Prefs.reconcileAgentPreferences(EtaApp.serviceInstance)
                                }
                            }
                        }
                    }
                    if (!saved) showSettingsWriteFailure(context)
                } finally {
                    pendingBooleanWrites.remove(key)
                }
            }
        }
    }
    val onAccessibilityProtectionToggle: (Boolean) -> Unit = { enabled ->
        if (!accessibilityProtectionPending) {
            accessibilityProtectionPending = true
            AccessibilityProtectionClient.setEnabled(
                context = context,
                enabled = enabled,
            ) { result ->
                accessibilityProtectionPending = false
                protectionResult = result.enabled
                coroutineScope.launch {
                    permissions = withContext(Dispatchers.IO) { readSettingsPermissions(appContext) }
                    protectionResult = null
                }
                val failureMessage = when (result.status) {
                    AccessibilityProtectionClient.ControlStatus.APPLIED -> null
                    AccessibilityProtectionClient.ControlStatus.UNAVAILABLE ->
                        context.getString(R.string.accessibility_protection_unavailable)
                    AccessibilityProtectionClient.ControlStatus.REJECTED ->
                        context.getString(R.string.accessibility_protection_rejected)
                }
                if (failureMessage != null) {
                    Toast.makeText(
                        context.applicationContext,
                        failureMessage,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    when (LocalUiStyle.current) {
        AppearanceUiStyle.COUI -> {
            val pageColors = CouiPageDefaults.themeColors()
            val dialogColors = CouiDialogDefaults.themeColors()
            CouiLazyScaffoldPage(
                title = stringResource(R.string.ui_set_up_7debf9),
                onBack = onBack,
            ) {
                item(key = "section_agent") {
                    Group(title = stringResource(R.string.settings_llm_providers)) {
                        CouiPreference(
                            title = stringResource(R.string.ui_model_provider_e8c7f5),
                            summary = providerSummary,
                            icon = { CouiSettingsIcon(Icons.Rounded.Cloud, SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.ModelProviders) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.compaction_model_title),
                            summary = compactionModelSummary,
                            icon = { CouiSettingsIcon(Icons.Rounded.Layers, SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.CompactionModel) },
                        )
                        CouiIconDivider()
                        SwitchPref(
                            onBooleanChange = onBooleanChange,
                            prefs = agentPrefs,
                            preferenceState = preferenceState,
                            title = stringResource(R.string.ui_deep_thinking_enabled_by_default_c032d6),
                            key = Prefs.Keys.AGENT_THINKING_ENABLED,
                            icon = Icons.Rounded.Psychology,
                            iconTint = SettingsIconColors.Blue,
                        )
                    }
                }

                item(key = "section_context_extensions") {
                    Group(title = stringResource(R.string.settings_context_extensions)) {
                        SwitchPref(
                            onBooleanChange = onBooleanChange,
                            prefs = agentPrefs,
                            preferenceState = preferenceState,
                            title = stringResource(R.string.settings_auto_compaction),
                            key = Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED,
                            icon = Icons.Rounded.Layers,
                            iconTint = SettingsIconColors.Blue,
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.conversation_title_settings_title),
                            icon = { CouiSettingsIcon(Icons.Rounded.AutoAwesome, SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.ConversationTitleSettings) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.ui_memory_b55ff5),
                            icon = {
                                CouiSettingsIcon(
                                    Icons.AutoMirrored.Rounded.MenuBook,
                                    SettingsIconColors.Orange,
                                )
                            },
                            onClick = { onNavigate(AppRoute.Memory) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.automation_title),
                            icon = { CouiSettingsIcon(Icons.Rounded.FilterAlt, SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.Tasks) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = "Subagent",
                            icon = { CouiSettingsIcon(Icons.Rounded.Hub, SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.Subagents) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.route_skills),
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.ImportContacts,
                                    SettingsIconColors.Green,
                                )
                            },
                            onClick = { onNavigate(AppRoute.Skills) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.route_mcp_servers),
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.AccountTree,
                                    SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.McpServers) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = "角色",
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.SportsBar,
                                    SettingsIconColors.Orange,
                                )
                            },
                            onClick = { onNavigate(AppRoute.Characters) },
                        )
                    }
                }

                item(key = "section_tools") {
                    Group(title = stringResource(R.string.ui_tool_a72ef1)) {
                        CouiPreference(
                            title = stringResource(R.string.settings_tools_list),
                            icon = { CouiSettingsIcon(Icons.Rounded.Dashboard, SettingsIconColors.Green) },
                            onClick = { onNavigate(AppRoute.Tools) },
                        )
                        CouiIconDivider()
                        CouiDropdownPreference(
                            title = stringResource(R.string.tools_loading_mode_title),
                            summary = toolLoadingSummary,
                            items = toolLoadingLabels,
                            selectedIndex = toolLoadingIndex,
                            enabled = toolLoadingMode != null,
                            onSelectedIndexChange = changeToolLoadingMode,
                            icon = { CouiSettingsIcon(Icons.Rounded.Layers, SettingsIconColors.Blue) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.settings_tool_recipes),
                            icon = { CouiSettingsIcon(Icons.Rounded.Extension, SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.ToolRecipes) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.web_tools_settings_title),
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.TravelExplore,
                                    SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.WebToolsSettings) },
                        )
                        CouiIconDivider()
                        SwitchPref(
                            onBooleanChange = onBooleanChange,
                            prefs = agentPrefs,
                            preferenceState = preferenceState,
                            title = stringResource(R.string.settings_virtual_display_title),
                            key = Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED,
                            icon = Icons.Rounded.Layers,
                            iconTint = SettingsIconColors.Blue,
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.ui_linux_tool_environment_314d22),
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.Inventory2,
                                    SettingsIconColors.Orange,
                                )
                            },
                            onClick = { onNavigate(AppRoute.LinuxEnvironment) },
                        )
                    }
                }

                item(key = "section_enhancements") {
                    Group {
                        CouiPreference(
                            title = stringResource(R.string.capability_enhancements),
                            icon = { CouiSettingsIcon(Icons.Rounded.Security, SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.SystemEnhance) },
                        )
                    }
                }

                item(key = "section_assistant_takeover") {
                    Group(title = stringResource(R.string.ui_system_assistant_takes_over_f46043)) {
                        CouiPreference(
                            title = stringResource(R.string.ui_eta_system_assistant_003e9b),
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.SupportAgent,
                                    SettingsIconColors.Green,
                                )
                            },
                            onClick = openAssistantSettings,
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.assistant_overlay_settings_title),
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.ChatBubble,
                                    SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.AssistantOverlaySettings) },
                        )
                        if (prefs != null || hasConnectedFramework) {
                            CouiIconDivider()
                            CouiDropdownPreference(
                                title = stringResource(R.string.ui_long_press_the_power_button_1958d0),
                                items = powerAssistantItems,
                                selectedIndex = powerAssistantTargets.indexOf(powerAssistantTarget),
                                onSelectedIndexChange = onPowerTargetSelect,
                                icon = {
                                    CouiSettingsIcon(
                                        icon = Icons.Rounded.PowerSettingsNew,
                                        tint = SettingsIconColors.Yellow,
                                        enabled = prefs != null && !changingPowerTarget,
                                    )
                                },
                                enabled = prefs != null && !changingPowerTarget,
                            )
                            CouiIconDivider()
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_automatically_set_default_assistant_f86963),
                                key = Prefs.Keys.ASSISTANT_AUTO_CONFIG,
                                icon = Icons.Rounded.Settings,
                                iconTint = SettingsIconColors.Green,
                            )
                        }
                    }
                }

                if (prefs != null || hasConnectedFramework) {
                    item(key = "section_oem_assistant_compatibility") {
                        Group(title = stringResource(R.string.ui_xiaobu_xiaoai_compatible_entrance_ae918a)) {
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_enable_vendor_assistant_custom_models_c8e465),
                                key = Prefs.Keys.AGENT_CUSTOM_MODEL,
                                icon = Icons.Rounded.Cloud,
                                iconTint = SettingsIconColors.Blue,
                            )
                            CouiIconDivider()
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_only_take_over_with_agent_prefix_d17556),
                                key = Prefs.Keys.AGENT_REQUIRE_PREFIX,
                                icon = Icons.Rounded.FilterAlt,
                                iconTint = SettingsIconColors.Blue,
                            )
                        }
                    }
                }

                if (prefs != null || hasConnectedFramework || capabilities.root.isGranted || showSystemizer) {
                    item(key = "section_gemini") {
                        Group(title = "Gemini") {
                            val hasFrameworkRows = prefs != null || hasConnectedFramework
                            if (hasFrameworkRows) {
                                SwitchPref(
                                    onBooleanChange = onBooleanChange,
                                    prefs = prefs,
                                    preferenceState = preferenceState,
                                    title = stringResource(R.string.ui_maintain_hey_google_detection_after_screen_rest_9d6877),
                                    key = Prefs.Keys.HOTWORD_SELF_HEAL,
                                    icon = Icons.Rounded.Hearing,
                                    iconTint = SettingsIconColors.Green,
                                )
                                CouiIconDivider()
                                SwitchPref(
                                    onBooleanChange = onBooleanChange,
                                    prefs = prefs,
                                    preferenceState = preferenceState,
                                    title = stringResource(R.string.ui_lock_screen_evokes_automatic_voice_input_1cde18),
                                    key = Prefs.Keys.LOCKSCREEN_VOICE_COMMAND,
                                    icon = Icons.Rounded.Lock,
                                    iconTint = SettingsIconColors.Blue,
                                )
                                CouiIconDivider()
                                SwitchPref(
                                    onBooleanChange = onBooleanChange,
                                    prefs = prefs,
                                    preferenceState = preferenceState,
                                    title = stringResource(R.string.ui_bright_screen_evokes_automatic_voice_input_4358fe),
                                    key = Prefs.Keys.SCREEN_ON_VOICE_COMMAND,
                                    icon = Icons.Rounded.SettingsVoice,
                                    iconTint = SettingsIconColors.Green,
                                )
                            }
                            if (capabilities.root.isGranted || showSystemizer) {
                                if (hasFrameworkRows) {
                                    CouiIconDivider()
                                }
                                CouiPreference(
                                    title = stringResource(R.string.ui_convert_google_apps_to_system_apps_0f6d89),
                                    summary = if (capabilities.root.isGranted) null else stringResource(R.string.capability_root_required),
                                    icon = {
                                        CouiSettingsIcon(
                                            icon = Icons.Rounded.Inventory,
                                            tint = SettingsIconColors.Orange,
                                            enabled = !installingSystemizer,
                                        )
                                    },
                                    enabled = !installingSystemizer,
                                    onClick = {
                                        if (!capabilities.root.isGranted) {
                                            onNavigate(AppRoute.SystemEnhance)
                                        } else if (!installingSystemizer) {
                                            showSystemizerDialog = true
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                if (prefs != null || hasConnectedFramework) {
                    item(key = "section_circle_to_search") {
                        Group(title = stringResource(R.string.ui_search_in_one_turn_179584)) {
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_long_press_on_the_gesture_bar_triggers_a_circle_to_s_b80117),
                                key = Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH,
                                icon = Icons.Rounded.SwipeUp,
                                iconTint = SettingsIconColors.Blue,
                            )
                            CouiIconDivider()
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_long_press_with_two_fingers_to_trigger_a_circle_sear_ab597a),
                                key = Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH,
                                icon = Icons.Rounded.TouchApp,
                                iconTint = SettingsIconColors.Blue,
                            )
                        }
                    }
                }

                item(key = "section_general") {
                    Group(title = stringResource(R.string.settings_general)) {
                        CouiPreference(
                            title = stringResource(R.string.appearance_title),
                            icon = { CouiSettingsIcon(Icons.Rounded.Palette, SettingsIconColors.Orange) },
                            onClick = { onNavigate(AppRoute.AppearanceSettings) },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.speech_settings_title),
                            icon = { CouiSettingsIcon(Icons.Rounded.Mic, SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.SpeechSettings) },
                        )
                        CouiIconDivider()
                        LanguagePreference(
                            iconTint = SettingsIconColors.Blue,
                            startAction = {
                                CouiSettingsIcon(Icons.Rounded.Language, SettingsIconColors.Blue)
                            },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.data_backup_title),
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.Description,
                                    SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.DataBackup) },
                        )
                    }
                }

                item(key = "section_permissions") {
                    Group(title = stringResource(R.string.ui_permissions_560165)) {
                        CouiPreference(
                            title = stringResource(R.string.ui_floating_window_permissions_076b77),
                            value = stringResource(
                                when (overlayGranted) {
                                    true -> R.string.status_authorized
                                    false -> R.string.status_unauthorized
                                    null -> R.string.status_processing
                                },
                            ),
                            valueColor = if (overlayGranted == false) dialogColors.destructive else pageColors.summary,
                            icon = { CouiSettingsIcon(Icons.Rounded.Layers, SettingsIconColors.Blue) },
                            onClick = {
                                if (overlayGranted == false) {
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                Uri.parse("package:${context.packageName}"),
                                            ),
                                        )
                                    }
                                }
                            },
                        )
                        CouiIconDivider()
                        val accEnabled = accessibilityGranted == true || AgentAccessibilityService.isAvailable()
                        CouiPreference(
                            title = stringResource(R.string.ui_accessibility_enhancement_tools_8fd257),
                            value = stringResource(
                                when {
                                    accEnabled -> R.string.status_enabled
                                    accessibilityGranted == null -> R.string.status_processing
                                    else -> R.string.status_disabled
                                },
                            ),
                            valueColor = if (accEnabled) pageColors.summary else pageColors.accent,
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.AccessibilityNew,
                                    SettingsIconColors.Blue,
                                )
                            },
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                }
                            },
                        )
                        if (AccessibilityProtectionClient.isSupported() && (prefs != null || hasConnectedFramework)) {
                            CouiIconDivider()
                            CouiSwitchPreference(
                                title = stringResource(R.string.ui_enforce_accessibility_55e838),
                                checked = accessibilityProtectionEnabled,
                                onCheckedChange = onAccessibilityProtectionToggle,
                                icon = {
                                    CouiSettingsIcon(
                                        icon = Icons.Rounded.VerifiedUser,
                                        tint = SettingsIconColors.Blue,
                                        enabled = prefs != null && permissions != null && !accessibilityProtectionPending,
                                    )
                                },
                                enabled = prefs != null && permissions != null && !accessibilityProtectionPending,
                            )
                        }
                    }
                }

                item(key = "section_prompt_studio") {
                    Group(title = stringResource(R.string.prompt_studio_section)) {
                        CouiPreference(
                            title = stringResource(R.string.prompt_studio_title),
                            summary = stringResource(R.string.prompt_studio_section_summary),
                            icon = { CouiSettingsIcon(Icons.Rounded.Psychology, SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.PromptStudio) },
                        )
                    }
                }

                item(key = "section_about") {
                    Group(title = stringResource(R.string.ui_about_bed172)) {
                        CouiPreference(
                            title = stringResource(R.string.ui_about_version_title),
                            summary = appVersionSummary,
                            icon = { CouiSettingsIcon(Icons.Rounded.Info, SettingsIconColors.Blue) },
                            showChevron = false,
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.ui_about_update_title),
                            summary = if (checkingUpdate) {
                                stringResource(R.string.ui_about_update_checking)
                            } else {
                                null
                            },
                            icon = {
                                CouiSettingsIcon(
                                    icon = Icons.Rounded.SystemUpdate,
                                    tint = SettingsIconColors.Green,
                                    enabled = !checkingUpdate,
                                )
                            },
                            enabled = !checkingUpdate,
                            onClick = checkForUpdate,
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.ui_about_feedback_title),
                            icon = {
                                CouiSettingsIcon(
                                    Icons.Rounded.BugReport,
                                    SettingsIconColors.Orange,
                                )
                            },
                            onClick = { openUrl("https://github.com/Mangi-11/Eta/issues") },
                        )
                        CouiIconDivider()
                        CouiPreference(
                            title = stringResource(R.string.ui_about_github_star_title),
                            summary = stringResource(R.string.ui_about_github_star_hint),
                            icon = { CouiSettingsIcon(Icons.Rounded.Code, SettingsIconColors.Blue) },
                            onClick = { openUrl("https://github.com/Mangi-11/Eta") },
                        )
                    }
                }

            }
        }

        AppearanceUiStyle.MIUIX -> {
            MiuixScaffoldPage(
                title = stringResource(R.string.ui_set_up_7debf9),
                onBack = onBack,
            ) {
                item(key = "section_agent") {
                    SmallTitle(stringResource(R.string.settings_llm_providers))
                    SettingsGroupCard {
                        ArrowPreference(
                            title = stringResource(R.string.ui_model_provider_e8c7f5),
                            summary = providerSummary,
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.Cloud,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.ModelProviders) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.compaction_model_title),
                            summary = compactionModelSummary,
                            startAction = { SettingsIcon(Icons.Rounded.Layers, tint = SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.CompactionModel) },
                        )
                        SwitchPref(
                            onBooleanChange = onBooleanChange,
                            prefs = agentPrefs,
                            preferenceState = preferenceState,
                            title = stringResource(R.string.ui_deep_thinking_enabled_by_default_c032d6),
                            key = Prefs.Keys.AGENT_THINKING_ENABLED,
                            icon = Icons.Rounded.Psychology,
                            iconTint = SettingsIconColors.Blue,
                        )
                    }
                }

                item(key = "section_context_extensions") {
                    SmallTitle(stringResource(R.string.settings_context_extensions))
                    SettingsGroupCard {
                        SwitchPref(
                            onBooleanChange = onBooleanChange,
                            prefs = agentPrefs,
                            preferenceState = preferenceState,
                            title = stringResource(R.string.settings_auto_compaction),
                            key = Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED,
                            icon = Icons.Rounded.Layers,
                            iconTint = SettingsIconColors.Blue,
                        )
                        ArrowPreference(
                            title = stringResource(R.string.conversation_title_settings_title),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.AutoAwesome,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.ConversationTitleSettings) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.ui_memory_b55ff5),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.AutoMirrored.Rounded.MenuBook,
                                    tint = SettingsIconColors.Orange,
                                )
                            },
                            onClick = { onNavigate(AppRoute.Memory) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.automation_title),
                            startAction = { SettingsIcon(Icons.Rounded.FilterAlt, tint = SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.Tasks) },
                        )
                        ArrowPreference(
                            title = "Subagent",
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.Hub,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.Subagents) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.route_skills),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.ImportContacts,
                                    tint = SettingsIconColors.Green,
                                )
                            },
                            onClick = { onNavigate(AppRoute.Skills) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.route_mcp_servers),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.AccountTree,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.McpServers) },
                        )
                        ArrowPreference(
                            title = "角色",
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.SportsBar,
                                    tint = SettingsIconColors.Orange,
                                )
                            },
                            onClick = { onNavigate(AppRoute.Characters) },
                        )
                    }
                }

                item(key = "section_tools") {
                    SmallTitle(stringResource(R.string.ui_tool_a72ef1))
                    SettingsGroupCard {
                        ArrowPreference(
                            title = stringResource(R.string.settings_tools_list),
                            startAction = { SettingsIcon(Icons.Rounded.Dashboard, tint = SettingsIconColors.Green) },
                            onClick = { onNavigate(AppRoute.Tools) },
                        )
                        OverlayDropdownPreference(
                            title = stringResource(R.string.tools_loading_mode_title),
                            summary = toolLoadingSummary,
                            items = toolLoadingLabels,
                            selectedIndex = toolLoadingIndex,
                            enabled = toolLoadingMode != null,
                            onSelectedIndexChange = changeToolLoadingMode,
                            startAction = { SettingsIcon(Icons.Rounded.Layers, tint = SettingsIconColors.Blue) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.settings_tool_recipes),
                            startAction = { SettingsIcon(Icons.Rounded.Extension, tint = SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.ToolRecipes) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.web_tools_settings_title),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.TravelExplore,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.WebToolsSettings) },
                        )
                        SwitchPref(
                            onBooleanChange = onBooleanChange,
                            prefs = agentPrefs,
                            preferenceState = preferenceState,
                            title = stringResource(R.string.settings_virtual_display_title),
                            key = Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED,
                            icon = Icons.Rounded.Layers,
                            iconTint = SettingsIconColors.Blue,
                        )
                        ArrowPreference(
                            title = stringResource(R.string.ui_linux_tool_environment_314d22),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.Inventory2,
                                    tint = SettingsIconColors.Orange,
                                )
                            },
                            onClick = { onNavigate(AppRoute.LinuxEnvironment) },
                        )
                    }
                }

                item(key = "system_enhancements") {
                    SettingsGroupCard {
                        ArrowPreference(
                            title = stringResource(R.string.capability_enhancements),
                            startAction = { SettingsIcon(Icons.Rounded.Security, tint = SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.SystemEnhance) },
                        )
                    }
                }

                item(key = "section_assistant_takeover") {
                    SmallTitle(stringResource(R.string.ui_system_assistant_takes_over_f46043))
                    SettingsGroupCard {
                        ArrowPreference(
                            title = stringResource(R.string.ui_eta_system_assistant_003e9b),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.SupportAgent,
                                    tint = SettingsIconColors.Green,
                                )
                            },
                            onClick = openAssistantSettings,
                        )
                        ArrowPreference(
                            title = stringResource(R.string.assistant_overlay_settings_title),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.ChatBubble,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.AssistantOverlaySettings) },
                        )
                        if (prefs != null || hasConnectedFramework) {
                            OverlayDropdownPreference(
                                title = stringResource(R.string.ui_long_press_the_power_button_1958d0),
                                items = powerAssistantItems,
                                selectedIndex = powerAssistantTargets.indexOf(powerAssistantTarget),
                                onSelectedIndexChange = onPowerTargetSelect,
                                startAction = {
                                    SettingsIcon(
                                        icon = Icons.Rounded.PowerSettingsNew,
                                        tint = SettingsIconColors.Yellow,
                                        enabled = prefs != null && !changingPowerTarget,
                                    )
                                },
                                enabled = prefs != null && !changingPowerTarget,
                            )
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_automatically_set_default_assistant_f86963),
                                key = Prefs.Keys.ASSISTANT_AUTO_CONFIG,
                                icon = Icons.Rounded.Settings,
                                iconTint = SettingsIconColors.Green,
                            )
                        }
                    }
                }

                if (prefs != null || hasConnectedFramework) {
                    item(key = "section_oem_assistant_compatibility") {
                        SmallTitle(stringResource(R.string.ui_xiaobu_xiaoai_compatible_entrance_ae918a))
                        SettingsGroupCard {
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_enable_vendor_assistant_custom_models_c8e465),
                                key = Prefs.Keys.AGENT_CUSTOM_MODEL,
                                icon = Icons.Rounded.Cloud,
                                iconTint = SettingsIconColors.Blue,
                            )
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_only_take_over_with_agent_prefix_d17556),
                                key = Prefs.Keys.AGENT_REQUIRE_PREFIX,
                                icon = Icons.Rounded.FilterAlt,
                                iconTint = SettingsIconColors.Blue,
                            )
                        }
                    }
                }

                if (prefs != null || hasConnectedFramework || capabilities.root.isGranted || showSystemizer) {
                    item(key = "section_gemini") {
                        SmallTitle("Gemini")
                        SettingsGroupCard {
                            if (prefs != null || hasConnectedFramework) {
                                SwitchPref(
                                    onBooleanChange = onBooleanChange,
                                    prefs = prefs,
                                    preferenceState = preferenceState,
                                    title = stringResource(R.string.ui_maintain_hey_google_detection_after_screen_rest_9d6877),
                                    key = Prefs.Keys.HOTWORD_SELF_HEAL,
                                    icon = Icons.Rounded.Hearing,
                                    iconTint = SettingsIconColors.Green,
                                )
                                SwitchPref(
                                    onBooleanChange = onBooleanChange,
                                    prefs = prefs,
                                    preferenceState = preferenceState,
                                    title = stringResource(R.string.ui_lock_screen_evokes_automatic_voice_input_1cde18),
                                    key = Prefs.Keys.LOCKSCREEN_VOICE_COMMAND,
                                    icon = Icons.Rounded.Lock,
                                    iconTint = SettingsIconColors.Blue,
                                )
                                SwitchPref(
                                    onBooleanChange = onBooleanChange,
                                    prefs = prefs,
                                    preferenceState = preferenceState,
                                    title = stringResource(R.string.ui_bright_screen_evokes_automatic_voice_input_4358fe),
                                    key = Prefs.Keys.SCREEN_ON_VOICE_COMMAND,
                                    icon = Icons.Rounded.SettingsVoice,
                                    iconTint = SettingsIconColors.Green,
                                )
                            }
                            if (capabilities.root.isGranted || showSystemizer) {
                                ArrowPreference(
                                    title = stringResource(R.string.ui_convert_google_apps_to_system_apps_0f6d89),
                                    startAction = {
                                        SettingsIcon(
                                            icon = Icons.Rounded.Inventory,
                                            tint = SettingsIconColors.Orange,
                                            enabled = !installingSystemizer,
                                        )
                                    },
                                    summary = if (capabilities.root.isGranted) null else stringResource(R.string.capability_root_required),
                                    enabled = !installingSystemizer,
                                    holdDownState = showSystemizerDialog,
                                    onClick = {
                                        if (!capabilities.root.isGranted) {
                                            onNavigate(AppRoute.SystemEnhance)
                                        } else if (!installingSystemizer) {
                                            showSystemizerDialog = true
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                if (prefs != null || hasConnectedFramework) {
                    item(key = "section_circle_to_search") {
                        SmallTitle(stringResource(R.string.ui_search_in_one_turn_179584))
                        SettingsGroupCard {
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_long_press_on_the_gesture_bar_triggers_a_circle_to_s_b80117),
                                key = Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH,
                                icon = Icons.Rounded.SwipeUp,
                                iconTint = SettingsIconColors.Blue,
                            )
                            SwitchPref(
                                onBooleanChange = onBooleanChange,
                                prefs = prefs,
                                preferenceState = preferenceState,
                                title = stringResource(R.string.ui_long_press_with_two_fingers_to_trigger_a_circle_sear_ab597a),
                                key = Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH,
                                icon = Icons.Rounded.TouchApp,
                                iconTint = SettingsIconColors.Blue,
                            )
                        }
                    }
                }

                item(key = "section_general") {
                    SmallTitle(stringResource(R.string.settings_general))
                    SettingsGroupCard {
                        ArrowPreference(
                            title = stringResource(R.string.appearance_title),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.Palette,
                                    tint = SettingsIconColors.Orange,
                                )
                            },
                            onClick = { onNavigate(AppRoute.AppearanceSettings) },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.speech_settings_title),
                            startAction = { SettingsIcon(icon = Icons.Rounded.Mic, tint = SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.SpeechSettings) },
                        )
                        LanguagePreference(
                            iconTint = SettingsIconColors.Blue,
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.Language,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.data_backup_title),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.Description,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            onClick = { onNavigate(AppRoute.DataBackup) },
                        )
                    }
                }

                item(key = "section_permissions") {
                    SmallTitle(stringResource(R.string.ui_permissions_560165))
                    SettingsGroupCard {
                        ArrowPreference(
                            title = stringResource(R.string.ui_floating_window_permissions_076b77),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.Layers,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            endActions = {
                                Text(
                                    text = stringResource(
                                        when (overlayGranted) {
                                            true -> R.string.status_authorized
                                            false -> R.string.status_unauthorized
                                            null -> R.string.status_processing
                                        },
                                    ),
                                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                                    color = if (overlayGranted == false) {
                                        MiuixTheme.colorScheme.error
                                    } else {
                                        MiuixTheme.colorScheme.onSurfaceVariantActions
                                    },
                                )
                            },
                            onClick = {
                                if (overlayGranted == false) {
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                Uri.parse("package:${context.packageName}"),
                                            ),
                                        )
                                    }
                                }
                            },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.ui_accessibility_enhancement_tools_8fd257),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.AccessibilityNew,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            endActions = {
                                val enabled = accessibilityGranted == true || AgentAccessibilityService.isAvailable()
                                Text(
                                    text = stringResource(
                                        when {
                                            enabled -> R.string.status_enabled
                                            accessibilityGranted == null -> R.string.status_processing
                                            else -> R.string.status_disabled
                                        },
                                    ),
                                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                                    color = if (enabled) {
                                        MiuixTheme.colorScheme.onSurfaceVariantActions
                                    } else {
                                        MiuixTheme.colorScheme.primary
                                    },
                                )
                            },
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                                    )
                                }
                            },
                        )
                        if (AccessibilityProtectionClient.isSupported() && (prefs != null || hasConnectedFramework)) {
                            SwitchPreference(
                                title = stringResource(R.string.ui_enforce_accessibility_55e838),
                                checked = accessibilityProtectionEnabled,
                                onCheckedChange = onAccessibilityProtectionToggle,
                                startAction = {
                                    SettingsIcon(
                                        icon = Icons.Rounded.VerifiedUser,
                                        tint = SettingsIconColors.Blue,
                                        enabled = prefs != null && permissions != null && !accessibilityProtectionPending,
                                    )
                                },
                                enabled = prefs != null && permissions != null && !accessibilityProtectionPending,
                            )
                        }
                    }
                }

                item(key = "section_prompt_studio") {
                    SmallTitle(stringResource(R.string.prompt_studio_section))
                    SettingsGroupCard {
                        ArrowPreference(
                            title = stringResource(R.string.prompt_studio_title),
                            summary = stringResource(R.string.prompt_studio_section_summary),
                            startAction = { SettingsIcon(Icons.Rounded.Psychology, tint = SettingsIconColors.Blue) },
                            onClick = { onNavigate(AppRoute.PromptStudio) },
                        )
                    }
                }

                item(key = "section_about") {
                    SmallTitle(stringResource(R.string.ui_about_bed172))
                    SettingsGroupCard {
                        BasicComponent(
                            title = stringResource(R.string.ui_about_version_title),
                            summary = appVersionSummary,
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.Info,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.ui_about_update_title),
                            summary = if (checkingUpdate) {
                                stringResource(R.string.ui_about_update_checking)
                            } else {
                                null
                            },
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.SystemUpdate,
                                    tint = SettingsIconColors.Green,
                                    enabled = !checkingUpdate,
                                )
                            },
                            enabled = !checkingUpdate,
                            onClick = checkForUpdate,
                        )
                        ArrowPreference(
                            title = stringResource(R.string.ui_about_feedback_title),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.BugReport,
                                    tint = SettingsIconColors.Orange,
                                )
                            },
                            onClick = { openUrl("https://github.com/Mangi-11/Eta/issues") },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.ui_about_github_star_title),
                            summary = stringResource(R.string.ui_about_github_star_hint),
                            startAction = {
                                SettingsIcon(
                                    icon = Icons.Rounded.Code,
                                    tint = SettingsIconColors.Blue,
                                )
                            },
                            onClick = { openUrl("https://github.com/Mangi-11/Eta") },
                        )
                    }
                }
            }
        }
    }

    SystemizerConfirmDialog(
        show = showSystemizerDialog,
        installing = installingSystemizer,
        onDismissRequest = {
            if (!installingSystemizer) {
                showSystemizerDialog = false
            }
        },
        onConfirm = {
            if (installingSystemizer) return@SystemizerConfirmDialog
            if (!capabilities.root.isGranted) {
                showSystemizerDialog = false
                onNavigate(AppRoute.SystemEnhance)
                return@SystemizerConfirmDialog
            }
            hasUsedSystemizer = true
            showSystemizerDialog = false
            installingSystemizer = true
            coroutineScope.launch {
                val result = withContext(Dispatchers.IO) {
                    enhancementHistory.recordSystemizerUse()
                    GoogleAppSystemizerInstaller(context.applicationContext).install()
                }
                installingSystemizer = false
                Toast.makeText(
                    context.applicationContext,
                    result.toToastMessage(context),
                    Toast.LENGTH_LONG,
                ).show()
            }
        },
    )

    availableUpdate?.let { update ->
        when (LocalUiStyle.current) {
            AppearanceUiStyle.COUI -> {
                CouiConfirmDialog(
                    visible = true,
                    title = stringResource(R.string.ui_update_available_title),
                    message = stringResource(R.string.ui_update_available_message, update.version, appVersionName),
                    confirmText = stringResource(R.string.ui_update_go_download),
                    onConfirm = {
                        availableUpdate = null
                        openUrl(update.url)
                    },
                    onDismissRequest = { availableUpdate = null },
                )
            }
            AppearanceUiStyle.MIUIX -> {
                WindowDialog(
                    show = true,
                    title = stringResource(R.string.ui_update_available_title),
                    summary = stringResource(R.string.ui_update_available_message, update.version, appVersionName),
                    onDismissRequest = { availableUpdate = null },
                ) {
                    MiuixDialogActions(
                        confirmText = stringResource(R.string.ui_update_go_download),
                        onCancel = { availableUpdate = null },
                        onConfirm = {
                            availableUpdate = null
                            openUrl(update.url)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SystemizerConfirmDialog(
    show: Boolean,
    installing: Boolean,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
) {
    val confirmText = if (installing) {
        stringResource(R.string.status_processing)
    } else {
        stringResource(R.string.action_confirm)
    }
    when (LocalUiStyle.current) {
        AppearanceUiStyle.COUI -> {
            CouiConfirmDialog(
                visible = show,
                title = stringResource(R.string.ui_convert_google_apps_to_system_apps_0f6d89),
                message = stringResource(R.string.ui_system_applications_have_voice_wake_up_permissions_f_0190f2),
                confirmText = confirmText,
                confirmEnabled = !installing,
                cancelEnabled = !installing,
                onConfirm = onConfirm,
                onDismissRequest = onDismissRequest,
            )
        }
        AppearanceUiStyle.MIUIX -> {
            WindowDialog(
                show = show,
                title = stringResource(R.string.ui_convert_google_apps_to_system_apps_0f6d89),
                summary = stringResource(R.string.ui_system_applications_have_voice_wake_up_permissions_f_0190f2),
                onDismissRequest = onDismissRequest,
            ) {
                MiuixDialogActions(
                    confirmText = confirmText,
                    cancelEnabled = !installing,
                    confirmEnabled = !installing,
                    onCancel = onDismissRequest,
                    onConfirm = onConfirm,
                )
            }
        }
    }
}

@Composable
private fun SwitchPref(
    prefs: SharedPreferences?,
    preferenceState: SettingsPreferences?,
    onBooleanChange: (SharedPreferences?, String, Boolean) -> Unit,
    title: String,
    summary: String? = null,
    key: String,
    icon: ImageVector,
    iconTint: Color,
) {
    val stored = preferenceState?.booleans?.get(key)
    val enabled = prefs != null && stored != null
    val checked = stored ?: Prefs.Keys.BOOLEAN_DEFAULTS.getValue(key)
    val onToggle: (Boolean) -> Unit = { value -> onBooleanChange(prefs, key, value) }

    when (LocalUiStyle.current) {
        AppearanceUiStyle.COUI -> {
            CouiSwitchPreference(
                title = title,
                summary = summary,
                checked = checked,
                onCheckedChange = onToggle,
                icon = { CouiSettingsIcon(icon = icon, tint = iconTint, enabled = enabled) },
                enabled = enabled,
            )
        }
        AppearanceUiStyle.MIUIX -> {
            SwitchPreference(
                title = title,
                summary = summary,
                checked = checked,
                onCheckedChange = onToggle,
                startAction = {
                    SettingsIcon(icon = icon, enabled = enabled, tint = iconTint)
                },
                enabled = enabled,
            )
        }
    }
}

private fun putBooleanSync(
    prefs: SharedPreferences,
    key: String,
    value: Boolean,
): Boolean =
    runCatching { prefs.edit().putBoolean(key, value).commit() }.getOrDefault(false)

private fun putStringSync(
    prefs: SharedPreferences,
    key: String,
    value: String,
): Boolean =
    runCatching { prefs.edit().putString(key, value).commit() }.getOrDefault(false)

private fun PowerAssistantTarget.displayName(context: Context): String =
    when (this) {
        PowerAssistantTarget.OEM -> context.getString(R.string.power_assistant_system_default)
        PowerAssistantTarget.GEMINI -> "Gemini"
        PowerAssistantTarget.ETA -> "Eta"
    }

internal fun isAgentAccessibilityEnabled(context: Context): Boolean {
    val expected = ComponentName(
        context,
        AgentAccessibilityService::class.java,
    ).flattenToString()
    val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ).orEmpty()
    return enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
}

private fun SystemizerInstallResult.toToastMessage(context: Context): String =
    when (this) {
        SystemizerInstallResult.AlreadySystemized -> context.getString(R.string.systemizer_already_system)
        SystemizerInstallResult.GoogleAppMissing -> context.getString(R.string.systemizer_google_missing)
        SystemizerInstallResult.UnsupportedRootManager -> context.getString(R.string.systemizer_root_manager_missing)
        SystemizerInstallResult.KernelSuMetamoduleMissing -> context.getString(R.string.systemizer_metamodule_missing)
        is SystemizerInstallResult.RootPermissionUnavailable -> when (rootManager) {
            RootManager.KERNEL_SU -> context.getString(R.string.systemizer_grant_kernelsu)
            RootManager.MAGISK -> context.getString(R.string.systemizer_grant_magisk)
            RootManager.UNSUPPORTED -> context.getString(R.string.systemizer_root_denied)
        }
        is SystemizerInstallResult.InstalledRebootRequired -> context.getString(R.string.systemizer_installed)
        is SystemizerInstallResult.Failed -> commandOutput
            .lineSequence()
            .map { it.trim() }
            .lastOrNull { it.isNotEmpty() }
            ?.let { "$message：$it" }
            ?: message
    }
