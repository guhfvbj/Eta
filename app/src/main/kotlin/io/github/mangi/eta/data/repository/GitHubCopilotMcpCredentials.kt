package io.github.mangi.eta.data.repository

import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpServerSetting
import java.net.URI
import java.net.URISyntaxException
import kotlinx.coroutines.CancellationException

internal suspend fun findGitHubCopilotMcpBearerToken(
    loadServers: suspend () -> List<McpServerSetting>,
    loadBearerToken: (String) -> String?,
): String? = try {
    loadServers()
        .filter { server ->
            server.authorizationType == McpAuthorizationType.BEARER && isGitHubCopilotMcpEndpoint(server.url)
        }
        .sortedWith(
            compareByDescending(McpServerSetting::enabled)
                .thenBy(McpServerSetting::sortOrder)
                .thenBy(McpServerSetting::id),
        )
        .firstNotNullOfOrNull { normalizeGitHubBearerToken(loadBearerToken(it.id)) }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

internal fun normalizeGitHubBearerToken(value: String?): String? {
    if (value == null || value.any { it.isISOControl() }) return null
    val prefix = "Bearer "
    val trimmed = value.trimStart()
    val token = if (trimmed.startsWith(prefix, ignoreCase = true)) {
        trimmed.substring(prefix.length).trim()
    } else {
        trimmed.trimEnd()
    }
    // Bearer tokens must fit in a single printable ASCII header value without whitespace.
    return token.takeIf { it.isNotEmpty() && it.all { char -> char in '!'..'~' } }
}

private fun isGitHubCopilotMcpEndpoint(value: String): Boolean {
    val url = try {
        URI(value.trim())
    } catch (_: URISyntaxException) {
        return false
    }
    return url.scheme.equals("https", ignoreCase = true) &&
        url.host.equals("api.githubcopilot.com", ignoreCase = true) &&
        url.rawUserInfo == null &&
        (url.port == -1 || url.port == 443) &&
        url.rawPath.orEmpty().trimEnd('/') == "/mcp"
}
