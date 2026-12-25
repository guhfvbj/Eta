package io.github.mangi.eta.agent.skill

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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

        assertEquals(4, requests.size) // second inspection reuses the immutable tree
        assertEquals(requests[0].url, requests[1].url)
        assertEquals("Bearer $TOKEN", requests[0].header("Authorization"))
        requests.drop(1).forEach { request -> assertNull(request.header("Authorization")) }
    }

    @Test
    fun `authenticated quota errors retry anonymously and preserve the public git fallback`() {
        for (status in listOf(403, 429)) {
            val requests = mutableListOf<Request>()
            val client = fakeClient { request ->
                requests += request
                when (request.url.host) {
                    "api.github.com" -> rateLimitedResponse(request, code = status)
                    "github.com" -> response(request, gitRefsAdvertisement(
                        COMMIT_SHA, "main", listOf("refs/heads/main" to COMMIT_SHA),
                    ).toResponseBody())
                    "codeload.github.com" -> response(request,
                        zipArchive("$REPOSITORY-$COMMIT_SHA/skills/alpha/SKILL.md").toResponseBody())
                    else -> error("unexpected host")
                }
            }
            PublicGitHubSkillSource(temporaryFolder.root, client) { TOKEN }.use { source ->
                assertEquals(COMMIT_SHA, source.inspect(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main")).commitSha)
            }
            assertEquals(listOf("api.github.com", "api.github.com", "github.com", "codeload.github.com"),
                requests.map { it.url.host })
            assertEquals("Bearer $TOKEN", requests.first().header("Authorization"))
            requests.drop(1).forEach { assertNull(it.header("Authorization")) }
        }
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
    fun `authenticated errors unrelated to authorization or rate limits are not retried`() {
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
    fun `download skips redundant commit api call when ref is already a commit sha`() {
        val requests = mutableListOf<Request>()
        val pinned = "3".repeat(40)
        val source = PublicGitHubSkillSource(
            temporaryFolder.root,
            fakeClient { request ->
                requests += request
                when (request.url.host) {
                    "codeload.github.com" -> response(
                        request = request,
                        body = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
                            .toResponseBody("application/zip".toMediaType()),
                    )
                    else -> error("unexpected request ${request.url}")
                }
            },
        )

        source.downloadArchive(GitHubSkillRepository(OWNER, REPOSITORY, ref = pinned)).use { archive ->
            assertEquals(pinned, archive.commitSha)
            assertEquals(pinned, archive.ref)
            assertTrue(archive.file.isFile)
        }

        assertEquals(1, requests.size)
        assertEquals("codeload.github.com", requests.single().url.host)
        assertEquals("/$OWNER/$REPOSITORY/zip/$pinned", requests.single().url.encodedPath)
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

    @Test
    fun `inspect falls back to git smart http and codeload archive on api rate limit and reuses staged zip`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            when (request.url.host) {
                "api.github.com" -> rateLimitedResponse(request, resetEpoch = 2_000L)
                "github.com" -> {
                    assertEquals("/$OWNER/$REPOSITORY.git/info/refs", request.url.encodedPath)
                    assertEquals("git-upload-pack", request.url.queryParameter("service"))
                    response(
                        request = request,
                        body = gitRefsAdvertisement(
                            headSha = COMMIT_SHA,
                            defaultBranch = "main",
                            extraRefs = listOf("refs/heads/main" to COMMIT_SHA),
                        ).toResponseBody("application/x-git-upload-pack-advertisement".toMediaType()),
                    )
                }
                "codeload.github.com" -> response(
                    request = request,
                    body = zipArchive(
                        "$REPOSITORY-$COMMIT_SHA/SKILL.md",
                        "$REPOSITORY-$COMMIT_SHA/skills/alpha/SKILL.md",
                        "$REPOSITORY-$COMMIT_SHA/skills/beta/SKILL.md",
                        "$REPOSITORY-$COMMIT_SHA/other/ignored/SKILL.md",
                    ).toResponseBody("application/zip".toMediaType()),
                )
                else -> error("unexpected host ${request.url.host}")
            }
        }
        val source = PublicGitHubSkillSource(temporaryFolder.root, client)

        val inspection = source.inspect(
            GitHubSkillRepository(OWNER, REPOSITORY, ref = null, path = "skills"),
        )

        assertEquals("main", inspection.ref)
        assertEquals(COMMIT_SHA, inspection.commitSha)
        assertEquals(listOf("skills/alpha", "skills/beta"), inspection.candidates.map { it.path })

        lateinit var archiveFile: File
        source.downloadArchive(
            GitHubSkillRepository(OWNER, REPOSITORY, ref = inspection.commitSha),
        ).use { archive ->
            archiveFile = archive.file
            assertTrue(archiveFile.isFile)
            assertEquals(COMMIT_SHA, archive.commitSha)
        }

        assertFalse(archiveFile.exists())
        assertEquals(1, requests.count { it.url.host == "codeload.github.com" })
        assertEquals(1, requests.count { it.url.host == "github.com" })
        requests.forEach { assertNull(it.header("Authorization")) }
        source.close()
    }

    @Test
    fun `close deletes unused staged fallback archive`() {
        val client = fakeClient { request ->
            when (request.url.host) {
                "api.github.com" -> rateLimitedResponse(request)
                "github.com" -> response(
                    request,
                    gitRefsAdvertisement(COMMIT_SHA, "main", listOf("refs/heads/main" to COMMIT_SHA))
                        .toResponseBody("application/x-git-upload-pack-advertisement".toMediaType()),
                )
                "codeload.github.com" -> response(
                    request,
                    zipArchive("$REPOSITORY-$COMMIT_SHA/skills/alpha/SKILL.md")
                        .toResponseBody("application/zip".toMediaType()),
                )
                else -> error("unexpected host ${request.url.host}")
            }
        }
        val source = PublicGitHubSkillSource(temporaryFolder.root, client)

        source.inspect(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main"))
        val cacheDir = File(temporaryFolder.root, "skill-github")
        assertEquals(1, cacheDir.listFiles().orEmpty().size)

        source.close()

        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `inspect revalidates commit metadata with etag 304 and reuses immutable tree cache`() {
        val requests = mutableListOf<Request>()
        val sharedCache = GitHubSkillSourceCache()
        val client = fakeClient { request ->
            requests += request
            when {
                request.url.encodedPath.endsWith("/commits/main") -> {
                    if (request.header("If-None-Match") == "\"etag-commit\"") {
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(304)
                            .message("Not Modified")
                            .body(ByteArray(0).toResponseBody())
                            .build()
                    } else {
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("ETag", "\"etag-commit\"")
                            .body(commitJson().toString().toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }
                request.url.encodedPath.contains("/git/trees/$TREE_SHA") -> jsonResponse(
                    request,
                    JSONObject()
                        .put("truncated", false)
                        .put("tree", JSONArray().put(treeEntry("skills/alpha/SKILL.md"))),
                )
                else -> error("unexpected URL ${request.url}")
            }
        }

        PublicGitHubSkillSource(temporaryFolder.root, client, sharedCache).use { first ->
            val result = first.inspect(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main"))
            assertEquals(listOf("skills/alpha"), result.candidates.map { it.path })
        }
        PublicGitHubSkillSource(temporaryFolder.root, client, sharedCache).use { second ->
            val result = second.inspect(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main"))
            assertEquals(listOf("skills/alpha"), result.candidates.map { it.path })
        }

        assertEquals(2, requests.count { it.url.encodedPath.endsWith("/commits/main") })
        assertEquals("\"etag-commit\"", requests.last().header("If-None-Match"))
        assertEquals(1, requests.count { it.url.encodedPath.contains("/git/trees/$TREE_SHA") })
    }

    @Test
    fun `cached metadata and trees are shared only within the same credential scope`() {
        val requests = mutableListOf<Request>()
        val sharedCache = GitHubSkillSourceCache()
        val client = fakeClient { request ->
            requests += request
            inspectionResponse(request).newBuilder().header("ETag", "fixture").build()
        }
        for (credential in listOf(TOKEN, TOKEN, null, null)) {
            PublicGitHubSkillSource(temporaryFolder.root, client, sharedCache) { credential }.use { source ->
                assertEquals(COMMIT_SHA, source.listCurated().commitSha)
            }
        }
        val commits = requests.filter { it.url.encodedPath.endsWith("/commits/main") }
        assertEquals(listOf(null, "fixture", null, "fixture"), commits.map { it.header("If-None-Match") })
        val trees = requests.filter { it.url.encodedPath.contains("/git/trees/") }
        assertEquals(listOf("Bearer $TOKEN", null), trees.map { it.header("Authorization") })
    }

    @Test
    fun `rate limit error reports reset wait time and distinguishes non rate limit 403`() {
        val rateLimitedClient = fakeClient { request ->
            rateLimitedResponse(request, code = 429, resetEpoch = 1_180L)
        }
        PublicGitHubSkillSource(
            cacheRoot = temporaryFolder.root,
            baseClient = rateLimitedClient,
            nowEpochSeconds = { 1_000L },
        ).use { source ->
            val failure = assertThrows(GitHubSkillSourceException::class.java) {
                source.downloadArchive(GitHubSkillRepository(OWNER, REPOSITORY, ref = COMMIT_SHA))
            }
            assertEquals("GITHUB_RATE_LIMITED", failure.code)
            assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains("3"))
        }

        val forbiddenRequests = mutableListOf<Request>()
        val forbiddenClient = fakeClient { request ->
            forbiddenRequests += request
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(403)
                .message("Forbidden")
                .body("""{"message":"Repository access blocked"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        PublicGitHubSkillSource(temporaryFolder.root, forbiddenClient).use { source ->
            val failure = assertThrows(GitHubSkillSourceException::class.java) {
                source.inspect(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main"))
            }
            assertEquals("GITHUB_REQUEST_FAILED", failure.code)
            assertEquals(1, forbiddenRequests.size)
        }
    }

    @Test
    fun `git smart http resolves annotated tag peeled commit and maps 401 to not found`() {
        val tagObjectSha = "4".repeat(40)
        val peeledCommitSha = "5".repeat(40)
        val advertisement = gitRefsAdvertisement(
            headSha = COMMIT_SHA,
            defaultBranch = "main",
            extraRefs = listOf(
                "refs/tags/v1.0.0" to tagObjectSha,
                "refs/tags/v1.0.0^{}" to peeledCommitSha,
            ),
        )
        val resolved = GitHubGitTransport.parseUploadPackRefs(advertisement, requestedRef = "v1.0.0")
        assertEquals("v1.0.0", resolved.ref)
        assertEquals(peeledCommitSha, resolved.commitSha)

        val unauthorizedFallbackClient = fakeClient { request ->
            when (request.url.host) {
                "api.github.com" -> rateLimitedResponse(request)
                "github.com" -> Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body(ByteArray(0).toResponseBody())
                    .build()
                else -> error("unexpected host ${request.url.host}")
            }
        }
        PublicGitHubSkillSource(temporaryFolder.root, unauthorizedFallbackClient).use { source ->
            val failure = assertThrows(GitHubSkillSourceException::class.java) {
                source.inspect(GitHubSkillRepository(OWNER, "missing-repo", ref = "main"))
            }
            assertEquals("GITHUB_NOT_FOUND", failure.code)
        }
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

    private fun rateLimitedResponse(
        request: Request,
        code: Int = 403,
        resetEpoch: Long? = null,
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code == 429) "Too Many Requests" else "Forbidden")
        .header("X-RateLimit-Remaining", "0")
        .apply { if (resetEpoch != null) header("X-RateLimit-Reset", resetEpoch.toString()) }
        .body("""{"message":"API rate limit exceeded"}""".toResponseBody("application/json".toMediaType()))
        .build()

    private fun gitRefsAdvertisement(
        headSha: String,
        defaultBranch: String,
        extraRefs: List<Pair<String, String>>,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        fun writePkt(line: String) {
            val payload = line.toByteArray(Charsets.UTF_8)
            val length = payload.size + 4
            output.write(String.format("%04x", length).toByteArray(Charsets.US_ASCII))
            output.write(payload)
        }
        writePkt("# service=git-upload-pack\n")
        output.write("0000".toByteArray(Charsets.US_ASCII))
        writePkt("$headSha HEAD\u0000multi_ack thin-pack symref=HEAD:refs/heads/$defaultBranch agent=git/test\n")
        extraRefs.forEach { (refName, sha) -> writePkt("$sha $refName\n") }
        output.write("0000".toByteArray(Charsets.US_ASCII))
        return output.toByteArray()
    }

    private fun zipArchive(vararg entryNames: String): ByteArray = ByteArrayOutputStream().use { bytes ->
        ZipOutputStream(bytes).use { zip ->
            entryNames.forEach { name ->
                zip.putNextEntry(ZipEntry(name))
                zip.write("# skill".toByteArray())
                zip.closeEntry()
            }
        }
        bytes.toByteArray()
    }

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
            403 to "GITHUB_REQUEST_FAILED",
            404 to "GITHUB_NOT_FOUND",
            500 to "GITHUB_REQUEST_FAILED",
        )
    }
}
