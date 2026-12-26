package io.github.mangi.eta.ui.screens.remote

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import io.github.mangi.eta.agent.device.LocalNetworkPermission
import io.github.mangi.eta.agent.remote.RemoteDevice
import io.github.mangi.eta.agent.remote.RemoteDevices
import io.github.mangi.eta.agent.remote.RemoteFailure
import io.github.mangi.eta.agent.remote.RemoteInfo
import io.github.mangi.eta.agent.remote.probe
import io.github.mangi.eta.ui.app.rememberLocalNetworkPermissionRequest
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

// Keep the probe result across locale changes. Only the displayed label needs to change.
private sealed interface DeviceStatus {
    data class Online(val info: RemoteInfo) : DeviceStatus
    data class Unavailable(@StringRes val message: Int) : DeviceStatus
}

@Composable
internal fun RemoteDevicesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf(emptyList<RemoteDevice>()) }
    var version by remember { mutableIntStateOf(0) }
    var networkDenied by remember { mutableStateOf(false) }
    val requestNetwork = rememberLocalNetworkPermissionRequest { version++ }
    val status = remember { mutableStateMapOf<String, DeviceStatus>() }
    var editor by remember { mutableStateOf<RemoteDevice?>(null) }
    var removing by remember { mutableStateOf<RemoteDevice?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }

    fun update(old: RemoteDevice?, replacement: RemoteDevice?) {
        if (busy) return
        busy = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { RemoteDevices.update(context, old, replacement) }.isSuccess
            }
            busy = false
            if (saved) {
                editor = null
                removing = null
                version++
            } else Toast.makeText(context, R.string.remote_save_error, Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(lifecycle, version) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val saved = withContext(Dispatchers.IO) { runCatching { RemoteDevices.all(context) }.getOrNull() }
            error = saved == null
            devices = saved.orEmpty()
            status.clear()
            networkDenied = LocalNetworkPermission.accessState(context) == LocalNetworkPermission.AccessState.DENIED
            if (networkDenied) return@repeatOnLifecycle
            val slots = Semaphore(3)
            devices.filter { it.enabled }.forEach { device ->
                launch {
                    while (true) {
                        val result = slots.withPermit {
                            withContext(Dispatchers.IO) {
                                runCatching { coroutineScope { RemoteDevices.endpoint(context, device).probe() } }
                            }
                        }
                        ensureActive()
                        status[device.id] = result.fold(
                            onSuccess = { DeviceStatus.Online(it) },
                            onFailure = { failure ->
                                DeviceStatus.Unavailable(when ((failure as? RemoteFailure)?.code) {
                                    "KEY_MISSING" -> R.string.remote_missing_key
                                    "HOST_KEY_MISMATCH" -> R.string.remote_pin_error
                                    "AUTH_FAILED" -> R.string.remote_auth_error
                                    "LOCAL_ADDRESS" -> R.string.remote_same_device
                                    "ROOT_REQUIRED" -> R.string.remote_not_root
                                    else -> R.string.remote_offline
                                })
                            },
                        )
                        delay(30_000)
                    }
                }
            }
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.remote_title), onBack = onBack,
        overlay = {
            editor?.let { draft ->
                val original = devices.find { it.id == draft.id }
                DeviceEditor(draft, original == null, busy, { editor = null }) { update(original, it) }
            }
            removing?.let { device ->
                GlassDialog(
                    show = true, backdrop = currentGlassOverlayBackdrop(),
                    title = stringResource(R.string.action_remove),
                    summary = stringResource(R.string.remote_remove, device.name, device.id),
                    onDismissRequest = { removing = null },
                ) {
                    DialogActions(
                        confirmText = stringResource(R.string.action_remove), destructive = true,
                        confirmEnabled = !busy, onCancel = { removing = null }, onConfirm = { update(device, null) },
                    )
                }
            }
        },
    ) {
        item {
            Text(
                stringResource(if (error) R.string.remote_save_error else R.string.remote_setup),
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Card(Modifier.padding(horizontal = 12.dp)) {
                if (networkDenied) ArrowPreference(
                    title = stringResource(R.string.permission_local_network_title),
                    summary = stringResource(R.string.permission_local_network_denied),
                    onClick = requestNetwork,
                )
                ArrowPreference(
                    title = stringResource(R.string.remote_add), enabled = !busy && !error,
                    onClick = { editor = RemoteDevice(RemoteDevice.newId(), "", "", 22, "") },
                )
                ArrowPreference(title = stringResource(R.string.remote_refresh), onClick = { version++ })
            }
        }
        items(devices, key = { it.id }) { device ->
            val state = when {
                !device.enabled -> stringResource(R.string.remote_disabled)
                networkDenied -> stringResource(R.string.permission_local_network_denied)
                else -> when (val current = status[device.id]) {
                    is DeviceStatus.Online -> with(current.info) {
                        stringResource(R.string.remote_online, model, android, latencyMs)
                    }
                    is DeviceStatus.Unavailable -> stringResource(current.message)
                    null -> stringResource(R.string.remote_checking)
                }
            }
            SmallTitle("${device.host}:${device.port} · ${device.id}")
            Card(Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp)) {
                SwitchPreference(
                    title = device.name, summary = state, checked = device.enabled, enabled = !busy,
                    onCheckedChange = { update(device, device.copy(enabled = it)) },
                )
                ArrowPreference(
                    title = stringResource(R.string.remote_copy_key),
                    onClick = {
                        scope.launch {
                            val key = withContext(Dispatchers.IO) {
                                runCatching { RemoteDevices.authorizedKey(context, device) }.getOrNull()
                            }
                            if (key != null) {
                                context.getSystemService(ClipboardManager::class.java)
                                    ?.setPrimaryClip(ClipData.newPlainText("Eta SSH", key))
                                version++
                            } else Toast.makeText(context, R.string.remote_key_error, Toast.LENGTH_LONG).show()
                        }
                    },
                )
                ArrowPreference(
                    title = stringResource(R.string.action_edit),
                    summary = listOfNotNull(
                        stringResource(R.string.tool_remote_observe_screen),
                        if (device.control) stringResource(R.string.tool_remote_input) else null,
                        if (device.terminal) stringResource(R.string.tool_remote_terminal) else null,
                    ).joinToString(" · "),
                    onClick = { editor = device },
                )
                ArrowPreference(title = stringResource(R.string.action_remove), onClick = { removing = device })
            }
        }
    }
}

