package dev.piko.shared.smoke

import dev.piko.shared.data.ArchivePasswordVault
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.presentation.ActionAvailability
import dev.piko.shared.presentation.ArchiveCommands
import dev.piko.shared.state.ArchiveCompletion
import dev.piko.shared.state.ArchiveExtractSession
import dev.piko.shared.state.ArchiveJobStatus
import io.github.nihildigit.pikpak.InMemorySessionStore
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.RateLimiter
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class ArchiveResultsSmokeTest {
    private fun client(http: HttpClient) = PikPakClient(
        account = "smoke@piko.dev", password = "pw", sessionStore = InMemorySessionStore(),
        rateLimiter = RateLimiter(capacity = 1000, refillPerSecond = 1000.0),
        retryPolicy = io.github.nihildigit.pikpak.RetryPolicy.None,
        httpClient = http,
    )

    @Test
    fun `completion remains queryable without a page or an outcome subscriber`() = smoke { scope ->
        val server = FakePikPakServer()
        val archive = server.addArchive("secret.zip", mapOf("a.txt" to byteArrayOf(1)), password = "secret")
        val provider = server.provider()
        val prefs = MemoryPreferences()
        val drive = PikoDriveRepository(provider, prefs)
        val session = ArchiveExtractSession(provider, drive, ArchivePasswordVault(provider, MemorySessionStore(), prefs), scope, 1.milliseconds)
        val file = drive.listAllFiles("").getOrThrow().single { it.id == archive.node.id }
        session.extractEntries(file, listOf("a.txt"), "secret")
        awaitUntil("无页面订阅仍保留解压结局") { session.completedJobs.size == 1 }
        awaitUntil("成功后保存已验证的解压密码") { "secret" in session.savedPasswords.value }
        val first = session.completedJobs.single()
        assertEquals(ArchiveCompletion.SUCCEEDED, assertIs<ArchiveJobStatus.Finished>(first.status).outcome)
        assertEquals("", first.password, "完成记录不保留明文密码")
        assertNotNull(first.remoteTaskId)
        assertTrue(session.jobs.isEmpty())

        session.extractEntries(file, listOf("a.txt"), "secret")
        awaitUntil("同一文件的下一次解压有独立记录") { session.completedJobs.size == 2 }
        assertNotEquals(first.id, session.completedJobs.last().id)
        val outputs = server.children("").map { it.id }.toSet()
        session.skip(first.id)
        assertEquals(1, session.completedJobs.size)
        assertEquals(outputs, server.children("").map { it.id }.toSet(), "移除结果记录不删除解压产出")
        session.clear()
        assertTrue(session.completedJobs.isEmpty())
    }

    @Test
    fun `an accepted task without confirmed success never saves its password`() = smoke { scope ->
        val server = FakePikPakServer()
        val archive = server.addArchive("pack.zip", mapOf("a.txt" to byteArrayOf(1)), password = "unverified")
        val unavailable = AtomicBoolean(true)
        val http = server.httpClient()
        http.plugin(HttpSend).intercept { request ->
            if (unavailable.get() && request.url.encodedPath.endsWith("/decompress/v1/progress")) throw IOException("offline")
            execute(request)
        }
        val provider = server.provider(client(http))
        val prefs = MemoryPreferences()
        val drive = PikoDriveRepository(provider, prefs)
        val session = ArchiveExtractSession(provider, drive, ArchivePasswordVault(provider, MemorySessionStore(), prefs), scope, 1.milliseconds)
        val file = drive.listAllFiles("").getOrThrow().single { it.id == archive.node.id }
        val commands = ArchiveCommands(session)
        session.extractEntries(file, listOf("a.txt"), "unverified")
        awaitUntil("进度不可查询时记为失败") { session.completedJobs.size == 1 }
        val record = session.completedJobs.single()
        assertEquals(ArchiveCompletion.FAILED, assertIs<ArchiveJobStatus.Finished>(record.status).outcome)
        assertNotNull(record.remoteTaskId)
        assertTrue(session.savedPasswords.value.isEmpty())
        assertIs<ActionAvailability.Available>(commands.startAvailability(listOf(file)))
    }

    @Test
    fun `query failure finishes as failed without blocking subsequent extraction`() = smoke { scope ->
        val server = FakePikPakServer()
        val archive = server.addArchive("pack.zip", mapOf("a.txt" to byteArrayOf(1)))
        val unavailable = AtomicBoolean(true)
        val http = server.httpClient()
        http.plugin(HttpSend).intercept { request ->
            if (unavailable.get() && request.url.encodedPath.endsWith("/decompress/v1/progress")) throw IOException("offline")
            execute(request)
        }
        val provider = server.provider(client(http))
        val prefs = MemoryPreferences()
        val drive = PikoDriveRepository(provider, prefs)
        val session = ArchiveExtractSession(provider, drive, ArchivePasswordVault(provider, MemorySessionStore(), prefs), scope, 1.milliseconds)
        val file = drive.listAllFiles("").getOrThrow().single { it.id == archive.node.id }
        val commands = ArchiveCommands(session)
        session.extract(listOf(file))
        awaitUntil("进度不可查询时记为失败") { session.completedJobs.size == 1 }
        val record = session.completedJobs.single()
        assertEquals(ArchiveCompletion.FAILED, assertIs<ArchiveJobStatus.Finished>(record.status).outcome)
        assertIs<ActionAvailability.Available>(commands.startAvailability(listOf(file)))
    }

    private fun delegatingHttpClient(
        server: FakePikPakServer,
        override: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData?,
    ): HttpClient {
        val delegate = server.engine.config.requestHandlers.single()
        return HttpClient(MockEngine { request -> override(request) ?: delegate(request) })
    }

    private fun OutgoingContent.bodyText(): String = when (this) {
        is TextContent -> text
        is OutgoingContent.ByteArrayContent -> bytes().decodeToString()
        else -> ""
    }

    private fun MockRequestHandleScope.jsonResponse(body: String): HttpResponseData = respond(
        content = ByteReadChannel(body),
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )

    @Test
    fun `a lost submission response finishes as failed without blocking`() = smoke { scope ->
        val server = FakePikPakServer()
        val archive = server.addArchive("pack.zip", mapOf("a.txt" to byteArrayOf(1)))
        val http = server.httpClient()
        http.plugin(HttpSend).intercept { request ->
            val response = execute(request)
            if (request.url.encodedPath.endsWith("/decompress/v1/decompress")) throw IOException("response lost")
            response
        }
        val provider = server.provider(client(http))
        val prefs = MemoryPreferences()
        val drive = PikoDriveRepository(provider, prefs)
        val session = ArchiveExtractSession(provider, drive, ArchivePasswordVault(provider, MemorySessionStore(), prefs), scope, 1.milliseconds)
        val file = drive.listAllFiles("").getOrThrow().single { it.id == archive.node.id }
        session.extract(listOf(file))
        awaitUntil("提交响应丢失记为失败") { session.completedJobs.size == 1 }
        val record = session.completedJobs.single()
        assertEquals(ArchiveCompletion.FAILED, assertIs<ArchiveJobStatus.Finished>(record.status).outcome)
        assertIs<ActionAvailability.Available>(ArchiveCommands(session).startAvailability(listOf(file)))
        assertTrue(session.jobs.isEmpty())
    }

    @Test
    fun `iso archive extracts and refreshes directory`() = smoke { scope ->
        val server = FakePikPakServer()
        val archive = server.addArchive("movie.iso", mapOf("BDMV/index.bdmv" to byteArrayOf(1)))
        val provider = server.provider()
        val prefs = MemoryPreferences()
        val drive = PikoDriveRepository(provider, prefs)
        val session = ArchiveExtractSession(provider, drive, ArchivePasswordVault(provider, MemorySessionStore(), prefs), scope, 1.milliseconds)
        val file = drive.listAllFiles("").getOrThrow().single { it.id == archive.node.id }

        session.extract(listOf(file))
        awaitUntil("ISO 解压完成") { session.completedJobs.size == 1 }
        val finished = assertIs<ArchiveJobStatus.Finished>(session.completedJobs.single().status)
        assertEquals(ArchiveCompletion.SUCCEEDED, finished.outcome)
        val refreshed = drive.listAllFiles("").getOrThrow()
        assertTrue(refreshed.any { it.isFolder && it.name == "movie" })
    }

    @Test
    fun `listArchive non-password failure falls back to decompressArchive`() = smoke { scope ->
        val server = FakePikPakServer()
        val archive = server.addArchive("disc.iso", mapOf("video.ts" to byteArrayOf(1)))
        val http = delegatingHttpClient(server) { request ->
            if (request.url.encodedPath.endsWith("/decompress/v1/list")) {
                jsonResponse("""{"status":"UNSUPPORTED_LIST","status_text":"list not supported"}""")
            } else {
                null
            }
        }
        val provider = server.provider(client(http))
        val prefs = MemoryPreferences()
        val drive = PikoDriveRepository(provider, prefs)
        val session = ArchiveExtractSession(provider, drive, ArchivePasswordVault(provider, MemorySessionStore(), prefs), scope, 1.milliseconds)
        val file = drive.listAllFiles("").getOrThrow().single { it.id == archive.node.id }

        session.extract(listOf(file))
        awaitUntil("回退直接提交解压并完成") { session.completedJobs.size == 1 }
        val finished = assertIs<ArchiveJobStatus.Finished>(session.completedJobs.single().status)
        assertEquals(ArchiveCompletion.SUCCEEDED, finished.outcome)
        assertEquals(1, server.decompressCalls.get())
    }

    @Test
    fun `server error code and description are surfaced verbatim on failure`() = smoke { scope ->
        val server = FakePikPakServer()
        val archiveA = server.addArchive("too-big.zip", mapOf("a.txt" to byteArrayOf(1)))
        val archiveB = server.addArchive("broken.iso", mapOf("b.txt" to byteArrayOf(2)))
        val http = delegatingHttpClient(server) { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/decompress/v1/decompress") && request.body.bodyText().contains(archiveA.node.id) ->
                    jsonResponse("""{"status":"E_CUSTOM_SERVER_ERR","status_text":"archive size limit exceeded"}""")
                path.endsWith("/decompress/v1/progress") && server.decompressCalls.get() >= 1 &&
                    request.url.parameters["task_id"]?.isNotEmpty() == true ->
                    jsonResponse("""{"progress":0,"phase":"PHASE_TYPE_ERROR","file_id":"","error_description":"corrupted header at offset 42"}""")
                else -> null
            }
        }
        val provider = server.provider(client(http))
        val prefs = MemoryPreferences()
        val drive = PikoDriveRepository(provider, prefs)
        val session = ArchiveExtractSession(provider, drive, ArchivePasswordVault(provider, MemorySessionStore(), prefs), scope, 1.milliseconds)
        val files = drive.listAllFiles("").getOrThrow()
        val fileA = files.single { it.id == archiveA.node.id }
        val fileB = files.single { it.id == archiveB.node.id }

        session.extract(listOf(fileA))
        awaitUntil("提交失败原样透出服务端错误") { session.completedJobs.size == 1 }
        val finishedA = assertIs<ArchiveJobStatus.Finished>(session.completedJobs[0].status)
        assertEquals(ArchiveCompletion.FAILED, finishedA.outcome)
        assertTrue(finishedA.message.contains("archive size limit exceeded"), finishedA.message)
        assertTrue(finishedA.message.contains("E_CUSTOM_SERVER_ERR"), finishedA.message)

        session.extract(listOf(fileB))
        awaitUntil("进度失败原样透出 error_description") { session.completedJobs.size == 2 }
        val finishedB = assertIs<ArchiveJobStatus.Finished>(session.completedJobs[1].status)
        assertEquals(ArchiveCompletion.FAILED, finishedB.outcome)
        assertTrue(finishedB.message.contains("corrupted header at offset 42"), finishedB.message)
    }
}
