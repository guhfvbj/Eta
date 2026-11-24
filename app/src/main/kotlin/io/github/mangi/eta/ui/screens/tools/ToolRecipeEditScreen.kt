package io.github.mangi.eta.ui.screens.tools

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.tool.AgentToolRecipeStore
import io.github.mangi.eta.agent.tool.ToolRecipe
import io.github.mangi.eta.agent.tool.ToolRecipeConstants
import io.github.mangi.eta.agent.tool.ToolRecipeExport
import io.github.mangi.eta.agent.tool.ToolRecipeShareFormat
import io.github.mangi.eta.ui.components.EtaActionPreference
import io.github.mangi.eta.ui.components.EtaActionTone
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaPreferenceGroupTitle
import io.github.mangi.eta.ui.components.EtaScaffoldPage
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.coui.CouiConfirmDialog
import io.github.mangi.eta.ui.components.coui.CouiTextField
import io.github.mangi.eta.data.model.AppearanceUiStyle
import io.github.mangi.eta.ui.app.LocalUiStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun ToolRecipeEditScreen(name: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { AgentToolRecipeStore.get(context) }
    var recipe by remember(name) { mutableStateOf<ToolRecipe?>(null) }
    var loaded by remember(name) { mutableStateOf(false) }
    var draftName by rememberSaveable(name) { mutableStateOf(name) }
    var draftDescription by rememberSaveable(name) { mutableStateOf<String?>(null) }
    var showDelete by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var pendingExport by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(name, store) {
        recipe = withContext(Dispatchers.IO) { store.find(name) }
        if (draftDescription == null) draftDescription = recipe?.description
        loaded = true
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val payload = pendingExport
        pendingExport = null
        if (uri != null && payload != null) scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(payload.toByteArray()) }
                }.isSuccess
            }
            recipeToast(context, if (saved) context.getString(R.string.recipe_exported, name)
                else context.getString(R.string.recipe_export_failed))
        }
    }
    val current = recipe
    val pageModifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
    EtaScaffoldPage(title = stringResource(R.string.recipe_edit_title, name), onBack = onBack) {
        if (current == null) {
            if (loaded) item("missing") {
                EtaPreferenceGroup(modifier = pageModifier) {
                    EtaActionPreference(title = stringResource(R.string.recipe_not_found))
                }
            }
            return@EtaScaffoldPage
        }
        item("fields") {
            EtaPreferenceGroup(modifier = pageModifier) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    RecipeTextField(stringResource(R.string.recipe_name), draftName, true) {
                        draftName = it.take(40)
                    }
                    RecipeTextField(stringResource(R.string.recipe_description), draftDescription.orEmpty(), false) {
                        draftDescription = it.take(ToolRecipeConstants.MAX_DESCRIPTION_LENGTH)
                    }
                }
                EtaActionPreference(
                    title = stringResource(R.string.recipe_model_name),
                    summary = ToolRecipeConstants.TOOL_PREFIX + draftName.trim(),
                )
                EtaPreferenceDivider()
                EtaActionPreference(
                    title = stringResource(R.string.action_save),
                    enabled = !working && draftName.isNotBlank() && !draftDescription.isNullOrBlank(),
                    onClick = {
                        working = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                val latest = store.find(name) ?: current
                                store.rename(name, latest.copy(name = draftName.trim(),
                                    description = draftDescription.orEmpty().trim()))
                            }
                            working = false
                            when (result) {
                                is AgentToolRecipeStore.SaveResult.Ok -> {
                                    recipeToast(context, context.getString(R.string.recipe_saved, result.recipe.name))
                                    onBack()
                                }
                                is AgentToolRecipeStore.SaveResult.Failed -> recipeToast(context, result.message)
                            }
                        }
                    },
                )
            }
        }
        item("parameters") {
            val count = current.parameters.optJSONObject("properties")?.length() ?: 0
            EtaPreferenceGroupTitle(stringResource(R.string.recipe_params_section, count))
            RecipeJson(current.parameters.toString(2), pageModifier)
        }
        item("steps") {
            EtaPreferenceGroupTitle(stringResource(R.string.recipe_steps_section, current.steps.size))
            RecipeJson(ToolRecipeExport.stepsOf(current).toString(2), pageModifier)
        }
        item("actions") {
            EtaPreferenceGroup(modifier = pageModifier) {
                fun export(usePayload: (String) -> Unit) {
                    scope.launch {
                        val payload = withContext(Dispatchers.IO) { runCatching {
                            val all = store.all().associateBy { it.name }
                            val included = linkedMapOf(current.name to current)
                            val pending = ArrayDeque(current.composedRecipes)
                            while (pending.isNotEmpty()) {
                                val dependency = pending.removeFirst()
                                if (dependency in included) continue
                                val entry = requireNotNull(all[dependency]) { dependency }
                                included[dependency] = entry
                                pending.addAll(entry.composedRecipes)
                            }
                            ToolRecipeShareFormat.encode(included.values.toList())
                        } }
                        payload.fold(usePayload) {
                            recipeToast(context, context.getString(R.string.recipe_export_failed))
                        }
                    }
                }
                EtaActionPreference(
                    title = stringResource(R.string.recipe_share_one),
                    onClick = {
                        export { payload ->
                            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, payload)
                            context.startActivity(Intent.createChooser(send, null))
                        }
                    },
                )
                EtaPreferenceDivider()
                EtaActionPreference(
                    title = stringResource(R.string.recipe_export),
                    onClick = {
                        export { payload ->
                            pendingExport = payload
                            exporter.launch("${current.name}.${ToolRecipeShareFormat.FILE_SUFFIX}")
                        }
                    },
                )
                EtaPreferenceDivider()
                EtaActionPreference(
                    title = stringResource(R.string.recipe_delete_one),
                    tone = EtaActionTone.Danger,
                    enabled = !working,
                    onClick = { showDelete = true },
                )
            }
        }
    }
    val deleteRecipe: () -> Unit = {
        showDelete = false
        working = true
        scope.launch {
            val deleted = withContext(Dispatchers.IO) { store.delete(name) }
            working = false
            if (deleted) onBack() else recipeToast(context, context.getString(R.string.recipe_delete_failed))
        }
    }
    val title = stringResource(R.string.recipe_delete_title)
    val message = stringResource(R.string.recipe_delete_confirm, name)
    val confirm = stringResource(R.string.action_delete)
    if (LocalUiStyle.current == AppearanceUiStyle.COUI) {
        CouiConfirmDialog(
            visible = showDelete, title = title, message = message, confirmText = confirm,
            onConfirm = deleteRecipe, onDismissRequest = { showDelete = false }, destructive = true,
        )
    } else {
        WindowDialog(show = showDelete, title = title, onDismissRequest = { showDelete = false }) {
            Text(message, modifier = Modifier.padding(bottom = 16.dp))
            MiuixDialogActions(confirm, { showDelete = false }, deleteRecipe, destructive = true)
        }
    }
}

@Composable
private fun RecipeTextField(label: String, value: String, singleLine: Boolean, onChange: (String) -> Unit) {
    if (LocalUiStyle.current == AppearanceUiStyle.COUI) {
        CouiTextField(label = label, value = value, onValueChange = onChange, singleLine = singleLine)
    } else {
        TextField(label = label, value = value, onValueChange = onChange, singleLine = singleLine,
            modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun RecipeJson(json: String, modifier: Modifier) {
    EtaPreferenceGroup(modifier = modifier) {
        SelectionContainer {
            Text(json, style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.padding(12.dp))
        }
    }
}
