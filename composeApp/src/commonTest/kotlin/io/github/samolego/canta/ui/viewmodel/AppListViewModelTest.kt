package io.github.samolego.canta.ui.viewmodel

import androidx.compose.ui.graphics.ImageBitmap
import io.github.samolego.canta.data.CantaSettings
import io.github.samolego.canta.data.app.AppInfo
import io.github.samolego.canta.data.app.RemovalLevel
import io.github.samolego.canta.data.proto.PendingUninstallProto
import io.github.samolego.canta.generated.resources.Res
import io.github.samolego.canta.generated.resources.canta_description
import io.github.samolego.canta.packages.PackageDetails
import io.github.samolego.canta.testing.FakeHandler
import io.github.samolego.canta.testing.MemoryStorage
import io.github.samolego.canta.testing.installedApps
import io.github.samolego.canta.testing.offlineBloatRepository
import io.github.samolego.canta.ui.AppsType
import io.github.samolego.canta.util.DeviceContext
import io.github.samolego.canta.util.PackageTelemetry
import io.github.samolego.canta.util.PublishedScores
import io.github.samolego.canta.util.Telemetry
import io.github.samolego.canta.util.cohortWeekOf
import io.github.samolego.canta.util.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class AppListViewModelTest {

    private val icon = ImageBitmap(1, 1)
    private val handler = FakeHandler()

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** Caches the string loading uses, so [AppListViewModel.loadApps] runs without leaving the test dispatcher. */
    private fun runVmTest(body: suspend TestScope.() -> Unit): TestResult = runTest {
        getString(Res.string.canta_description)
        body()
    }

    private suspend fun viewModel() = AppListViewModel(handler, offlineBloatRepository())

    private fun AppListViewModel.hasIcon() = apps.associate { it.packageName to (it.icon != null) }

    @Test
    fun uninstallUpdatesOnlyTheAppsThatSucceeded() = runVmTest {
        handler.failing += "com.b"
        val viewModel = viewModel()
        viewModel.loadApps().join()
        viewModel.selectedApps.addAll(listOf("com.a", "com.b"))

        val result = viewModel.applyToSelected(AppsType.INSTALLED)
        assertEquals(1, result.succeeded)
        assertEquals(listOf("com.b"), result.unconfirmedPackages)

        assertEquals(setOf("com.b"), viewModel.selectedApps.toSet(), "failed apps stay selected")
        assertEquals(
            mapOf("com.a" to true, "com.b" to false, "com.c" to false),
            viewModel.apps.associate { it.packageName to it.isUninstalled },
        )
    }

    @Test
    fun onlyConfirmedUninstallsAreRecordedForAnalytics() = runVmTest {
        handler.apps = listOf("com.a", "com.b").map { AppInfo(PackageDetails(packageName = it, installed = true, isSystem = true)) }
        handler.boot = "boot1"
        handler.failing += "com.b"
        val settings = CantaSettings(MemoryStorage()).apply { setAnalyticsEnabled(true) }
        val noNetwork = HttpClient(MockEngine { error("tests must not use the network") })
        val telemetry = Telemetry(noNetwork, "android", CoroutineScope(Job()), { false })
        val viewModel = AppListViewModel(handler, offlineBloatRepository(), PackageTelemetry(handler, telemetry, settings, PublishedScores(noNetwork, MemoryStorage(), conditional = true)))
        viewModel.loadApps().join()
        viewModel.selectedApps.addAll(listOf("com.a", "com.b"))

        viewModel.applyToSelected(AppsType.INSTALLED)

        assertEquals(listOf("com.a"), settings.pendingRebootFlow.first().map { it.pkg })
    }

    @Test
    fun lateScoresOfAnotherDeviceAreDropped() = runVmTest {
        val server = ScoreServer(heldRom = "miui")
        handler.context = DeviceContext("xiaomi", "miui", 14, 33)
        val viewModel = AppListViewModel(handler, offlineBloatRepository(), server.telemetry(handler, analytics = true))
        server.held.await()

        handler.context = DeviceContext("oppo", "coloros", 14, 34)
        viewModel.loadApps().join()
        viewModel.scores.first { it["com.a"]?.deviceRom == "coloros" }
        server.release()

        assertEquals("coloros", viewModel.scores.value["com.a"]?.deviceRom)
    }

    @Test
    fun scoresArrivingAfterAnalyticsWasTurnedOffAreDropped() = runVmTest {
        val server = ScoreServer(heldRom = "miui")
        handler.context = null
        val viewModel = AppListViewModel(handler, offlineBloatRepository(), server.telemetry(handler, analytics = true))
        viewModel.scores.first { it.isNotEmpty() }
        // Only known after the start, so these scores are fetched by a reload.
        handler.context = DeviceContext("xiaomi", "miui", 14, 33)
        viewModel.loadApps().join()
        server.held.await()

        server.settings.setAnalyticsEnabled(false)
        viewModel.scores.first { it.isEmpty() }
        server.release()

        assertEquals(emptyMap(), viewModel.scores.value)
    }

    @Test
    fun reloadingRetriesScoresThatFailedButNotOnesThatLoaded() = runVmTest {
        val server = ScoreServer()
        server.failing = true
        val viewModel = AppListViewModel(handler, offlineBloatRepository(), server.telemetry(handler, analytics = true))
        // The first fetch is refused for certain, so only a retry can bring the scores.
        server.refused.await()
        server.settle()
        assertEquals(emptyMap(), viewModel.scores.value)

        server.failing = false
        viewModel.loadApps().join()
        viewModel.scores.first { "com.a" in it }

        val requests = server.requests
        viewModel.loadApps().join()
        server.settle()
        assertEquals(requests, server.requests)
    }

    @Test
    fun survivorsAreCheckedAgainForAnotherDevice() = runVmTest {
        val server = ScoreServer()
        handler.apps = listOf(AppInfo(PackageDetails(packageName = "com.a", installed = false, isSystem = true)))
        handler.key = "A"
        handler.boot = "bootA"
        val telemetry = server.telemetry(handler, analytics = true)
        val week = cohortWeekOf(Clock.System.now())
        val onB = PendingUninstallProto("com.a", "bootB1", week, "1", currentTimeMillis(), deviceKey = "B")
        server.settings.setPendingReboot(listOf(onB))
        val viewModel = AppListViewModel(handler, offlineBloatRepository(), telemetry)
        viewModel.loadApps().join()
        server.settle()
        assertEquals(listOf(onB), server.settings.pendingRebootFlow.first())

        handler.key = "B"
        handler.boot = "bootB2"
        viewModel.loadApps().join()

        server.settings.pendingRebootFlow.first { it == listOf(onB.copy(survived = true)) }
    }

    /**
     * Accepts events and has one score for com.a in every scope, but holds back the answers for
     * [heldRom] until [release] and refuses everything while [failing].
     */
    private class ScoreServer(heldRom: String? = null) {
        @Volatile var failing = false
        @Volatile var requests = 0
            private set
        val held = CompletableDeferred<Unit>()
        /** Completes once a request was refused because of [failing]. */
        val refused = CompletableDeferred<Unit>()
        private val gate = CompletableDeferred<Unit>()
        val settings = CantaSettings(MemoryStorage())
        private val client = HttpClient(MockEngine { request ->
            requests++
            if (heldRom != null && request.url.encodedPath.contains("/$heldRom/")) {
                held.complete(Unit)
                gate.await()
            }
            when {
                failing -> respondError(HttpStatusCode.ServiceUnavailable).also { refused.complete(Unit) }
                request.url.encodedPath.endsWith("challenge") ->
                    respond("""{"challenge":"00112233445566778899aabbccddeeff.1790000000","sig":"abcd"}""")
                else -> respond("""[{"pkg":"com.a","uninstalls":100,"verdict":"safe"}]""")
            }
        })

        suspend fun telemetry(handler: FakeHandler, analytics: Boolean): PackageTelemetry {
            settings.setAnalyticsEnabled(analytics)
            return PackageTelemetry(
                handler, Telemetry(client, "android", CoroutineScope(Job()), { analytics }), settings,
                PublishedScores(client, MemoryStorage(), conditional = true),
            )
        }

        suspend fun release() {
            gate.complete(Unit)
            settle()
        }

        /** Real time, as the client answers on its own threads: enough for an answer to be applied. */
        suspend fun settle() = withContext(Dispatchers.Default) { delay(500) }
    }

    @Test
    fun badgesFromTheBloatListEndUpOnTheirApps() = runVmTest {
        val bloatList = """{"com.a": {"description": "Ads", "removal": "Recommended"}}"""
        val viewModel = AppListViewModel(handler, offlineBloatRepository(bloatList))

        viewModel.loadApps().join()

        assertEquals(
            mapOf("com.a" to RemovalLevel.RECOMMENDED, "com.b" to null, "com.c" to null),
            viewModel.apps.associate { it.packageName to it.removalLevel },
        )
        assertEquals("Ads", viewModel.apps.first { it.packageName == "com.a" }.description)
    }

    @Test
    fun reloadingReusesIconsWithoutStreamingThemAgain() = runVmTest {
        handler.icons = flowOf("com.a" to icon, "com.b" to icon, "com.c" to icon)
        val viewModel = viewModel()
        viewModel.loadApps().join()

        viewModel.loadApps().join()

        assertEquals(1, handler.iconLoads)
        assertEquals(mapOf("com.a" to true, "com.b" to true, "com.c" to true), viewModel.hasIcon())
    }

    @Test
    fun reloadingDoesNotRetryAppsWithoutAnIcon() = runVmTest {
        handler.icons = flowOf("com.a" to icon, "com.b" to icon)
        val viewModel = viewModel()
        viewModel.loadApps().join()

        viewModel.loadApps().join()

        assertEquals(1, handler.iconLoads, "com.c has no icon; that alone must not render all icons again")
        assertEquals(mapOf("com.a" to true, "com.b" to true, "com.c" to false), viewModel.hasIcon())
    }

    @Test
    fun iconsMissingFromABrokenOffLoadAreLoadedAgain() = runVmTest {
        handler.icons = flow { emit("com.a" to icon); error("connection lost") }
        val viewModel = viewModel()
        viewModel.loadApps().join()
        assertEquals(mapOf("com.a" to true, "com.b" to false, "com.c" to false), viewModel.hasIcon())

        handler.icons = flowOf("com.a" to icon, "com.b" to icon, "com.c" to icon)
        viewModel.loadApps().join()

        assertEquals(mapOf("com.a" to true, "com.b" to true, "com.c" to true), viewModel.hasIcon())
    }

    @Test
    fun reloadingRendersOnlyTheNewApps() = runVmTest {
        handler.icons = flowOf("com.a" to icon, "com.b" to icon, "com.c" to icon)
        val viewModel = viewModel()
        viewModel.loadApps().join()

        handler.apps = installedApps("com.a", "com.b", "com.c", "com.d")
        handler.icons = flowOf("com.a" to icon, "com.b" to icon, "com.c" to icon, "com.d" to icon)
        viewModel.loadApps().join()

        assertEquals(listOf(emptySet(), setOf("com.a", "com.b", "com.c")), handler.iconSkips)
        assertEquals(mapOf("com.a" to true, "com.b" to true, "com.c" to true, "com.d" to true), viewModel.hasIcon())
    }

    @Test
    fun iconsStreamedAfterTheListIsFilledAreApplied() = runVmTest {
        val icons = Channel<Pair<String, ImageBitmap>>(Channel.UNLIMITED)
        handler.icons = icons.consumeAsFlow()
        val viewModel = viewModel()

        val load = viewModel.loadApps()
        assertEquals(mapOf("com.a" to false, "com.b" to false, "com.c" to false), viewModel.hasIcon(), "list is shown before icons")

        icons.send("com.b" to icon)
        icons.close()
        load.join()

        assertEquals(mapOf("com.a" to false, "com.b" to true, "com.c" to false), viewModel.hasIcon())
    }
}
