package io.github.mangi.eta.ui.app

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.ui.model.AgentMemoryUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.OpenVikingLocalStatus
import io.github.mangi.eta.data.repository.OpenVikingCredentialState
import io.github.mangi.eta.data.repository.OpenVikingSecretStore
import io.github.mangi.eta.data.repository.OpenVikingSettingsRepository
import io.github.mangi.eta.ui.screens.memory.openVikingSummaryText

/** 记忆页的读取、编辑与保存状态；与会话和 Agent run 无共享状态。 */
internal class AgentMemoryStore(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    private var hasLoadedOnce = false
    private var refreshJob: Job? = null
    private var draftSizeJob: Job? = null

    var memoryState by mutableStateOf(AgentMemoryUiState())
        private set

    suspend fun observeOpenViking() {
        try {
            combine(OpenVikingSettingsRepository.settingsFlow(), SettingsDataStore.settingsFlow()) { settings, general ->
                settings to general.memoryEnabled
            }.distinctUntilChanged().collectLatest { (settings, parentEnabled) ->
                val (available, connection) = withContext(Dispatchers.IO) {
                    val available = settings.enabled &&
                        OpenVikingSecretStore(appContext).credential(settings.secretRevision) is OpenVikingCredentialState.Available
                    val connection = runCatching { settings.validate(); settings.connectionId() }.getOrNull()
                    available to connection
                }
                val active = parentEnabled && settings.enabled && available && connection != null
                fun publishStatus(status: OpenVikingLocalStatus) {
                    memoryState = memoryState.copy(
                        openVikingSummary = openVikingSummaryText(appContext, settings, status, available, parentEnabled),
                        openVikingActive = active,
                    )
                }
                publishStatus(OpenVikingLocalStatus())
                if (active) {
                    flow {
                        OpenVikingSettingsRepository.statusFlow(appContext, connection).collect { emit(it) }
                    }.flowOn(Dispatchers.IO).collect(::publishStatus)
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // Keep the local editor usable if the optional status store cannot load.
        }
    }

    fun refreshMemory() {
        if (memoryState.isSaving) return
        refreshJob?.cancel()
        if (!hasLoadedOnce) {
            memoryState = memoryState.copy(isLoading = true, notice = null)
        }
        refreshJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val snapshot = AgentMemoryRepository.snapshot()
                val enabled = AgentMemoryRepository.isEnabled()
                val contextWindow = RuntimeConfigRepository.currentRuntimeConfig()?.contextWindow
                Triple(snapshot, enabled, AgentMemoryContextBuilder.coreBudgetChars(contextWindow))
            }.fold(
                onSuccess = { (snapshot, enabled, coreBudget) ->
                    withContext(Dispatchers.Main) {
                        val keepDraft = hasLoadedOnce && memoryState.hasUnsavedChanges
                        val nextDraft = if (keepDraft) memoryState.draft else snapshot.content
                        val nextBytes = if (keepDraft) memoryState.draftBytes else snapshot.byteSize
                        hasLoadedOnce = true
                        memoryState = memoryState.copy(
                            enabled = enabled,
                            isLoading = false,
                            draft = nextDraft,
                            savedContent = snapshot.content,
                            draftBytes = nextBytes,
                            draftSizePending = keepDraft && memoryState.draftSizePending,
                            coreBudgetChars = coreBudget,
                        )
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_ui_load_failed") {
                        "Agent memory UI load failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        memoryState = memoryState.copy(
                            isLoading = false,
                            notice = appContext.getString(R.string.state_ui_failed_to_read_memory_please_try_again_later_caeaa6),
                        )
                    }
                },
            )
        }
    }

    fun updateMemoryDraft(content: String) {
        if (memoryState.isLoading || content == memoryState.draft) return
        draftSizeJob?.cancel()
        memoryState = memoryState.copy(draft = content, draftSizePending = true, notice = null)
        draftSizeJob = scope.launch {
            val bytes = withContext(Dispatchers.Default) { content.toByteArray(Charsets.UTF_8).size }
            memoryState = memoryState.copy(draftBytes = bytes, draftSizePending = false)
        }
    }

    fun setMemoryEnabled(enabled: Boolean) {
        refreshJob?.cancel()
        scope.launch(Dispatchers.IO) {
            runCatching { AgentMemoryRepository.setEnabled(enabled) }
                .fold(
                    onSuccess = {
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(enabled = enabled, notice = null)
                        }
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_memory_toggle_failed") {
                            "Agent memory setting update failed: type=${throwable.safeLogType()}"
                        }
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(notice = appContext.getString(R.string.state_ui_memory_switch_failed_to_save_83b5d6))
                        }
                    },
                )
        }
    }

    fun saveMemory() {
        if (!memoryState.canSave) return
        refreshJob?.cancel()
        val target = memoryState.draft
        memoryState = memoryState.copy(isSaving = true, notice = null)
        scope.launch(Dispatchers.IO) {
            runCatching { AgentMemoryRepository.replaceAll(target) }
                .fold(
                    onSuccess = { snapshot ->
                        io.github.mangi.eta.agent.automation.AgentTaskScheduler.publish(
                            appContext, "memory_updated", snapshot.revision,
                        )
                        withContext(Dispatchers.Main) {
                            val sameDraft = memoryState.draft == target
                            memoryState = memoryState.copy(
                                isSaving = false,
                                savedContent = snapshot.content,
                                draft = if (sameDraft) {
                                    snapshot.content
                                } else {
                                    memoryState.draft
                                },
                                draftBytes = if (sameDraft) snapshot.byteSize else memoryState.draftBytes,
                                notice = appContext.getString(R.string.state_ui_memory_saved_a2c61c),
                            )
                        }
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_memory_ui_save_failed") {
                            "Agent memory UI save failed: type=${throwable.safeLogType()}"
                        }
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(
                                isSaving = false,
                                notice = throwable.message ?: appContext.getString(R.string.state_ui_memory_save_failed_1f501e),
                            )
                        }
                    },
                )
        }
    }

    fun clearMemory() {
        if (memoryState.isLoading || memoryState.isSaving) return
        refreshJob?.cancel()
        memoryState = memoryState.copy(isSaving = true, notice = null)
        scope.launch(Dispatchers.IO) {
            runCatching { AgentMemoryRepository.replaceAll("") }
                .fold(
                    onSuccess = {
                        withContext(Dispatchers.Main) {
                            draftSizeJob?.cancel()
                            memoryState = memoryState.copy(
                                isSaving = false,
                                draft = "",
                                savedContent = "",
                                draftBytes = 0,
                                draftSizePending = false,
                                notice = appContext.getString(R.string.state_ui_memory_cleared_b415bb),
                            )
                        }
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_memory_ui_clear_failed") {
                            "Agent memory UI clear failed: type=${throwable.safeLogType()}"
                        }
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(
                                isSaving = false,
                                notice = throwable.message ?: appContext.getString(R.string.state_ui_memory_clearing_failed_7f0aba),
                            )
                        }
                    },
                )
        }
    }

    fun dismissMemoryNotice() {
        memoryState = memoryState.copy(notice = null)
    }
}
