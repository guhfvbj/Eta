package io.github.mangi.eta.ui.screens.tools

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.tool.AgentToolRecipeStore
import io.github.mangi.eta.agent.tool.ToolRecipe
import io.github.mangi.eta.agent.tool.ToolRecipeShareFormat
import io.github.mangi.eta.ui.components.EtaActionPreference
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreferenceDivider
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaScaffoldPage
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ToolRecipesScreen(onEdit: (String) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val store = remember(context) { AgentToolRecipeStore.get(context) }
    var recipes by remember { mutableStateOf<List<ToolRecipe>?>(null) }
    var working by remember { mutableStateOf(false) }
    LaunchedEffect(owner, store) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            store.changes.collect { recipes = withContext(Dispatchers.IO) { store.all() } }
        }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            working = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val raw = checkNotNull(context.contentResolver.openInputStream(uri)).use {
                        it.readNBytes(ToolRecipeShareFormat.MAX_PAYLOAD_CHARS * 4 + 1).toString(Charsets.UTF_8)
                    }
                    store.importShared(raw)
                }
            }
            working = false
            result.fold(
                onSuccess = { recipeToast(context, context.getString(R.string.recipe_imported, it)) },
                onFailure = { recipeToast(context, it.message ?: context.getString(R.string.recipe_import_failed)) },
            )
        }
    }
    val visibleRecipes = recipes.orEmpty()
    val rootRecipes = remember(visibleRecipes) { store.rootDependentRecipes(visibleRecipes) }
    EtaScaffoldPage(title = stringResource(R.string.route_tool_recipes), onBack = onBack) {
        item("import") {
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                EtaActionPreference(
                    title = stringResource(R.string.recipe_import),
                    summary = stringResource(R.string.recipe_import_summary),
                    enabled = !working,
                    onClick = { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                )
            }
        }
        if (recipes != null && visibleRecipes.isEmpty()) {
            item("empty") {
                EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    EtaActionPreference(
                        title = stringResource(R.string.recipe_empty_title),
                        summary = stringResource(R.string.recipe_empty_summary),
                    )
                }
            }
        }
        items(visibleRecipes, key = { it.name }) { recipe ->
            EtaPreferenceGroup(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                EtaArrowPreference(
                    title = recipe.name,
                    summary = recipe.description,
                    onClick = { onEdit(recipe.name) },
                )
                EtaPreferenceDivider()
                EtaSwitchPreference(
                    title = stringResource(R.string.recipe_enable),
                    summary = if (recipe.name in rootRecipes) stringResource(R.string.recipe_state_root) else null,
                    checked = recipe.enabled,
                    enabled = !working,
                    onCheckedChange = { enabled ->
                        working = true
                        scope.launch {
                            val updated = withContext(Dispatchers.IO) { store.setEnabled(recipe.name, enabled) }
                            working = false
                            if (updated == null) recipeToast(context, context.getString(R.string.recipe_toggle_failed))
                        }
                    },
                )
            }
        }
    }
}

internal fun recipeToast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
