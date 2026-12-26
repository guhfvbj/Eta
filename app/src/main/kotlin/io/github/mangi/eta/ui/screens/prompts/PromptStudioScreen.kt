package io.github.mangi.eta.ui.screens.prompts

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.prompt.PromptConflictAnalyzer
import io.github.mangi.eta.agent.prompt.SystemPromptSegment
import io.github.mangi.eta.ui.components.FeatureCard
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.chat.ExpandChevron
import io.github.mangi.eta.ui.navigation.AppRoute
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Ai
import top.yukonga.miuix.kmp.icon.symbol.Document
import top.yukonga.miuix.kmp.icon.symbol.Error2
import top.yukonga.miuix.kmp.icon.symbol.GridView
import top.yukonga.miuix.kmp.icon.symbol.ListView
import top.yukonga.miuix.kmp.icon.symbol.Security2
import top.yukonga.miuix.kmp.icon.symbol.Waiting
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.ArrowPreference

/**
 * 概览页：只读状态 + 入口。
 *
 * 每行都有图标与配色；冲突不再跳到编辑页，而是在这里就地展开，
 * 避免"未启用"和"冲突检测"点进去是同一页。
 */
@Composable
internal fun PromptStudioScreen(
    onBack: () -> Unit,
    onNavigate: (AppRoute) -> Unit,
) {
    val profile = rememberSavedPromptCustomization()
    val defaults = rememberPromptEditorSegments()
    val activeProfile = remember(profile, defaults) {
        val activeIds = defaults.map { it.segment.id }.toSet() + SystemPromptSegment.FULL.id
        profile?.let { it.copy(segmentOverrides = it.segmentOverrides.filterKeys(activeIds::contains)) }
    }
    val conflicts = rememberPromptAnalysis(emptyList(), activeProfile) {
        activeProfile?.let(PromptConflictAnalyzer::analyze).orEmpty()
    }
    var showConflicts by remember { mutableStateOf(false) }
    val effectiveSummary = rememberEffectiveSnapshotSummary()

    ScaffoldPage(
        title = stringResource(R.string.prompt_studio_title),
        onBack = onBack,
    ) {
        item(key = "state_title") {
            SmallTitle(stringResource(R.string.prompt_studio_state_group))
        }
        item(key = "editor") {
            FeatureCard(
                title = stringResource(
                    when {
                        profile == null -> R.string.prompt_studio_editor_title
                        activeProfile?.active == true -> R.string.prompt_studio_state_custom_title
                        else -> R.string.prompt_studio_state_default_title
                    },
                ),
                summary = if (profile == null) stringResource(R.string.prompt_profile_loading)
                    else customizationContentText(profile),
                icon = { PromptPreferenceIcon(MiuixIcons.Symbol.Ai) },
                onClick = { onNavigate(AppRoute.PromptEditor) },
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            )
        }
        item(key = "state") {
            Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                ArrowPreference(
                    title = stringResource(R.string.prompt_studio_versions_title),
                    summary = profile?.let {
                        stringResource(R.string.prompt_studio_rev_meta, it.revision, formatPromptTime(it.updatedAt), it.history.size)
                    },
                    startAction = {
                        PromptPreferenceIcon(icon = MiuixIcons.Symbol.Waiting)
                    },
                    onClick = { onNavigate(AppRoute.PromptVersions) },
                )
                ArrowPreference(
                    title = stringResource(R.string.prompt_preset_entry),
                    summary = stringResource(R.string.prompt_preset_entry_summary),
                    startAction = {
                        PromptPreferenceIcon(icon = MiuixIcons.Symbol.GridView)
                    },
                    onClick = { onNavigate(AppRoute.PromptPresets) },
                )
                ArrowPreference(
                    title = stringResource(R.string.prompt_snapshot_open),
                    summary = stringResource(R.string.prompt_snapshot_open_summary),
                    startAction = {
                        PromptPreferenceIcon(icon = MiuixIcons.Symbol.Document)
                    },
                    onClick = { onNavigate(AppRoute.PromptSnapshots) },
                )
                ArrowPreference(
                    title = stringResource(R.string.prompt_integrity_title),
                    summary = stringResource(R.string.prompt_integrity_entry_summary),
                    startAction = {
                        PromptPreferenceIcon(icon = MiuixIcons.Symbol.Security2)
                    },
                    onClick = { onNavigate(AppRoute.PromptIntegrity) },
                )
            }
        }

        item(key = "conflict_title") {
            SmallTitle(stringResource(R.string.prompt_studio_conflict_group, conflicts.size))
        }
        item(key = "conflict") {
            Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                BasicComponent(
                    endActions = { ExpandChevron(showConflicts, contentDescription = null) },
                    title = if (conflicts.isEmpty()) {
                        stringResource(R.string.prompt_studio_conflict_none)
                    } else {
                        stringResource(R.string.prompt_studio_conflict_banner, conflicts.size)
                    },
                    summary = if (conflicts.isEmpty()) {
                        null
                    } else if (showConflicts) {
                        stringResource(R.string.prompt_studio_conflict_collapse)
                    } else {
                        stringResource(R.string.prompt_studio_conflict_expand)
                    },
                    startAction = {
                        PromptPreferenceIcon(
                            icon = MiuixIcons.Symbol.Error2,

                        )
                    },
                    onClick = { if (conflicts.isNotEmpty()) showConflicts = !showConflicts },
                )
                if (showConflicts) {
                    conflicts.forEach { conflict ->
                        ConflictRow(conflict)
                    }
                }
            }
        }

        item(key = "preview_title") {
            SmallTitle(stringResource(R.string.prompt_studio_preview_group))
        }
        item(key = "preview_entry") {
            Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                ArrowPreference(
                    title = stringResource(R.string.prompt_effective_entry_title),
                    summary = effectiveSummary,
                    startAction = {
                        PromptPreferenceIcon(icon = MiuixIcons.Symbol.ListView)
                    },
                    onClick = { onNavigate(AppRoute.PromptEffective) },
                )
            }
        }
    }
}
