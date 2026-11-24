package io.github.mangi.eta.agent.prompt

/** IDs are shared by the editor, persisted overrides, and request snapshots. */
internal enum class SystemPromptSegment(val id: String, val dynamic: Boolean = false) {
    BASE("base"),
    MODEL_IDENTITY("model_identity", dynamic = true),
    CORE("core"),
    ROOT_ACCESS("root_access", dynamic = true),
    GUI_SCREEN("gui_screen"),
    TERMINAL("terminal", dynamic = true),
    TERMINAL_ENV("terminal_env", dynamic = true),
    HOSTED_WEB_SEARCH("hosted_web_search"),
    WEB("web"),
    SUBAGENT("subagent"),
    MEMORY("memory"),
    MEMORY_SNAPSHOT("memory_snapshot", dynamic = true),
    OPENVIKING("openviking"),
    SKILLS_CATALOG("skills_catalog", dynamic = true),
    SKILLS("skills"),
    DEFERRED_TOOLS("deferred_tools", dynamic = true),
    OPENVIKING_IDENTITY("openviking_identity", dynamic = true),
    OPENVIKING_SOUL("openviking_soul", dynamic = true),
}

internal data class SystemPromptDefault(val segment: SystemPromptSegment, val text: String) {
    fun updateOverride(overrides: Map<String, String>, value: String?): Map<String, String> =
        if (value == null) overrides - segment.id else overrides + (segment.id to value)
}
