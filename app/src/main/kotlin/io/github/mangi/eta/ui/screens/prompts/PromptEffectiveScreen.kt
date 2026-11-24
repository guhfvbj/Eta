package io.github.mangi.eta.ui.screens.prompts

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.SystemSegmentKind
import io.github.mangi.eta.agent.tool.AgentToolNaming
import io.github.mangi.eta.ui.components.EtaActionPreference
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreferenceColors
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaPreferenceIcon
import io.github.mangi.eta.ui.components.EtaScaffoldPage as MiuixScaffoldPage
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 当前生效提示词：直接展示最近一份「主对话」请求快照。
 *
 * 不再用配置重建一份（那条路反复与实发不一致），这里看到的与快照页完全同源。
 */
@Composable
internal fun PromptEffectiveScreen(
    onBack: () -> Unit,
    onOpenSegment: (String, Int) -> Unit,
) {
    val result = rememberPromptSnapshot()
    val pv = result?.snapshot
    val context = LocalContext.current
    val export = rememberPromptSnapshotExport()

    MiuixScaffoldPage(
        title = stringResource(R.string.prompt_effective_title),
        onBack = onBack,
    ) {
        if (result == null) {
            item(key = "loading") {
                EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(
                        text = stringResource(R.string.prompt_effective_loading),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            return@MiuixScaffoldPage
        }
        if (pv == null) {
            item(key = "empty") {
                EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(
                        text = stringResource(R.string.prompt_effective_no_snapshot),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            return@MiuixScaffoldPage
        }

        item(key = "summary") {
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
                    Text(
                        text = stringResource(R.string.prompt_studio_preview_model, pv.model.ifBlank { "—" }),
                        style = MiuixTheme.textStyles.body2,
                    )
                    Text(
                        text = stringResource(
                            R.string.prompt_effective_summary,
                            pv.system.length(),
                            pv.systemChars,
                            pv.tools.length(),
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Text(
                        text = stringResource(
                            R.string.prompt_effective_source,
                            formatPromptTime(pv.at),
                            pv.file.name,
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }

        item(key = "segments-title") {
            EtaPreferenceGroupTitle(stringResource(R.string.prompt_effective_segments_group, pv.system.length()))
        }
        items(pv.system.length(), key = { index -> "seg-$index" }) { index ->
            val segment = pv.system.optJSONObject(index) ?: return@items
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
                EtaArrowPreference(
                    title = snapshotSegmentLabel(segment),
                    summary = stringResource(R.string.prompt_effective_chars, segment.optInt("chars")),
                    onClick = { onOpenSegment(pv.file.name, index) },
                )
            }
        }

        item(key = "tools-title") { EtaPreferenceGroupTitle(stringResource(R.string.prompt_effective_tools_group)) }
        item(key = "tools-entry") {
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
                EtaArrowPreference(
                    title = stringResource(R.string.prompt_effective_tools_entry, pv.tools.length()),
                    summary = stringResource(R.string.prompt_effective_tools_chars, pv.toolsChars),
                    startAction = { EtaPreferenceIcon(icon = Icons.Rounded.Terminal, tint = EtaPreferenceColors.Orange) },
                    onClick = { onOpenSegment(pv.file.name, -1) },
                )
            }
        }

        item(key = "actions") {
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                EtaActionPreference(
                    title = stringResource(R.string.prompt_studio_preview_copy),
                    summary = stringResource(R.string.prompt_studio_preview_count, pv.system.length()),
                    startAction = { EtaPreferenceIcon(icon = Icons.Rounded.ContentCopy, tint = EtaPreferenceColors.Blue) },
                    onClick = { copyPromptText(context, systemTextOf(pv.system)) },
                )
                EtaPreferenceDivider(hasLeading = true)
                EtaActionPreference(
                    title = stringResource(R.string.prompt_effective_export),
                    summary = pv.file.name,
                    startAction = { EtaPreferenceIcon(icon = Icons.Rounded.IosShare, tint = EtaPreferenceColors.Green) },
                    onClick = { export(pv) },
                )
            }
        }
    }
}

/** 单段全文 / 工具清单页（segment = -1 表示工具清单），同样读那份快照。 */
@Composable
internal fun PromptEffectiveItemScreen(
    segment: Int,
    fileName: String?,
    onBack: () -> Unit,
) {
    val result = rememberPromptSnapshot(fileName)
    val pv = result?.snapshot
    val context = LocalContext.current
    if (pv == null) {
        MiuixScaffoldPage(
            title = stringResource(R.string.prompt_effective_title),
            onBack = onBack,
        ) {
            item {
                Text(
                    stringResource(if (result == null) R.string.prompt_effective_loading else R.string.prompt_snapshot_missing),
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        return
    }

    if (segment < 0) {
        MiuixScaffoldPage(
            title = stringResource(R.string.prompt_effective_tools_group),
            onBack = onBack,
        ) {
            val tools = pv.tools
            item(key = "tools-meta") {
                EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
                        Text(
                            text = stringResource(R.string.prompt_effective_tools_meta, tools.length(), pv.toolsChars),
                            style = MiuixTheme.textStyles.body2,
                        )
                    }
                }
            }
            items(tools.length(), key = { index -> "tool-$index" }) { index ->
                val tool = tools.optJSONObject(index) ?: return@items
                val name = tool.optString("name")
                EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 1.dp)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text(text = AgentToolNaming.face(name).label, style = MiuixTheme.textStyles.body2)
                        Text(
                            text = name + " · " + stringResource(R.string.prompt_effective_chars, tool.optInt("chars")),
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        return
    }

    val segmentJson = pv.system.optJSONObject(segment)
    val content = segmentJson?.optString("text").orEmpty()
    val label = if (segmentJson != null) snapshotSegmentLabel(segmentJson) else segmentLabel(SystemSegmentKind.OTHER)
    MiuixScaffoldPage(
        title = stringResource(R.string.prompt_effective_segment_title, segment + 1, label),
        onBack = onBack,
        compactTitle = true,
    ) {
        item(key = "actions") {
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                EtaActionPreference(
                    title = stringResource(R.string.prompt_effective_copy_segment),
                    summary = stringResource(R.string.prompt_effective_chars, content.length),
                    startAction = { EtaPreferenceIcon(icon = Icons.Rounded.ContentCopy, tint = EtaPreferenceColors.Blue) },
                    enabled = segmentJson != null,
                    onClick = { copyPromptText(context, content) },
                )
            }
        }
        item(key = "body") {
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text(
                    text = content.ifBlank { stringResource(R.string.prompt_effective_empty_segment) },
                    style = MiuixTheme.textStyles.footnote2,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }
}

/** 概览页那一行的摘要：同样读快照，避免与页面里显示的不是同一个来源。 */
@Composable
internal fun rememberEffectiveSnapshotSummary(): String {
    val result = rememberPromptSnapshot()
    val value = result?.snapshot
    return when {
        result == null -> stringResource(R.string.prompt_effective_loading)
        value == null -> stringResource(R.string.prompt_effective_no_snapshot_short)
        else -> stringResource(
            R.string.prompt_effective_entry_summary,
            value.system.length(),
            value.systemChars,
            value.tools.length(),
        )
    }
}
