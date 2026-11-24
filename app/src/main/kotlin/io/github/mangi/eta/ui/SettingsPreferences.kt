package io.github.mangi.eta.ui

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.libxposed.service.XposedService
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.eta.config.PowerAssistantTarget
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.app.EnhancementSettingsHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

internal data class SettingsPermissions(
    val overlayGranted: Boolean,
    val accessibilityGranted: Boolean,
    val protectionEnabled: Boolean,
)

internal fun readSettingsPermissions(context: Context) = SettingsPermissions(
    overlayGranted = Settings.canDrawOverlays(context),
    accessibilityGranted = isAgentAccessibilityEnabled(context),
    protectionEnabled = AccessibilityProtectionClient.isEnabled(context),
)

internal data class SettingsPreferences(
    val local: SharedPreferences?,
    val remote: SharedPreferences?,
    val hasConnected: Boolean,
    val hasUsedSystemizer: Boolean,
    val powerTarget: PowerAssistantTarget,
    val booleans: Map<String, Boolean>,
)

@Composable
internal fun rememberSettingsPreferences(history: EnhancementSettingsHistory): SettingsPreferences? {
    val owner = LocalLifecycleOwner.current
    return produceState<SettingsPreferences?>(null, owner, history) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            callbackFlow {
                val listener = object : EtaApp.ServiceStateListener {
                    override fun onServiceStateChanged(service: XposedService?) {
                        trySend(service)
                    }
                }
                EtaApp.addServiceStateListener(listener, notifyImmediately = true)
                awaitClose { EtaApp.removeServiceStateListener(listener) }
            }.buffer(Channel.CONFLATED).collectLatest { service ->
                if (service == null) value = value?.copy(remote = null)
                withContext(Dispatchers.IO) {
                    val remote = Prefs.remotePreferencesForUi(service)
                    val local = Prefs.localAgentPreferences()
                    Prefs.reconcileAgentPreferences(service)
                    if (remote != null) history.captureConnected(remote)
                    RuntimeConfigRepository.ensureDefaults(service)
                    callbackFlow {
                        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                            if (key == null || key in Prefs.Keys.BOOLEAN_DEFAULTS ||
                                key == Prefs.Keys.POWER_KEY_ASSISTANT_TARGET
                            ) trySend(Unit)
                        }
                        local?.registerOnSharedPreferenceChangeListener(listener)
                        remote?.registerOnSharedPreferenceChangeListener(listener)
                        trySend(Unit)
                        awaitClose {
                            remote?.unregisterOnSharedPreferenceChangeListener(listener)
                            local?.unregisterOnSharedPreferenceChangeListener(listener)
                        }
                    }.buffer(Channel.CONFLATED).collect {
                        val snapshot = SettingsPreferences(
                            local = local,
                            remote = remote,
                            hasConnected = history.hasConnected,
                            hasUsedSystemizer = history.hasUsedSystemizer,
                            powerTarget = remote?.let(Prefs::powerAssistantTarget) ?: history.powerTarget(),
                            booleans = Prefs.Keys.BOOLEAN_DEFAULTS.mapValues { (key, default) ->
                                if (key in Prefs.Keys.LOCAL_AGENT_KEYS) {
                                    local?.getBoolean(key, default) ?: default
                                } else {
                                    remote?.getBoolean(key, default) ?: history.checked(key, default)
                                }
                            },
                        )
                        withContext(Dispatchers.Main) { value = snapshot }
                    }
                }
            }
        }
    }.value
}

internal fun showSettingsWriteFailure(context: Context) {
    Toast.makeText(context.applicationContext, R.string.settings_write_failed, Toast.LENGTH_SHORT).show()
}