@Composable
private fun DeviceEditor(
    device: RemoteDevice,
    adding: Boolean,
    busy: Boolean,
    dismiss: () -> Unit,
    save: (RemoteDevice) -> Unit,
) {
    var draft by remember(device) { mutableStateOf(device) }
    var port by remember(device) { mutableStateOf(device.port.toString()) }
    val value = draft.copy(port = port.toIntOrNull() ?: 0)
    val valid = runCatching { value.validate() }.isSuccess
    GlassDialog(
        show = true, backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(if (adding) R.string.remote_add else R.string.action_edit),
        onDismissRequest = dismiss,
    ) {
        Column {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SettingsTextField(stringResource(R.string.remote_name), draft.name) { draft = draft.copy(name = it) }
                SettingsTextField(stringResource(R.string.remote_ip), draft.host) { draft = draft.copy(host = it) }
                SettingsTextField(stringResource(R.string.remote_port), port) { port = it }
                SettingsTextField(stringResource(R.string.remote_pin), draft.fingerprint, enabled = adding) {
                    draft = draft.copy(fingerprint = it)
                }
                Text(stringResource(R.string.remote_pin_hint), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                SwitchPreference(
                    title = stringResource(R.string.remote_control), checked = draft.control,
                    onCheckedChange = { draft = draft.copy(control = it) },
                )
                SwitchPreference(
                    title = stringResource(R.string.remote_shell), checked = draft.terminal,
                    summary = stringResource(R.string.remote_shell_hint),
                    onCheckedChange = { draft = draft.copy(terminal = it) },
                )
            }
            DialogActions(
                confirmText = stringResource(R.string.action_save), modifier = Modifier.padding(top = 12.dp),
                confirmEnabled = !busy && valid, onCancel = dismiss, onConfirm = { save(value) },
            )
        }
    }
}
