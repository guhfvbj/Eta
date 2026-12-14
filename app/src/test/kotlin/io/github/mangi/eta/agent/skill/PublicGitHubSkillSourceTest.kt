package io.github.mangi.eta.agent.skill

import java.io.File
import java.io.IOException
import java.nio.file.Files
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import io.github.mangi.eta.testing.PosixIntegrationTest
import org.junit.experimental.categories.Category
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicGitHubSkillSourceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `inspection pins ref to commit tree and filters candidates by prefix`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            when {
                request.url.encodedPath.endsWith("/commits/main") -> jsonResponse(
                    request,
                    commitJson(),
                )
                request.url.encodedPath.contains("/git/trees/$TREE_SHA") -> jsonResponse(
                    request,
                    JSONObject()
                        .put("truncated", false)
                        .put(
                            "tree",
                            JSONArray()
                                .put(treeEntry("SKILL.md"))
                                .put(treeEntry("skills/alpha/SKILL.md"))
                                .put(treeEntry("skills/beta/SKILL.md"))
                                .put(treeEntry("other/ignored/SKILL.md")),
                        ),
                )
                else -> error("unexpected URL ${request.url}")
            }
        }
        val source = PublicGitHubSkillSource(temporaryFolder.root, client)

        val inspection = source.inspect(
            GitHubSkillRepository("example", "skills", ref = "main", path = "skills"),
        )

        assertEquals(listOf("skills/alpha", "skills/beta"), inspection.candidates.map { it.path })
        assertEquals(COMMIT_SHA, inspection.commitSha)
        assertTrue(requests[1].url.queryParameter("recursive") == "1")
        assertTrue(requests[1].url.encodedPath.endsWith("/git/trees/$TREE_SHA"))
        requests.forEach { request -> assertNull(request.header("Authorization")) }
        source.close()
    }

    @Test
    fun `download uses fixed commit codeload host and deletes temporary archive`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            when (request.url.host) {
                "api.github.com" -> jsonResponse(request, commitJson())
                "codeload.github.com" -> response(
                    request = request,
                    body = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
                        .toResponseBody("application/zip".toMediaType()),
                )
                else -> error("unexpected host ${request.url.host}")
            }
        }
        val cacheDirectory = File(temporaryFolder.root, "skill-github").also { it.mkdirs() }
        val staleArchive = File(cacheDirectory, "eta-skill-github-stale.zip").also {
            it.writeBytes(byteArrayOf(1))
            it.setLastModified(System.currentTimeMillis() - 25L * 60 * 60 * 1_000)
        }
        val source = PublicGitHubSkillSource(temporaryFolder.root, client)
        lateinit var archiveFile: File

        source.downloadArchive(GitHubSkillRepository("example", "skills", ref = "main"))
            .use { archive ->
                archiveFile = archive.file
                assertTrue(archiveFile.isFile)
                assertEquals(COMMIT_SHA, archive.commitSha)
            }

        assertFalse(archiveFile.exists())
        assertFalse(staleArchive.exists())
        val download = requests.single { it.url.host == "codeload.github.com" }
        assertEquals("/$OWNER/$REPOSITORY/zip/$COMMIT_SHA", download.url.encodedPath)
        requests.forEach { request -> assertNull(request.header("Authorization")) }
        source.close()
    }

    @Test
    fun `api bearer token is normalized and resolved once across inspection and download`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            if (request.url.host == "codeload.github.com") {
                response(request, byteArrayOf(0x50, 0x4b, 0x03, 0x04).toResponseBody())
            } else {
                inspectionResponse(request)
            }
        }
        var tokenLookups = 0
        PublicGitHubSkillSource(temporaryFolder.root, client) {
            tokenLookups++
            "  bEaReR   $TOKEN  "
        }.use { source ->
            assertEquals(0, tokenLookups)
            assertEquals(COMMIT_SHA, source.listCurated().commitSha)
            source.downloadArchive(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main")).use { archive ->
                assertEquals(COMMIT_SHA, archive.commitSha)
            }
            assertEquals(1, tokenLookups)
        }

        val apiRequests = requests.filter { it.url.host == "api.github.com" }
        assertEquals(3, apiRequests.size)
        apiRequests.forEach { request -> assertEquals("Bearer $TOKEN", request.header("Authorization")) }
        assertNull(requests.single { it.url.host == "codeload.github.com" }.header("Authorization"))
    }

    @Test
    fun `blank and unsafe bearer tokens are ignored`() {
        val invalidTokens = listOf(
            "", "   ", "  bEaReR   ", "part\rrest", "part\nrest", "$TOKEN\r\n",
            "part\u0000rest", "part\u007frest", "part\u0085rest", "part\trest", "part\u00e9rest",
        )
        val client = fakeClient { request ->
            assertNull(request.header("Authorization"))
            inspectionResponse(request)
        }
        for (token in invalidTokens) {
            PublicGitHubSkillSource(temporaryFolder.root, client) { token }.use { source ->
                assertEquals(COMMIT_SHA, source.listCurated().commitSha)
            }
        }
    }

    @Test
    fun `token provider failure is cached as anonymous access`() {
        var tokenLookups = 0
        val client = fakeClient { request ->
            assertNull(request.header("Authorization"))
            inspectionResponse(request)
        }
        PublicGitHubSkillSource(temporaryFolder.root, client) {
            tokenLookups++
            error("Unable to read saved token")
        }.use { source ->
            assertEquals(COMMIT_SHA, source.listCurated().commitSha)
            assertEquals(1, tokenLookups)
        }
    }

    @Test
    fun `authenticated 401 retries the same request anonymously and discards the token`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            if (request.header("Authorization") != null) {
                statusResponse(request, 401)
            } else {
                inspectionResponse(request)
            }
        }
        var tokenLookups = 0
        PublicGitHubSkillSource(temporaryFolder.root, client) {
            tokenLookups++
            TOKEN
        }.use { source ->
            assertEquals(COMMIT_SHA, source.listCurated().commitSha)
            assertEquals(COMMIT_SHA, source.listCurated().commitSha)
            assertEquals(1, tokenLookups)
        }

        assertEquals(5, requests.size)
        assertEquals(requests[0].url, requests[1].url)
        assertEquals("Bearer $TOKEN", requests[0].header("Authorization"))
        requests.drop(1).forEach { request -> assertNull(request.header("Authorization")) }
    }

    @Test
    fun `failed anonymous retry reports its own HTTP error`() {
        for ((status, expectedCode) in errorCodes) {
            val authorizationHeaders = mutableListOf<String?>()
            val client = fakeClient { request ->
                val authorization = request.header("Authorization")
                authorizationHeaders += authorization
                statusResponse(request, if (authorization != null) 401 else status)
            }
            PublicGitHubSkillSource(temporaryFolder.root, client) { TOKEN }.use { source ->
                val failure = assertThrows(GitHubSkillSourceException::class.java) { source.listCurated() }
                assertEquals(expectedCode, failure.code)
                assertEquals(listOf("Bearer $TOKEN", null), authorizationHeaders)
            }
        }
    }

    @Test
    fun `authenticated errors other than 401 are not retried`() {
        for ((status, expectedCode) in errorCodes.filterKeys { it != 401 }) {
            val authorizationHeaders = mutableListOf<String?>()
            val client = fakeClient { request ->
                authorizationHeaders += request.header("Authorization")
                statusResponse(request, status)
            }
            PublicGitHubSkillSource(temporaryFolder.root, client) { TOKEN }.use { source ->
                val failure = assertThrows(GitHubSkillSourceException::class.java) { source.listCurated() }
                assertEquals(expectedCode, failure.code)
                assertEquals(listOf("Bearer $TOKEN"), authorizationHeaders)
            }
        }
    }

    @Test
    fun `codeload 401 uses the normal error path and preserves the api token`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            if (request.url.host == "codeload.github.com") statusResponse(request, 401)
            else inspectionResponse(request)
        }
        PublicGitHubSkillSource(temporaryFolder.root, client) { TOKEN }.use { source ->
            val failure = assertThrows(GitHubSkillSourceException::class.java) {
                source.downloadArchive(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main"))
            }
            assertEquals("GITHUB_REQUEST_FAILED", failure.code)
            assertEquals(COMMIT_SHA, source.listCurated().commitSha)
        }

        assertNull(requests.single { it.url.host == "codeload.github.com" }.header("Authorization"))
        assertEquals(
            listOf("Bearer $TOKEN", "Bearer $TOKEN", "Bearer $TOKEN"),
            requests.filter { it.url.host == "api.github.com" }.map { it.header("Authorization") },
        )
    }

    @Test
    fun `authenticated network failure does not retain a credential in its cause`() {
        val client = fakeClient { request ->
            throw IOException("Failed with ${request.header("Authorization")}")
        }
        PublicGitHubSkillSource(temporaryFolder.root, client) { TOKEN }.use { source ->
            val failure = assertThrows(GitHubSkillSourceException::class.java) { source.listCurated() }
            assertEquals("GITHUB_NETWORK_ERROR", failure.code)
            assertNull(failure.cause)
            assertFalse(failure.message.orEmpty().contains(TOKEN))
        }
    }

    @Test
    fun `redirects are rejected instead of following an untrusted host`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(302)
                .message("Found")
                .header("Location", "https://example.com/archive.zip")
                .body(ByteArray(0).toResponseBody())
                .build()
        }
        val source = PublicGitHubSkillSource(temporaryFolder.root, client) { TOKEN }

        val failure = assertThrows(GitHubSkillSourceException::class.java) {
            source.inspect(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main"))
        }

        assertEquals("GITHUB_REDIRECT_REJECTED", failure.code)
        assertEquals("api.github.com", requests.single().url.host)
        assertEquals("Bearer $TOKEN", requests.single().header("Authorization"))
        source.close()
    }

    @Test
    fun `download rejects a different commit for an already pinned sha`() {
        val source = PublicGitHubSkillSource(
            temporaryFolder.root,
            fakeClient { request -> jsonResponse(request, commitJson()) },
        )
        val pinned = "3".repeat(40)

        val failure = assertThrows(GitHubSkillSourceException::class.java) {
            source.downloadArchive(
                GitHubSkillRepository(OWNER, REPOSITORY, ref = pinned),
            )
        }

        assertEquals("GITHUB_COMMIT_MISMATCH", failure.code)
        source.close()
    }

    @Category(PosixIntegrationTest::class)
    @Test
    fun `download cache rejects directory symlink`() {
        val external = temporaryFolder.newFolder("external-cache")
        val cacheDirectory = File(temporaryFolder.root, "skill-github")
        try {
            Files.createSymbolicLink(cacheDirectory.toPath(), external.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }
        val source = PublicGitHubSkillSource(
            temporaryFolder.root,
            fakeClient { request -> jsonResponse(request, commitJson()) },
        )

        val failure = assertThrows(GitHubSkillSourceException::class.java) {
            source.downloadArchive(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main"))
        }

        assertEquals("CACHE_UNAVAILABLE", failure.code)
        assertTrue(external.listFiles().orEmpty().isEmpty())
        source.close()
    }

    private fun fakeClient(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()

    private fun inspectionResponse(request: Request): Response = when {
        request.url.encodedPath.endsWith("/commits/main") -> jsonResponse(request, commitJson())
        request.url.encodedPath.endsWith("/git/trees/$TREE_SHA") ->
            jsonResponse(request, JSONObject().put("tree", JSONArray()))
        else -> error("unexpected URL ${request.url}")
    }

    private fun statusResponse(request: Request, status: Int): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("Test response")
            .body(ByteArray(0).toResponseBody())
            .build()

    private fun commitJson(): JSONObject = JSONObject()
        .put("sha", COMMIT_SHA)
        .put(
            "commit",
            JSONObject().put("tree", JSONObject().put("sha", TREE_SHA)),
        )

    private fun treeEntry(path: String): JSONObject = JSONObject()
        .put("type", "blob")
        .put("path", path)

    private fun jsonResponse(request: Request, body: JSONObject): Response = response(
        request,
        body.toString().toResponseBody("application/json".toMediaType()),
    )

    private fun response(request: Request, body: okhttp3.ResponseBody): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()

    private companion object {
        const val OWNER = "example"
        const val REPOSITORY = "skills"
        const val COMMIT_SHA = "1111111111111111111111111111111111111111"
        const val TREE_SHA = "2222222222222222222222222222222222222222"
        const val TOKEN = "test-github-token"
        val errorCodes = mapOf(
            401 to "GITHUB_REQUEST_FAILED",
            403 to "GITHUB_RATE_LIMITED",
            404 to "GITHUB_NOT_FOUND",
            429 to "GITHUB_RATE_LIMITED",
            500 to "GITHUB_REQUEST_FAILED",
        )
    }
}
