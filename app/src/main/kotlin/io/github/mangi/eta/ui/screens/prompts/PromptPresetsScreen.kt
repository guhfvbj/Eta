package io.github.mangi.eta.ui.screens.prompts

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.prompt.PromptCustomization
import io.github.mangi.eta.agent.prompt.PromptCustomizationStore
import io.github.mangi.eta.agent.prompt.PromptPreset
import io.github.mangi.eta.agent.prompt.PromptPresetCodec
import io.github.mangi.eta.agent.prompt.PromptPresetRepository
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaActionPreference
import io.github.mangi.eta.ui.components.EtaActionTone
import io.github.mangi.eta.ui.components.EtaExpandPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceColors
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaScaffoldPage as MiuixScaffoldPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 预设页：内置预设一键套用、导入 zip/JSON 包、导出当前或某一份预设、一键恢复系统默认。
 *
 * 导入不做"半份套用"：解析失败直接报错；成功则应用并留档，随时可删。
 */
@Composable
internal fun PromptPresetsScreen(
    onBack: () -> Unit,
    onEditPreset: (String?, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val updates by PromptPresetRepository.updates.collectAsState()
    val profile = rememberSavedPromptCustomization()
    val imported = rememberPromptPageData(updates) { PromptPresetRepository.imported() }
    val builtins = remember(context.applicationContext) { PromptPresetRepository.builtins(context) }
    var expanded by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var pendingExport by remember { mutableStateOf<PromptPreset?>(null) }
    val scope = rememberCoroutineScope()
    val writes = remember { Mutex() }

    fun persist(edit: (PromptCustomization) -> PromptCustomization, message: (PromptCustomization) -> String) {
        scope.launch {
            writes.withLock {
                val next = withContext(Dispatchers.IO) {
                    edit(PromptCustomizationStore.load()).takeIf { PromptCustomizationStore.save(it) }
                }
                toast(context, next?.let(message) ?: resources.getString(R.string.prompt_studio_save_failed))
            }
        }
    }

    fun applyPreset(preset: PromptPreset) {
        persist(
            edit = { PromptPresetRepository.applyPreset(it, preset) },
            message = { resources.getString(R.string.prompt_preset_applied, preset.name, it.version) },
        )
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val preset = pendingExport
        pendingExport = null
        if (uri == null || preset == null) return@rememberLauncherForActivityResult
        scope.launch {
            when (val result = withContext(Dispatchers.IO) { PromptPresetCodec.write(context, uri, preset) }) {
                is PromptPresetCodec.Result.Ok -> toast(context, resources.getString(R.string.prompt_preset_exported))
                is PromptPresetCodec.Result.Failure -> toast(context, result.reason)
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            when (val result = withContext(Dispatchers.IO) { PromptPresetCodec.read(context, uri) }) {
                is PromptPresetCodec.Result.Ok -> {
                    val preset = result.value
                    writes.withLock {
                        val next = withContext(Dispatchers.IO) { PromptPresetRepository.importAndApply(preset) }
                        if (next != null) {
                            toast(context, resources.getString(R.string.prompt_preset_applied, preset.name, next.version))
                        } else {
                            toast(context, resources.getString(R.string.prompt_studio_save_failed))
                        }
                    }
                }
                is PromptPresetCodec.Result.Failure -> toast(context, result.reason)
            }
        }
    }

    fun export(preset: PromptPreset) {
        pendingExport = preset
        exportLauncher.launch(exportFileName(preset.name))
    }

    MiuixScaffoldPage(
        title = stringResource(R.string.prompt_preset_title),
        onBack = onBack,
    ) {
        item(key = "actions") {
            EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                EtaActionPreference(
                    title = stringResource(R.string.prompt_preset_import),
                    summary = stringResource(R.string.prompt_preset_import_hint),
                    startAction = {
                        EtaPreferenceIcon(icon = Icons.Rounded.FileOpen, tint = EtaPreferenceColors.Blue)
                    },
                    onClick = { importLauncher.launch(arrayOf("application/zip", "application/json", "*/*")) },
                )
                EtaPreferenceDivider(hasLeading = false)
                EtaArrowPreference(
                    title = stringResource(R.string.prompt_preset_new),
                    summary = stringResource(R.string.prompt_preset_new_summary),
                    onClick = { onEditPreset(null, false) },
                )
                EtaPreferenceDivider(hasLeading = false)
                EtaActionPreference(
                    title = stringResource(R.string.prompt_preset_export_current),
                    summary = stringResource(
                        R.string.prompt_preset_chars,
                        profile.segmentOverrides.values.sumOf(String::length),
                        stringResource(R.string.prompt_studio_version_current, profile.version, profile.revision),
                    ),
                    startAction = {
                        EtaPreferenceIcon(icon = Icons.Rounded.IosShare, tint = EtaPreferenceColors.Green)
                    },
                    onClick = {
                        export(
                            PromptPreset.fromCustomization(
                                profile,
                                name = resources.getString(R.string.prompt_preset_current_name),
                            ),
                        )
                    },
                )
                EtaPreferenceDivider(hasLeading = false)
                EtaActionPreference(
                    title = stringResource(
                        if (confirmReset) R.string.prompt_preset_reset_confirm
                        else R.string.prompt_preset_reset,
                    ),
                    startAction = {
                        EtaPreferenceIcon(icon = Icons.Rounded.RestartAlt, tint = EtaPreferenceColors.Orange)
                    },
                    onClick = {
                        if (!confirmReset) {
                            confirmReset = true
                        } else {
                            confirmReset = false
                            persist(
                                edit = { it.resetToDefault() },
                                message = { resources.getString(R.string.prompt_preset_reset_done, it.version) },
                            )
                        }
                    },
                )
            }
        }

        item(key = "builtin_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.prompt_preset_group_builtin))
        }
        item(key = "builtin") {
            EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 16.dp)) {
                builtins.forEachIndexed { index, preset ->
                    val key = true to preset.name
                    if (index > 0) EtaPreferenceDivider(hasLeading = false)
                    PresetRow(
                        preset = preset,
                        expanded = expanded == key,
                        onToggle = { expanded = if (expanded == key) null else key },
                        onApply = { applyPreset(preset) },
                        onExport = { export(preset) },
                        onDelete = null,
                        onEdit = { onEditPreset(preset.name, preset.builtin) },
                    )
                }
            }
        }

        item(key = "imported_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.prompt_preset_group_imported, imported.size))
        }
        item(key = "imported") {
            EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 16.dp)) {
                if (imported.isEmpty()) {
                    Text(
                        text = stringResource(R.string.prompt_preset_imported_empty),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                imported.forEachIndexed { index, preset ->
                    val key = false to preset.name
                    if (index > 0) EtaPreferenceDivider(hasLeading = false)
                    PresetRow(
                        preset = preset,
                        expanded = expanded == key,
                        onToggle = { expanded = if (expanded == key) null else key },
                        onApply = { applyPreset(preset) },
                        onExport = { export(preset) },
                        onDelete = {
                            scope.launch {
                                writes.withLock {
                                    val deleted = withContext(Dispatchers.IO) { PromptPresetRepository.removeImported(preset.name) }
                                    if (deleted && expanded == key) expanded = null
                                    toast(
                                        context,
                                        if (deleted) resources.getString(R.string.prompt_preset_deleted, preset.name)
                                        else resources.getString(R.string.prompt_studio_save_failed),
                                    )
                                }
                            }
                        },
                        onEdit = { onEditPreset(preset.name, preset.builtin) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PresetRow(
    preset: PromptPreset,
    expanded: Boolean,
    onToggle: () -> Unit,
    onApply: () -> Unit,
    onExport: () -> Unit,
    onDelete: (() -> Unit)?,
    onEdit: () -> Unit,
) {
    EtaExpandPreference(
        expanded = expanded,
        title = preset.name,
        summary = preset.description.ifBlank {
            stringResource(
                R.string.prompt_studio_state_content,
                preset.segmentOverrides.size,
                preset.segmentOverrides.values.sumOf(String::length),
            )
        },
        startAction = {
            EtaPreferenceIcon(
                icon = if (preset.builtin) Icons.Rounded.Inventory2 else Icons.Rounded.Bookmark,
                tint = if (preset.builtin) EtaPreferenceColors.Blue else EtaPreferenceColors.Yellow,
            )
        },
        onClick = onToggle,
    )
    if (!expanded) return
    if (preset.description.isNotBlank()) {
        Text(
            text = stringResource(
                R.string.prompt_studio_state_content,
                preset.segmentOverrides.size,
                preset.segmentOverrides.values.sumOf(String::length),
            ),
            style = MiuixTheme.textStyles.footnote2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
    EtaActionPreference(title = stringResource(R.string.prompt_preset_edit), onClick = onEdit)
    EtaActionPreference(title = stringResource(R.string.prompt_preset_apply), onClick = onApply)
    EtaActionPreference(title = stringResource(R.string.prompt_preset_export), onClick = onExport)
    if (onDelete != null) {
        EtaActionPreference(
            tone = EtaActionTone.Danger,
            title = stringResource(R.string.prompt_preset_delete),
            onClick = onDelete,
        )
    }
}

private fun exportFileName(name: String): String {
    val safe = name.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-").take(40).ifBlank { "preset" }
    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()).format(Date())
    return "Eta提示词-" + safe + "-" + stamp + ".zip"
}
