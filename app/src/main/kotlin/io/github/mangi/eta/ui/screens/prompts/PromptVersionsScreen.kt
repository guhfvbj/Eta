package io.github.mangi.eta.ui.screens.prompts

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.runtime.Composable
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
import io.github.mangi.eta.ui.components.EtaActionPreference
import io.github.mangi.eta.ui.components.EtaActionTone
import io.github.mangi.eta.ui.components.EtaExpandPreference
import io.github.mangi.eta.ui.components.EtaPreferenceColors
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaScaffoldPage as MiuixScaffoldPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun PromptVersionsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val profile = rememberSavedPromptCustomization()
    var expanded by remember { mutableStateOf<Int?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    fun persist(next: PromptCustomization, message: String) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                if (withContext(Dispatchers.IO) { PromptCustomizationStore.save(next) }) {
                    toast(context, message)
                } else {
                    toast(context, resources.getString(R.string.prompt_studio_save_failed))
                }
            } finally {
                saving = false
            }
        }
    }

    MiuixScaffoldPage(
        title = stringResource(R.string.prompt_studio_versions_title),
        onBack = onBack,
    ) {
        item(key = "current") {
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.prompt_studio_version_current, profile.version, profile.revision),
                        style = MiuixTheme.textStyles.body2,
                    )
                    Text(
                        text = stringResource(
                            R.string.prompt_studio_version_meta,
                            formatPromptTime(profile.updatedAt),
                            profile.segmentOverrides.size,
                            profile.segmentOverrides.values.sumOf(String::length),
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }

        item(key = "history_title") {
            EtaPreferenceGroupTitle(stringResource(R.string.prompt_studio_versions_history_group))
        }
        item(key = "history") {
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                if (profile.history.isEmpty()) {
                    Text(
                        text = stringResource(R.string.prompt_studio_history_empty),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                profile.history.forEachIndexed { index, record ->
                    if (index > 0) EtaPreferenceDivider(hasLeading = true)
                    EtaExpandPreference(
                        expanded = expanded == record.version,
                        title = stringResource(
                            R.string.prompt_studio_history_item,
                            record.version,
                            stringResource(
                                R.string.prompt_studio_state_content,
                                record.segmentOverrides.size,
                                record.segmentOverrides.values.sumOf(String::length),
                            ),
                        ),
                        summary = stringResource(R.string.prompt_studio_history_time, formatPromptTime(record.updatedAt)),
                        startAction = {
                            EtaPreferenceIcon(icon = Icons.Rounded.History, tint = EtaPreferenceColors.Green)
                        },
                        onClick = { expanded = if (expanded == record.version) null else record.version },
                    )
                    if (expanded == record.version) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                        ) {
                            Text(
                                text = customizationStateText(
                                    PromptCustomization(enabled = record.enabled, segmentOverrides = record.segmentOverrides),
                                ) + " · rev " + record.revision,
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        EtaPreferenceDivider(hasLeading = true)
                        EtaActionPreference(
                            title = stringResource(R.string.prompt_studio_version_restore),
                            summary = if (profile.matches(record)) {
                                stringResource(R.string.prompt_studio_version_same)
                            } else {
                                null
                            },
                            startAction = {
                                EtaPreferenceIcon(icon = Icons.Rounded.Restore, tint = EtaPreferenceColors.Blue)
                            },
                            onClick = {
                                if (profile.matches(record)) {
                                    toast(context, resources.getString(R.string.prompt_studio_version_same))
                                } else {
                                    val next = profile.restore(record)
                                    expanded = null
                                    persist(next, resources.getString(R.string.prompt_studio_restored, next.version))
                                }
                            },
                        )
                        EtaPreferenceDivider(hasLeading = true)
                        EtaActionPreference(
                        tone = EtaActionTone.Danger,
                            title = stringResource(R.string.prompt_studio_version_delete),
                            onClick = {
                                val next = profile.removeHistory(record.version)
                                expanded = null
                                persist(next, resources.getString(R.string.prompt_studio_version_deleted, record.version))
                            },
                        )
                    }
                }
            }
        }

        if (profile.history.isNotEmpty()) {
            item(key = "clear") {
                EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    EtaActionPreference(
                        tone = EtaActionTone.Danger,
                        title = stringResource(
                            if (confirmClear) R.string.prompt_studio_history_clear_confirm
                            else R.string.prompt_studio_history_clear,
                        ),
                        summary = stringResource(R.string.prompt_studio_history_clear_hint),
                        startAction = {
                            EtaPreferenceIcon(icon = Icons.Rounded.DeleteSweep, tint = EtaPreferenceColors.Orange)
                        },
                        onClick = {
                            if (!confirmClear) {
                                confirmClear = true
                            } else {
                                confirmClear = false
                                expanded = null
                                persist(
                                    profile.clearHistory(),
                                    resources.getString(R.string.prompt_studio_history_cleared),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}
