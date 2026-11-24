package io.github.mangi.eta.ui.screens.prompts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mangi.eta.agent.prompt.PromptCustomization
import io.github.mangi.eta.agent.prompt.PromptCustomizationStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Fast local reads provide content immediately and can refresh while the page is retained. */
@Composable
internal fun <T> rememberPromptPageData(vararg keys: Any?, load: () -> T): T {
    var data by remember(*keys) { mutableStateOf(load()) }
    PromptResumeEffect(*keys) { data = load() }
    return data
}

@Composable
internal fun rememberSavedPromptCustomization(): PromptCustomization {
    val updates by PromptCustomizationStore.updates.collectAsState()
    return rememberPromptPageData(updates, load = PromptCustomizationStore::load)
}

@Composable
internal fun PromptResumeEffect(vararg keys: Any?, refresh: suspend () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val latestRefresh by rememberUpdatedState(refresh)
    LaunchedEffect(owner, *keys) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { latestRefresh() }
    }
}

/** File reads run off the UI thread and retain the last result during refresh. */
@Composable
internal fun <T> rememberPromptFileData(
    initial: T,
    vararg keys: Any?,
    load: () -> T,
): T {
    var data by remember(*keys) { mutableStateOf(initial) }
    PromptResumeEffect(*keys) { data = withContext(Dispatchers.IO) { load() } }
    return data
}
