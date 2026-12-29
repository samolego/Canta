package io.github.samolego.canta.util

import io.github.samolego.canta.data.proto.ScoreCacheProto
import io.github.samolego.canta.data.proto.ScoreFileProto
import io.github.samolego.canta.testing.MemoryStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

@OptIn(ExperimentalSerializationApi::class)
class PublishedScoresTest {
    private val device = DeviceContext("xiaomi", "hyperos", 1, 34)
    private var now = 1_000_000_000L
    private val storage = MemoryStorage()

    private fun rows(verdict: String) = """[{"pkg":"a.b","uninstalls":100,"verdict":"$verdict"}]"""

    /** Serves [files] by path with an ETag per content, honouring `If-None-Match`; records each request. */
    private inner class Server(val files: MutableMap<String, String> = mutableMapOf()) {
        val requests = mutableListOf<Pair<String, String?>>()
        var offline = false

        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath.removePrefix("/v1/")
            val ifNoneMatch = request.headers[HttpHeaders.IfNoneMatch]
            requests += path to ifNoneMatch
            val body = files[path]
            val etag = "\"${body.hashCode()}\""
            when {
                offline -> respondError(HttpStatusCode.ServiceUnavailable)
                body == null -> respondError(HttpStatusCode.NotFound)
                ifNoneMatch == etag -> respond("", HttpStatusCode.NotModified)
                else -> respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, etag))
            }
        })

        fun scores(conditional: Boolean = true) =
            PublishedScores(client, storage, conditional, baseUrl = "https://scores.test/v1/", now = { now })
    }

    private fun advance(by: Duration) {
        now += by.inWholeMilliseconds
    }

    @Test
    fun overallFamilyAndVersionFilesAreCombined() = runTest {
        val server = Server(mutableMapOf(
            "all.json" to rows("safe"),
            "rom/hyperos/-1.json" to rows("breaks"),
            "rom/hyperos/1.json" to rows("bootloop"),
        ))
        val s = assertNotNull(server.scores().fetch(device))["a.b"]!!
        assertEquals(Verdict.SAFE, s.overall!!.verdict)
        assertEquals(Verdict.BREAKS, s.family!!.verdict)
        assertEquals(Verdict.BOOTLOOP, s.device!!.verdict)
        assertEquals("HyperOS 1", s.deviceLabel)
        assertEquals(listOf("all.json", "rom/hyperos/-1.json", "rom/hyperos/1.json"), server.requests.map { it.first })
    }

    @Test
    fun unknownRomOnlyFetchesTheOverallFile() = runTest {
        val server = Server(mutableMapOf("all.json" to rows("safe")))
        val s = assertNotNull(server.scores().fetch(DeviceContext.UNKNOWN))["a.b"]!!
        assertNull(s.family)
        assertNull(s.device)
        assertEquals(listOf("all.json"), server.requests.map { it.first })
    }

    @Test
    fun freshFilesAreNotFetchedAgainEvenByANewInstance() = runTest {
        val server = Server(mutableMapOf("all.json" to rows("safe"), "rom/hyperos/1.json" to rows("breaks")))
        server.scores().fetch(device)
        val first = server.requests.size

        advance(TelemetryConfig.SCORES_MAX_AGE - 1.hours)
        val s = assertNotNull(server.scores().fetch(device))["a.b"]!!
        assertEquals(first, server.requests.size)
        assertEquals(Verdict.BREAKS, s.device!!.verdict)
    }

    @Test
    fun staleFilesAreRevalidatedAndOnlyChangedOnesDownloaded() = runTest {
        val server = Server(mutableMapOf("all.json" to rows("safe"), "rom/hyperos/1.json" to rows("breaks")))
        val scores = server.scores()
        scores.fetch(device)
        server.requests.clear()

        server.files["all.json"] = rows("bootloop")
        advance(TelemetryConfig.SCORES_MAX_AGE + 1.hours)
        val s = assertNotNull(scores.fetch(device))["a.b"]!!
        assertEquals(Verdict.BOOTLOOP, s.overall!!.verdict)
        assertEquals(Verdict.BREAKS, s.device!!.verdict)
        // Every file was asked for with its ETag; the ROM family's (missing) one too.
        assertEquals(3, server.requests.size)
        assertEquals(listOf(true, false, true), server.requests.map { it.second != null })

        // A 304 counts as checked, so it isn't asked again while fresh.
        server.requests.clear()
        advance(1.hours)
        scores.fetch(device)
        assertEquals(emptyList(), server.requests)
    }

    @Test
    fun withoutConditionalRequestsNoETagIsSent() = runTest {
        val server = Server(mutableMapOf("all.json" to rows("safe")))
        val scores = server.scores(conditional = false)
        scores.fetch(null)
        advance(TelemetryConfig.SCORES_MAX_AGE + 1.hours)
        scores.fetch(null)
        assertEquals(listOf<String?>(null, null), server.requests.map { it.second })
    }

    @Test
    fun missingRomFilesMeanNoRowsButAMissingOverallFileIsAFailure() = runTest {
        val server = Server(mutableMapOf("all.json" to rows("safe")))
        val s = assertNotNull(server.scores().fetch(device))["a.b"]!!
        assertNull(s.family)
        assertNull(s.device)

        server.requests.clear()
        server.scores().fetch(device)
        assertEquals(emptyList(), server.requests, "missing files are remembered too")

        assertNull(Server().apply { storage.content = null }.scores().fetch(device))
    }

    @Test
    fun romFilesAreOnlyTakenAsGoneWhileTheSiteAnswers() = runTest {
        val server = Server(mutableMapOf("all.json" to rows("safe"), "rom/hyperos/1.json" to rows("breaks")))
        server.scores().fetch(device)

        // The whole site is gone (e.g. Pages misconfigured): every file is a 404.
        val files = server.files.toMap()
        server.files.clear()
        advance(TelemetryConfig.SCORES_MAX_AGE + 1.hours)
        val kept = assertNotNull(server.scores().fetch(device))["a.b"]!!
        assertEquals(Verdict.SAFE, kept.overall!!.verdict)
        assertEquals(Verdict.BREAKS, kept.device!!.verdict)

        // Back, but without this ROM version's file: now it really has no scores.
        server.files += files - "rom/hyperos/1.json"
        val gone = assertNotNull(server.scores().fetch(device))["a.b"]!!
        assertNull(gone.device)
    }

    @Test
    fun offlineFallsBackToStaleFiles() = runTest {
        val server = Server(mutableMapOf("all.json" to rows("safe")))
        server.scores().fetch(null)

        server.offline = true
        advance(TelemetryConfig.SCORES_MAX_AGE * 10)
        assertEquals(Verdict.SAFE, assertNotNull(server.scores().fetch(null))["a.b"]!!.overall!!.verdict)

        storage.content = null
        assertNull(server.scores().fetch(null))
    }

    @Test
    fun corruptCacheOrDownloadIsIgnored() = runTest {
        val server = Server(mutableMapOf("all.json" to "not json"))
        assertNull(server.scores().fetch(null))

        server.files["all.json"] = rows("safe")
        assertNotNull(server.scores().fetch(null))
        assertEquals(1, cached().files.size)

        // A broken download keeps the cached file.
        server.files["all.json"] = "{"
        advance(TelemetryConfig.SCORES_MAX_AGE + 1.hours)
        assertEquals(Verdict.SAFE, assertNotNull(server.scores().fetch(null))["a.b"]!!.overall!!.verdict)
    }

    @Test
    fun filesNotNeededForLongAreForgotten() = runTest {
        val server = Server(mutableMapOf("all.json" to rows("safe"), "rom/miui/14.json" to rows("breaks")))
        server.scores().fetch(DeviceContext("xiaomi", "miui", 14, 33))
        assertEquals(setOf("all.json", "rom/miui/-1.json", "rom/miui/14.json"), cached().files.map { it.path }.toSet())

        advance(TelemetryConfig.SCORES_KEEP + 1.hours)
        server.scores().fetch(device)
        assertEquals(
            setOf("all.json", "rom/hyperos/-1.json", "rom/hyperos/1.json"),
            cached().files.map(ScoreFileProto::path).toSet(),
        )
    }

    private fun cached(): ScoreCacheProto = ProtoBuf.decodeFromByteArray(ScoreCacheProto.serializer(), storage.content!!)
}
