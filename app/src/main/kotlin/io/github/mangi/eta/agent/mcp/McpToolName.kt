package io.github.mangi.eta.agent.mcp

internal data class McpToolName(val server: String, val operation: String, private val legacy: Boolean = false) {
    fun displayName(): String = "${server.takeUnless { legacy && opaqueServer.matches(it) }?.replace('_', ' ') ?: "MCP"} · " +
        operation.replace('_', ' ')

    companion object {
        private val suffix = Regex("_[0-9a-f]{6,8}(?:__[0-9]+)?$")
        private val legacyName = Regex("""^mcp_(.+?)_(.+?)_[0-9a-f]{4,8}$""", RegexOption.IGNORE_CASE)
        private val opaqueServer = Regex("[0-9a-f]{8}", RegexOption.IGNORE_CASE)

        fun parse(name: String): McpToolName? {
            if (name.startsWith("mcp__", ignoreCase = true)) {
                val body = name.drop(5)
                val server = body.substringBefore("__")
                val operation = body.substringAfter("__", "")
                if (server.isEmpty() || operation.isEmpty()) return null
                return McpToolName(server, operation.replace(suffix, "").ifEmpty { operation })
            }
            val (server, operation) = legacyName.matchEntire(name)?.destructured ?: return null
            return McpToolName(server, operation, legacy = true)
        }
    }
}
