package io.github.mangi.eta.ui.screens.skills

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.itos.coui.layout.Group
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text as CouiText
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.AppearanceUiStyle
import io.github.mangi.eta.ui.app.LocalUiStyle
import io.github.mangi.eta.ui.components.EtaPreferenceGroupItem
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.MiuixScaffoldPage
import io.github.mangi.eta.ui.components.coui.CouiButton
import io.github.mangi.eta.ui.components.coui.CouiButtonRole
import io.github.mangi.eta.ui.components.coui.CouiConfirmDialog
import io.github.mangi.eta.ui.components.coui.CouiNoticeDialog
import io.github.mangi.eta.ui.components.coui.CouiPreference
import io.github.mangi.eta.ui.components.coui.CouiSectionTitle
import io.github.mangi.eta.ui.components.coui.CouiLazyScaffoldPage
import io.github.mangi.eta.ui.model.AgentSkillsAction
import io.github.mangi.eta.ui.model.AgentSkillsUiState
import io.github.mangi.eta.ui.model.SkillItemUi
import io.github.mangi.eta.ui.model.canDeleteUserSkill
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
fun AgentSkillsScreen(
    state: AgentSkillsUiState,
    onAction: (AgentSkillsAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    var deleteTarget by remember { mutableStateOf<SkillItemUi?>(null) }
    val operationPending = state.isImporting || state.busySkillId != null
    val zipPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onAction(AgentSkillsAction.ImportZip(uri.toString()))
    }
    val openZipPicker = {
        zipPicker.launch(
            arrayOf(
                "application/zip",
                "application/x-zip-compressed",
                "application/octet-stream",
            ),
        )
    }

    val builtinInstalled = remember(state.skills) { state.skills.filter { it.installed && it.source == "builtin" } }
    val userInstalled = remember(state.skills) { state.skills.filter { it.installed && it.canDeleteUserSkill } }
    val removed = remember(state.skills) { state.skills.filter { !it.installed } }

    when (LocalUiStyle.current) {
        AppearanceUiStyle.COUI -> {
            CouiLazyScaffoldPage(
                title = stringResource(R.string.route_skills),
                onBack = { onAction(AgentSkillsAction.NavigateBack) },
                modifier = modifier,
            ) {
                item(key = "zip-import") {
                    Group(title = stringResource(R.string.ui_install_087db6)) {
                        CouiPreference(
                            title = if (state.isImporting) stringResource(R.string.skills_checking_package) else stringResource(R.string.skills_import_zip),
                            summary = if (state.isImporting) {
                                stringResource(R.string.skills_installing_package)
                            } else {
                                stringResource(R.string.skills_choose_package)
                            },
                            trailing = if (state.isImporting) {
                                { InfiniteProgressIndicator(size = 20.dp) }
                            } else {
                                null
                            },
                            enabled = !operationPending,
                            onClick = openZipPicker,
                        )
                    }
                }

                skillItems(builtinInstalled, "builtin", R.string.ui_built_in_skills_1ceedf) { skill ->
                    SkillSwitchRow(skill, enabled = !operationPending, onToggle = {
                        onAction(AgentSkillsAction.ToggleSkill(skill.id, it))
                    })
                }
                skillItems(userInstalled, "user", R.string.ui_user_skills_748e7f) { skill ->
                    SkillSwitchRow(skill, enabled = !operationPending, onToggle = {
                        onAction(AgentSkillsAction.ToggleSkill(skill.id, it))
                    }, onDelete = { deleteTarget = skill })
                }
                skillItems(removed, "removed", R.string.ui_removed_4e5c49) { skill ->
                    val summary = stringResource(R.string.ui_click_to_reinstall_dc60de)
                    val reinstall = { onAction(AgentSkillsAction.ReinstallBuiltin(skill.id)) }
                    if (LocalUiStyle.current == AppearanceUiStyle.COUI) {
                        CouiPreference(title = skill.name, summary = summary, enabled = !operationPending, onClick = reinstall)
                    } else {
                        BasicComponent(title = skill.name, summary = summary, enabled = !operationPending, onClick = reinstall)
                    }
                }

                if (state.skills.isEmpty() && state.isLoading) {
                    item(key = "loading") {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            InfiniteProgressIndicator(size = 24.dp)
                        }
                    }
                }
                if (state.skills.isEmpty() && !state.isLoading) {
                    item(key = "empty") {
                        ListEmptyState(
                            title = stringResource(R.string.ui_no_skills_installed_yet_4e960f),
                            summary = stringResource(R.string.skills_choose_package),
                            icon = Icons.Rounded.FolderZip,
                            action = {
                                CouiButton(
                                    text = stringResource(R.string.skills_import_zip),
                                    enabled = !operationPending,
                                    role = CouiButtonRole.Primary,
                                    onClick = openZipPicker,
                                )
                            },
                        )
                    }
                }

            }
        }

        AppearanceUiStyle.MIUIX -> {
            MiuixScaffoldPage(
                title = stringResource(R.string.route_skills),
                onBack = { onAction(AgentSkillsAction.NavigateBack) },
                modifier = modifier,
            ) {
                item(key = "zip-import") {
                    SmallTitle(stringResource(R.string.ui_install_087db6))
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        ArrowPreference(
                            title = if (state.isImporting) stringResource(R.string.skills_checking_package) else stringResource(R.string.skills_import_zip),
                            summary = if (state.isImporting) {
                                stringResource(R.string.skills_installing_package)
                            } else {
                                stringResource(R.string.skills_choose_package)
                            },
                            endActions = {
                                if (state.isImporting) {
                                    InfiniteProgressIndicator(size = 20.dp)
                                }
                            },
                            enabled = !operationPending,
                            onClick = openZipPicker,
                        )
                    }
                }

                skillItems(builtinInstalled, "builtin", R.string.ui_built_in_skills_1ceedf) { skill ->
                    SkillSwitchRow(skill, enabled = !operationPending, onToggle = {
                        onAction(AgentSkillsAction.ToggleSkill(skill.id, it))
                    })
                }
                skillItems(userInstalled, "user", R.string.ui_user_skills_748e7f) { skill ->
                    SkillSwitchRow(skill, enabled = !operationPending, onToggle = {
                        onAction(AgentSkillsAction.ToggleSkill(skill.id, it))
                    }, onDelete = { deleteTarget = skill })
                }
                skillItems(removed, "removed", R.string.ui_removed_4e5c49) { skill ->
                    val summary = stringResource(R.string.ui_click_to_reinstall_dc60de)
                    val reinstall = { onAction(AgentSkillsAction.ReinstallBuiltin(skill.id)) }
                    if (LocalUiStyle.current == AppearanceUiStyle.COUI) {
                        CouiPreference(title = skill.name, summary = summary, enabled = !operationPending, onClick = reinstall)
                    } else {
                        BasicComponent(title = skill.name, summary = summary, enabled = !operationPending, onClick = reinstall)
                    }
                }

                if (state.skills.isEmpty() && state.isLoading) {
                    item(key = "loading") {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            InfiniteProgressIndicator(size = 24.dp)
                        }
                    }
                }
                if (state.skills.isEmpty() && !state.isLoading) {
                    item(key = "empty") {
                        ListEmptyState(
                            title = stringResource(R.string.ui_no_skills_installed_yet_4e960f),
                            summary = stringResource(R.string.skills_choose_package),
                            icon = Icons.Rounded.FolderZip,
                            action = {
                                TextButton(
                                    text = stringResource(R.string.skills_import_zip),
                                    enabled = !operationPending,
                                    onClick = openZipPicker,
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    state.replacement?.let { replacement ->
        when (LocalUiStyle.current) {
            AppearanceUiStyle.COUI -> {
                CouiConfirmDialog(
                    visible = true,
                    title = stringResource(R.string.ui_replace_user_skills_250e98),
                    message = stringResource(R.string.skills_replace_summary, replacement.name, replacement.id),
                    confirmText = stringResource(R.string.skills_replace),
                    confirmEnabled = !operationPending,
                    onConfirm = { onAction(AgentSkillsAction.ConfirmZipReplacement) },
                    onDismissRequest = { onAction(AgentSkillsAction.CancelZipReplacement) },
                )
            }
            AppearanceUiStyle.MIUIX -> {
                WindowDialog(
                    show = true,
                    title = stringResource(R.string.ui_replace_user_skills_250e98),
                    summary = stringResource(R.string.skills_replace_summary, replacement.name, replacement.id),
                    onDismissRequest = { onAction(AgentSkillsAction.CancelZipReplacement) },
                ) {
                    MiuixDialogActions(
                        confirmText = stringResource(R.string.skills_replace),
                        confirmEnabled = !operationPending,
                        onCancel = { onAction(AgentSkillsAction.CancelZipReplacement) },
                        onConfirm = { onAction(AgentSkillsAction.ConfirmZipReplacement) },
                    )
                }
            }
        }
    }

    deleteTarget?.let { skill ->
        val onConfirmDelete: () -> Unit = {
            deleteTarget = null
            onAction(AgentSkillsAction.DeleteSkill(skill.id))
        }
        when (LocalUiStyle.current) {
            AppearanceUiStyle.COUI -> {
                CouiConfirmDialog(
                    visible = true,
                    title = stringResource(R.string.ui_delete_user_skills_f319a9),
                    message = stringResource(R.string.skills_delete_summary, skill.name),
                    confirmText = stringResource(R.string.ui_delete_3755f5),
                    confirmEnabled = !operationPending,
                    destructive = true,
                    onConfirm = onConfirmDelete,
                    onDismissRequest = { deleteTarget = null },
                )
            }
            AppearanceUiStyle.MIUIX -> {
                WindowDialog(
                    show = true,
                    title = stringResource(R.string.ui_delete_user_skills_f319a9),
                    summary = stringResource(R.string.skills_delete_summary, skill.name),
                    onDismissRequest = { deleteTarget = null },
                ) {
                    MiuixDialogActions(
                        confirmText = stringResource(R.string.ui_delete_3755f5),
                        destructive = true,
                        confirmEnabled = !operationPending,
                        onCancel = { deleteTarget = null },
                        onConfirm = onConfirmDelete,
                    )
                }
            }
        }
    }

    state.notice?.let { notice ->
        when (LocalUiStyle.current) {
            AppearanceUiStyle.COUI -> {
                CouiNoticeDialog(
                    visible = true,
                    title = notice.title,
                    message = notice.message,
                    confirmText = stringResource(R.string.ui_knew_cb63c6),
                    onDismissRequest = { onAction(AgentSkillsAction.DismissNotice) },
                )
            }
            AppearanceUiStyle.MIUIX -> {
                WindowDialog(
                    show = true,
                    title = notice.title,
                    summary = notice.message,
                    onDismissRequest = { onAction(AgentSkillsAction.DismissNotice) },
                ) {
                    TextButton(
                        text = stringResource(R.string.ui_knew_cb63c6),
                        onClick = { onAction(AgentSkillsAction.DismissNotice) },
                        modifier = Modifier.fillMaxWidth(),
                        colors = if (notice.isError) {
                            ButtonDefaults.textButtonColors()
                        } else {
                            ButtonDefaults.textButtonColorsPrimary()
                        },
                    )
                }
            }
        }
    }
}

private fun LazyListScope.skillItems(
    skills: List<SkillItemUi>,
    section: String,
    title: Int,
    row: @Composable (SkillItemUi) -> Unit,
) {
    if (skills.isEmpty()) return
    item(key = section) {
        val label = stringResource(title)
        if (LocalUiStyle.current == AppearanceUiStyle.COUI) CouiSectionTitle(label) else SmallTitle(label)
    }
    itemsIndexed(skills, key = { _, skill -> "$section-${skill.id}" }, contentType = { _, _ -> section }) { index, skill ->
        EtaPreferenceGroupItem(isFirst = index == 0, isLast = index == skills.lastIndex) {
            row(skill)
        }
    }
}
