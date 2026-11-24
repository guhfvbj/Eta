package io.github.mangi.eta.ui.app

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import io.github.mangi.eta.config.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

@Composable
internal fun <T : Any> rememberLocalAgentSetting(key: String, read: (SharedPreferences) -> T): State<T?> {
    val readLatest by rememberUpdatedState(read)
    return produceState<T?>(null, key) {
        val preferences = Prefs.localAgentPreferences() ?: return@produceState
        callbackFlow {
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
                if (changed == null || changed == key) trySend(Unit)
            }
            preferences.registerOnSharedPreferenceChangeListener(listener)
            trySend(Unit)
            awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
        }.buffer(Channel.CONFLATED).flowOn(Dispatchers.IO).collect {
            value = withContext(Dispatchers.IO) { readLatest(preferences) }
        }
    }
}
