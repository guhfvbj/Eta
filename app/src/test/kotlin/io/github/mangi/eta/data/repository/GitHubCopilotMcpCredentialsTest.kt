package io.github.mangi.eta.data.repository

import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpServerSetting
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GitHubCopilotMcpCredentialsTest {
    @Test
    fun `official endpoint accepts a case-insensitive host and default port`() = runBlocking {
        val urls = listOf(
            "https://api.githubcopilot.com/mcp/",
            "https://api.githubcopilot.com/mcp",
            "HTTPS://API.GitHubCopilot.Com:443/mcp///",
        )
        for (url in urls) {
            val token = findGitHubCopilotMcpBearerToken({ listOf(server("official", url = url)) }) { id ->
                assertEquals("official", id)
                "  bEaReR   $TOKEN  "
            }
            assertEquals(url, TOKEN, token)
        }
    }

    @Test
    fun `unrelated endpoints and non bearer configurations never read a secret`() = runBlocking {
        val urls = listOf(
            "http://api.githubcopilot.com/mcp/",
            "https://api.githubcopilot.com.evil.com/mcp/",
            "https://example.com/mcp/",
            "https://evil.com/https://api.githubcopilot.com/mcp/",
            "https://api.githubcopilot.com/other/",
            "https://api.githubcopilot.com/mcp/other/",
            "https://api.githubcopilot.com/mcp%2f",
            "https://api.githubcopilot.com:8443/mcp/",
            "https://user:pass@api.githubcopilot.com/mcp/",
            "https://@api.githubcopilot.com/mcp/",
            "https://api.githubcopilot.com:invalid/mcp/",
            "not a url",
        )
        val servers = urls.mapIndexed { index, url -> server("server-$index", url = url) } +
            server("anonymous", authorizationType = McpAuthorizationType.NONE)

        val lookups = mutableListOf<String>()
        val token = findGitHubCopilotMcpBearerToken({ servers }) { id ->
            lookups += id
            TOKEN
        }

        assertNull(token)
        assertEquals(emptyList<String>(), lookups)
    }

    @Test
    fun `enabled candidates are ordered by sort order then id before disabled candidates`() = runBlocking {
        val servers = listOf(
            server("disabled", enabled = false, sortOrder = 0),
            server("later", sortOrder = 3),
            server("tied-b", sortOrder = 2),
            server("tied-a", sortOrder = 2),
            server("first-blank", sortOrder = 1),
        )
        val lookups = mutableListOf<String>()
        val token = findGitHubCopilotMcpBearerToken({ servers }) { id ->
            lookups += id
            if (id == "first-blank") "   " else "token-$id"
        }

        assertEquals("token-tied-a", token)
        assertEquals(listOf("first-blank", "tied-a"), lookups)
    }

    @Test
    fun `disabled candidate supplies token when earlier secrets are missing or unsafe`() = runBlocking {
        val servers = listOf(
            server("disabled-valid", enabled = false, sortOrder = 2),
            server("enabled-unsafe", sortOrder = 1),
            server("disabled-blank", enabled = false, sortOrder = 1),
            server("enabled-missing", sortOrder = 0),
        )
        val lookups = mutableListOf<String>()
        val token = findGitHubCopilotMcpBearerToken({ servers }) { id ->
            lookups += id
            when (id) {
                "enabled-missing" -> null
                "enabled-unsafe" -> "$TOKEN\r\n"
                "disabled-blank" -> "Bearer "
                "disabled-valid" -> TOKEN
                else -> error("Unexpected server $id")
            }
        }

        assertEquals(TOKEN, token)
        assertEquals(listOf("enabled-missing", "enabled-unsafe", "disabled-blank", "disabled-valid"), lookups)
    }

    @Test
    fun `repository and secret lookup failures yield anonymous access`() = runBlocking {
        assertNull(
            findGitHubCopilotMcpBearerToken({ throw IOException("Repository unavailable") }) {
                throw AssertionError("Secret lookup should not run")
            },
        )
        assertNull(
            findGitHubCopilotMcpBearerToken({ listOf(server("official")) }) {
                throw IOException("Secret unavailable")
            },
        )
    }

    private fun server(
        id: String,
        url: String = "https://api.githubcopilot.com/mcp/",
        enabled: Boolean = true,
        sortOrder: Int = 0,
        authorizationType: String = McpAuthorizationType.BEARER,
    ): McpServerSetting = McpServerSetting(
        id = id,
        name = id,
        url = url,
        enabled = enabled,
        authorizationType = authorizationType,
        sortOrder = sortOrder,
    )

    private companion object {
        const val TOKEN = "test-github-token"
    }
}
