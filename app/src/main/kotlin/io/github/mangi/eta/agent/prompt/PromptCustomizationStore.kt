package io.github.mangi.eta.agent.prompt

import android.content.SharedPreferences
import io.github.mangi.eta.config.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 自定义提示词的持久化。
 *
 * 存在 App 私有的 Agent 配置里（[Prefs.localAgentPreferences]），不经过 Hook 进程，
 * 也不读取任何外部目录；外部写入的配置文件永远不会被这里当成提示词。
 */
internal object PromptCustomizationStore {
    private const val KEY = "agent_prompt_customization_json"

    private val changes = MutableStateFlow(0L)
    val updates = changes.asStateFlow()

    private var cachedRaw: String? = null

    private var cachedValue: PromptCustomization = PromptCustomization()

    @Synchronized
    fun load(): PromptCustomization {
        val preferences = Prefs.localAgentPreferences() ?: return PromptCustomization()
        val raw = runCatching { preferences.getString(KEY, null) }.getOrNull()
        if (raw == cachedRaw) return cachedValue
        val value = PromptCustomization.decode(raw)
        cachedRaw = raw
        cachedValue = value
        return value
    }

    @Synchronized
    fun save(value: PromptCustomization, editPreferences: SharedPreferences.Editor.() -> Unit = {}): Boolean {
        val preferences = Prefs.localAgentPreferences() ?: return false
        val raw = value.toJson().toString()
        val written = runCatching { preferences.edit().putString(KEY, raw).apply(editPreferences).commit() }.getOrDefault(false)
        if (written) {
            cachedRaw = raw
            cachedValue = value
            changes.value++
        }
        return written
    }
}
