package io.github.mangi.eta.ui.screens.prompts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.Compare
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Save
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.AgentTokenEstimator
import io.github.mangi.eta.agent.model.SYSTEM_PROMPT_SEPARATOR
import io.github.mangi.eta.agent.prompt.PromptConflictAnalyzer
import io.github.mangi.eta.agent.prompt.PromptCustomization
import io.github.mangi.eta.agent.prompt.PromptCustomizationStore
import io.github.mangi.eta.agent.prompt.PromptPreset
import io.github.mangi.eta.agent.prompt.PromptPresetRepository
import io.github.mangi.eta.ui.components.EtaActionPreference
import io.github.mangi.eta.ui.components.EtaExpandPreference
import io.github.mangi.eta.ui.components.EtaPreferenceColors
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaScaffoldPage
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaWindowDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun PromptEditorScreen(
    onBack: () -> Unit,
    presetMode: Boolean = false,
    presetName: String? = null,
    builtinPreset: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val profile = remember(presetMode, presetName, builtinPreset) { PromptCustomizationStore.load() }
    val existing = remember(presetName, builtinPreset) {
        presetName?.let { PromptPresetRepository.find(context, it, builtinPreset) }
    }
    val template = remember(profile, existing) {
        existing?.let { PromptCustomization(enabled = it.enabled, segmentOverrides = it.segmentOverrides) } ?: profile
    }
    val initialName = if (existing?.builtin == true) {
        stringResource(R.string.prompt_preset_copy_name, existing.name)
    } else existing?.name.orEmpty()
    val initialDescription = existing?.description.orEmpty()
    var saved by remember(template) { mutableStateOf(template) }
    var enabled by remember(template) { mutableStateOf(template.enabled) }
    var overrides by remember(template) { mutableStateOf(template.segmentOverrides) }
    var name by remember(initialName) { mutableStateOf(initialName) }
    var description by remember(initialDescription) { mutableStateOf(initialDescription) }
    var saving by remember { mutableStateOf(false) }
    var showExit by remember { mutableStateOf(false) }
    var showSaveAs by remember { mutableStateOf(false) }
    var showDiff by remember { mutableStateOf(false) }
    val defaults = rememberPromptEditorSegments()
    val draft = saved.copy(enabled = enabled, segmentOverrides = overrides)
    val effectiveTexts = remember(draft, defaults) {
        defaults.map { (segment, default) -> draft.overrideFor(segment) ?: default }
    }
    val activeTexts = remember(effectiveTexts) { effectiveTexts.filter(String::isNotBlank) }
    val effectivePrompt = remember(activeTexts) { activeTexts.joinToString(SYSTEM_PROMPT_SEPARATOR) }
    val estimatedTokens = remember(effectivePrompt) { AgentTokenEstimator.text(effectivePrompt) }
    val dirty = draft != saved || (presetMode && (name != initialName || description != initialDescription))
    val activeDraft = remember(draft, defaults) {
        val activeIds = defaults.map { it.segment.id }.toSet()
        draft.copy(segmentOverrides = overrides.filterKeys(activeIds::contains))
    }
    val conflicts = remember(activeDraft) { PromptConflictAnalyzer.analyze(activeDraft) }

    fun runSave(action: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                action()
            } finally {
                saving = false
            }
        }
    }

    fun saveCurrent(exit: Boolean) = runSave {
        val next = saved.edit(enabled = enabled, segmentOverrides = overrides)
        if (withContext(Dispatchers.IO) { PromptCustomizationStore.save(next) }) {
            saved = next
            overrides = next.segmentOverrides
            toast(context, context.getString(R.string.prompt_studio_saved, next.version))
            if (exit) onBack()
        } else {
            toast(context, context.getString(R.string.prompt_studio_save_failed))
        }
    }

    fun savePreset(presetName: String, presetDescription: String, saveAs: Boolean = false) {
        val cleanName = presetName.trim()
        if (cleanName.isEmpty()) {
            toast(context, context.getString(R.string.prompt_preset_editor_need_name))
            return
        }
        val preset = (existing ?: PromptPreset.fromCustomization(draft, cleanName)).copy(
            name = cleanName,
            description = presetDescription,
            enabled = draft.enabled,
            segmentOverrides = draft.segmentOverrides,
            builtin = false,
        )
        val previousName = existing?.takeUnless { it.builtin }?.name
        runSave {
            if (withContext(Dispatchers.IO) { PromptPresetRepository.upsert(preset, previousName) }) {
                toast(context, context.getString(R.string.prompt_preset_editor_saved, cleanName))
                if (saveAs) showSaveAs = false else onBack()
            } else {
                toast(context, context.getString(R.string.prompt_studio_save_failed))
            }
        }
    }

    fun requestExit() {
        if (saving) return
        if (dirty) showExit = true else onBack()
    }

    BackHandler(enabled = dirty, onBack = ::requestExit)

    EtaScaffoldPage(
        title = stringResource(
            when {
                !presetMode -> R.string.prompt_studio_editor_title
                existing == null -> R.string.prompt_preset_editor_new
                else -> R.string.prompt_preset_editor_title
            },
        ),
        onBack = ::requestExit,
        modifier = Modifier.imePadding(),
    ) {
        item(key = "enable") {
            EtaPreferenceGroup(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                EtaSwitchPreference(
                    title = stringResource(R.string.prompt_studio_enable),
                    summary = customizationStateText(activeDraft),
                    checked = enabled,
                    enabled = !saving,
                    onCheckedChange = { enabled = it },
                )
            }
        }

        if (presetMode) {
            item(key = "meta_title") {
                EtaPreferenceGroupTitle(stringResource(R.string.prompt_preset_editor_meta_group))
            }
            item(key = "meta") {
                EtaPreferenceGroup(Modifier.padding(horizontal = 16.dp)) {
                    Column(Modifier.padding(16.dp)) {
                        PresetFields(name, { name = it }, description, { description = it })
                    }
                }
            }
        }

        item(key = "save") {
            EtaPreferenceGroup(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                EtaActionPreference(
                    title = stringResource(if (presetMode) R.string.prompt_preset_editor_save else R.string.prompt_studio_save),
                    summary = when {
                        existing?.builtin == true -> stringResource(R.string.prompt_preset_editor_copy_hint)
                        presetMode -> stringResource(R.string.prompt_preset_editor_save_hint)
                        else -> stringResource(R.string.prompt_studio_save_hint)
                    },
                    startAction = { EtaPreferenceIcon(Icons.Rounded.Save, tint = EtaPreferenceColors.Blue) },
                    enabled = !saving && (presetMode || dirty),
                    onClick = { if (presetMode) savePreset(name, description) else saveCurrent(exit = false) },
                )
                EtaPreferenceDivider(hasLeading = true)
                if (!presetMode) {
                    EtaActionPreference(
                        title = stringResource(R.string.prompt_preset_save_as),
                        summary = stringResource(R.string.prompt_preset_save_as_hint),
                        startAction = { EtaPreferenceIcon(Icons.Rounded.Bookmark, tint = EtaPreferenceColors.Yellow) },
                        enabled = !saving,
                        onClick = { showSaveAs = true },
                    )
                } else {
                    EtaActionPreference(
                        title = stringResource(R.string.prompt_preset_apply_here),
                        summary = stringResource(R.string.prompt_preset_apply_here_hint),
                        startAction = { EtaPreferenceIcon(Icons.Rounded.PlayArrow, tint = EtaPreferenceColors.Green) },
                        enabled = !saving,
                        onClick = {
                            runSave {
                                val next = withContext(Dispatchers.IO) {
                                    PromptCustomizationStore.load().edit(enabled = draft.enabled, segmentOverrides = draft.segmentOverrides)
                                        .takeIf { PromptCustomizationStore.save(it) }
                                }
                                val message = if (next == null) context.getString(R.string.prompt_studio_save_failed)
                                    else context.getString(R.string.prompt_studio_saved, next.version)
                                toast(context, message)
                            }
                        },
                    )
                }
            }
        }

        item(key = "content_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.prompt_studio_content_group))
            Text(
                text = stringResource(
                    R.string.prompt_editor_content_summary,
                    activeTexts.size,
                    effectivePrompt.length,
                    estimatedTokens,
                ),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            )
        }
        items(defaults.size, key = { "segment-${defaults[it].segment.id}" }) { index ->
            val definition = defaults[index]
            val segment = definition.segment
            EtaPreferenceGroup(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                PromptTextField(
                    label = editableSegmentLabel(segment),
                    subtitle = if (segment.dynamic) stringResource(R.string.prompt_field_dynamic_hint) else null,
                    value = effectiveTexts[index],
                    editable = enabled && !saving,
                    hasOverride = segment.id in overrides,
                    onValueChange = { text ->
                        overrides = definition.updateOverride(overrides, text)
                    },
                    onReset = { overrides = definition.updateOverride(overrides, null) },
                )
            }
        }

        item(key = "diff") {
            EtaPreferenceGroup(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                EtaExpandPreference(
                    expanded = showDiff,
                    title = stringResource(if (showDiff) R.string.prompt_edit_diff_hide else R.string.prompt_edit_diff_show),
                    summary = stringResource(R.string.prompt_edit_diff_hint),
                    startAction = { EtaPreferenceIcon(Icons.Rounded.Compare, tint = EtaPreferenceColors.Green) },
                    onClick = { showDiff = !showDiff },
                )
            }
        }
        if (showDiff) {
            item(key = "diff-body") { EditDiffCard(PromptEditDiff.of(defaults, saved, draft)) }
        }

        item(key = "conflict_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.prompt_studio_conflict_group, conflicts.size))
        }
        item(key = "conflicts") {
            EtaPreferenceGroup(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                if (conflicts.isEmpty()) {
                    Text(
                        stringResource(R.string.prompt_studio_conflict_none),
                        style = MiuixTheme.textStyles.footnote2,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                conflicts.forEachIndexed { index, conflict ->
                    if (index > 0) EtaPreferenceDivider(hasLeading = false)
                    ConflictRow(conflict)
                }
            }
        }
    }

    if (showExit) {
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.prompt_studio_unsaved_title),
            onDismissRequest = { showExit = false },
        ) {
            EtaActionPreference(
                title = stringResource(R.string.prompt_studio_save_exit),
                onClick = {
                    showExit = false
                    if (presetMode) savePreset(name, description) else saveCurrent(exit = true)
                },
            )
            EtaActionPreference(title = stringResource(R.string.prompt_studio_discard_exit), onClick = onBack)
            EtaActionPreference(title = stringResource(R.string.action_cancel), onClick = { showExit = false })
        }
    }

    if (showSaveAs) {
        var saveAsName by remember { mutableStateOf("") }
        var saveAsDescription by remember { mutableStateOf("") }
        EtaWindowDialog(
            show = true,
            title = stringResource(R.string.prompt_preset_save_as),
            onDismissRequest = { if (!saving) showSaveAs = false },
        ) {
            PresetFields(saveAsName, { saveAsName = it }, saveAsDescription, { saveAsDescription = it })
            EtaActionPreference(
                title = stringResource(R.string.prompt_preset_editor_save),
                enabled = !saving,
                onClick = { savePreset(saveAsName, saveAsDescription, saveAs = true) },
            )
            EtaActionPreference(
                title = stringResource(R.string.action_cancel),
                enabled = !saving,
                onClick = { showSaveAs = false },
            )
        }
    }
}

@Composable
private fun PresetFields(
    name: String,
    onNameChange: (String) -> Unit,
    description: String,
    onDescriptionChange: (String) -> Unit,
) {
    TextField(
        value = name,
        onValueChange = onNameChange,
        label = stringResource(R.string.prompt_preset_editor_name),
        modifier = Modifier.padding(bottom = 8.dp),
        singleLine = true,
    )
    TextField(
        value = description,
        onValueChange = onDescriptionChange,
        label = stringResource(R.string.prompt_preset_editor_description),
        singleLine = false,
    )
}
