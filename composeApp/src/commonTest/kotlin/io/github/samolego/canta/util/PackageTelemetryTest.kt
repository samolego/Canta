package io.github.samolego.canta.util

import io.github.samolego.canta.data.CantaSettings
import io.github.samolego.canta.data.app.AppInfo
import io.github.samolego.canta.data.proto.PendingUninstallProto
import io.github.samolego.canta.packages.PackageDetails
import io.github.samolego.canta.testing.FakeHandler
import io.github.samolego.canta.testing.MemoryStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class)
class PackageTelemetryTest {
    private val now = Instant.parse("2026-10-29T12:00:00Z")

    private fun entry(pkg: String, boot: String = "boot1", age: kotlin.time.Duration = 1.days) =
        PendingUninstallProto(pkg, boot, "2026-10-26", "2-10", (now - age).toEpochMilliseconds())

    private fun ev(pkg: String, type: TelemetryEventType) =
        TelemetryEvent.ofPending(entry(pkg), type)

    private val uninstalled = PackageState(uninstalled = true)
    private fun installed(sinceBoot: Boolean? = null) = PackageState(uninstalled = false, installedSinceBoot = sinceBoot)

    private fun resolve(
        e: PendingUninstallProto,
        state: PackageState?,
        mode: ResolveMode = ResolveMode.START,
        boot: String? = "boot2",
        fingerprint: String? = null,
        deviceKey: String? = null,
    ) = resolvePending(listOf(e), mode, boot, fingerprint, listOfNotNull(state?.let { e.pkg to it }).toMap(), now, deviceKey)

    private fun assertResult(
        result: Pair<List<TelemetryEvent>, List<PendingUninstallProto>>,
        events: List<TelemetryEvent>,
        remaining: List<PendingUninstallProto>,
    ) {
        assertEquals(events, result.first)
        assertEquals(remaining, result.second)
    }

    private val none = emptyList<TelemetryEvent>()
    private val gone = emptyList<PendingUninstallProto>()

    @Test
    fun stillUninstalledSurvivedInBothModes() {
        for (mode in ResolveMode.entries) {
            val e = entry("com.a")
            assertResult(resolve(e, uninstalled, mode), listOf(ev("com.a", TelemetryEventType.SURVIVED_REBOOT)), listOf(e.copy(survived = true)))
        }
    }

    @Test
    fun survivedKeepsTheDeviceFromUninstallTime() {
        val e = entry("com.a").copy(brand = "xiaomi", rom = "hyperos", romVersion = 1, sdk = 34)
        val (events, _) = resolve(e, uninstalled)
        assertEquals(DeviceContext("xiaomi", "hyperos", 1, 34), events.single().device)
        assertEquals(DeviceContext.UNKNOWN, entry("com.a").device())
    }

    @Test
    fun alreadySurvivedAndStillUninstalledSendsNothing() {
        val e = entry("com.a").copy(survived = true)
        assertResult(resolve(e, uninstalled), none, listOf(e))
    }

    @Test
    fun survivedThenReinstalledIsReinstalled() {
        for (mode in ResolveMode.entries) {
            val e = entry("com.a").copy(survived = true)
            assertResult(resolve(e, installed(), mode), listOf(ev("com.a", TelemetryEventType.REINSTALLED)), gone)
        }
    }

    @Test
    fun sameBootIsKept() {
        val e = entry("com.a")
        assertResult(resolve(e, uninstalled, boot = "boot1"), none, listOf(e))
        assertResult(resolve(e, installed(true), boot = "boot1"), none, listOf(e))
    }

    @Test
    fun unknownBootIsKept() {
        val e = entry("com.a")
        assertResult(resolve(e, uninstalled, boot = null), none, listOf(e))
    }

    @Test
    fun incomparableBootIdsAreKept() {
        val e = entry("com.a", boot = "${BOOT_COUNT_PREFIX}3")
        assertResult(resolve(e, uninstalled, boot = "boot2"), none, listOf(e))
        // same kind, different count: a reboot
        assertEquals(1, resolve(e, uninstalled, boot = "${BOOT_COUNT_PREFIX}4").first.size)
    }

    @Test
    fun unknownPackageIsKeptUntilExpiry() {
        val e = entry("com.gone")
        assertResult(resolve(e, null), none, listOf(e))
        assertResult(resolve(entry("com.gone", age = 31.days), null), none, gone)
    }

    @Test
    fun expiredIsDroppedWithoutReport() {
        val old = entry("com.a", age = 31.days)
        assertResult(resolve(old, uninstalled), none, gone)
        assertResult(resolve(old.copy(survived = true), installed()), none, gone)
        assertResult(resolve(old, installed(true)), none, gone)
    }

    @Test
    fun bootCheckBackAtBootCompletedIsVoided() {
        val e = entry("com.a").copy(buildFingerprint = "fp")
        assertResult(resolve(e, installed(), ResolveMode.BOOT, fingerprint = "fp"), listOf(ev("com.a", TelemetryEventType.VOIDED)), gone)
    }

    @Test
    fun bootCheckUnknownFingerprintIsVoided() {
        assertResult(resolve(entry("com.a").copy(buildFingerprint = "fp"), installed(), ResolveMode.BOOT, fingerprint = null), listOf(ev("com.a", TelemetryEventType.VOIDED)), gone)
        assertResult(resolve(entry("com.a"), installed(), ResolveMode.BOOT, fingerprint = "fp"), listOf(ev("com.a", TelemetryEventType.VOIDED)), gone)
    }

    @Test
    fun bootCheckChangedFingerprintIsVoided() {
        val e = entry("com.a").copy(buildFingerprint = "old")
        assertResult(resolve(e, installed(), ResolveMode.BOOT, fingerprint = "new"), listOf(ev("com.a", TelemetryEventType.VOIDED)), gone)
    }

    @Test
    fun bootCheckIgnoresTheReinstallSignal() {
        assertResult(resolve(entry("com.a"), installed(true), ResolveMode.BOOT, fingerprint = "fp"), listOf(ev("com.a", TelemetryEventType.VOIDED)), gone)
    }

    @Test
    fun startChangedFingerprintIsVoidedWhateverTheSignal() {
        val e = entry("com.a").copy(buildFingerprint = "old")
        for (signal in listOf(true, false, null)) {
            assertResult(resolve(e, installed(signal), fingerprint = "new"), listOf(ev("com.a", TelemetryEventType.VOIDED)), gone)
        }
    }

    @Test
    fun startReinstalledAfterBootIsSurvivedAndReinstalled() {
        for (fp in listOf("fp", null)) {
            val e = entry("com.a").copy(buildFingerprint = "fp")
            assertResult(
                resolve(e, installed(true), fingerprint = fp),
                listOf(ev("com.a", TelemetryEventType.SURVIVED_REBOOT), ev("com.a", TelemetryEventType.REINSTALLED)),
                gone,
            )
        }
    }

    @Test
    fun startAmbiguousIsVoided() {
        val e = entry("com.a").copy(buildFingerprint = "fp")
        assertResult(resolve(e, installed(false), fingerprint = "fp"), listOf(ev("com.a", TelemetryEventType.VOIDED)), gone)
        assertResult(resolve(e, installed(null), fingerprint = "fp"), listOf(ev("com.a", TelemetryEventType.VOIDED)), gone)
        assertResult(resolve(entry("com.a"), installed(null)), listOf(ev("com.a", TelemetryEventType.VOIDED)), gone)
    }

    @Test
    fun entriesAreResolvedIndependently() {
        val a = entry("com.a")
        val b = entry("com.b")
        val c = entry("com.c")
        val result = resolvePending(
            listOf(a, b, c), ResolveMode.START, "boot2", null,
            mapOf("com.a" to uninstalled, "com.b" to installed(false)), now,
        )
        assertEquals(
            listOf(ev("com.a", TelemetryEventType.SURVIVED_REBOOT), ev("com.b", TelemetryEventType.VOIDED)),
            result.first,
        )
        assertEquals(listOf(a.copy(survived = true), c), result.second)
    }

    @Test
    fun entryFromAnotherDeviceIsKeptUntouched() {
        for (mode in ResolveMode.entries) for (state in listOf(uninstalled, installed(true), installed())) {
            val e = entry("com.a").copy(deviceKey = "A", buildFingerprint = "old")
            assertResult(resolve(e, state, mode, fingerprint = "new", deviceKey = "B"), none, listOf(e))
        }
    }

    @Test
    fun entryFromTheSameDeviceIsResolved() {
        val e = entry("com.a").copy(deviceKey = "A")
        assertResult(resolve(e, uninstalled, deviceKey = "A"), listOf(ev("com.a", TelemetryEventType.SURVIVED_REBOOT)), listOf(e.copy(survived = true)))
    }

    @Test
    fun entryWithoutADeviceKeyIsResolvedOnAnyDevice() {
        val legacy = entry("com.a")
        assertResult(resolve(legacy, uninstalled, deviceKey = "B"), listOf(ev("com.a", TelemetryEventType.SURVIVED_REBOOT)), listOf(legacy.copy(survived = true)))
    }

    @Test
    fun entryIsKeptUntouchedWhenTheCurrentDeviceIsUnknown() {
        val e = entry("com.a").copy(deviceKey = "A")
        assertResult(resolve(e, uninstalled, deviceKey = null), none, listOf(e))
    }

    @Test
    fun nothingIsRecordedOnAnUnknownDevice() = runTest {
        val f = Fixture()
        f.settings.setAnalyticsEnabled(true)
        val ofOtherDevice = listOf(entry("com.a").copy(deviceKey = "A"))
        f.settings.setPendingReboot(ofOtherDevice)
        f.handler.key = null

        f.packages.recordUninstalls(listOf(system("com.a"), system("com.b")), batchSize = 2)
        f.packages.recordReinstalls(listOf(system("com.a")))
        f.telemetry.flush()

        assertEquals(ofOtherDevice, f.settings.pendingRebootFlow.first())
        assertEquals(emptyList(), f.sentEvents())
    }

    @Test
    fun snapshotStatesResolveInBootMode() {
        val states = mapOf("com.a" to uninstalled, "com.b" to installed())
        val a = entry("com.a")
        val b = entry("com.b")
        val c = entry("com.c")
        val (events, remaining) = resolvePending(listOf(a, b, c), ResolveMode.BOOT, "boot2", null, states, now)
        assertEquals(listOf(ev("com.a", TelemetryEventType.SURVIVED_REBOOT), ev("com.b", TelemetryEventType.VOIDED)), events)
        assertEquals(listOf(a.copy(survived = true), c), remaining)
    }

    @Test
    fun survivedThenBackAfterOsUpdateIsDroppedSilently() {
        val e = entry("com.a").copy(survived = true, buildFingerprint = "old")
        assertResult(resolve(e, installed(), fingerprint = "new"), none, gone)
        assertResult(resolve(e, installed(), fingerprint = "old"), listOf(ev("com.a", TelemetryEventType.REINSTALLED)), gone)
    }

    @Test
    fun reinstallBeforeARebootVoidsTheUninstall() {
        val expected = listOf(TelemetryEventType.VOIDED, TelemetryEventType.REINSTALLED)
        assertEquals(expected, reinstallEventTypes(entry("com.a"), "boot1"))
        assertEquals(expected, reinstallEventTypes(entry("com.a"), null))
        assertEquals(expected, reinstallEventTypes(entry("com.a"), "${BOOT_COUNT_PREFIX}3"))
    }

    @Test
    fun reinstallAfterAnUnreportedRebootAlsoReportsTheSurvival() {
        assertEquals(
            listOf(TelemetryEventType.SURVIVED_REBOOT, TelemetryEventType.REINSTALLED),
            reinstallEventTypes(entry("com.a"), "boot2"),
        )
    }

    @Test
    fun reinstallAfterAReportedSurvivalIsOnlyAReinstall() {
        assertEquals(listOf(TelemetryEventType.REINSTALLED), reinstallEventTypes(entry("com.a").copy(survived = true), "boot2"))
    }

    @Test
    fun undoingAnUninstallSendsAVoid() = runTest {
        val f = Fixture()
        f.settings.setAnalyticsEnabled(true)
        f.packages.recordUninstalls(listOf(system("com.a")), batchSize = 1)
        f.packages.recordReinstalls(listOf(system("com.a")))
        f.telemetry.flush()

        assertEquals(listOf("uninstalled", "voided", "reinstalled"), f.sentEvents())
        assertEquals(gone, f.settings.pendingRebootFlow.first())
    }

    @Test
    fun uninstallingDoesNotWaitForARunningCheck() = runTest {
        val f = Fixture(gated = true)
        f.settings.setAnalyticsEnabled(true)
        val old = f.pending("com.a", "com.b", "com.c")
        f.handler.boot = "boot2"
        val check = launch { f.packages.resolveSurvivors(listOf(system("com.a", false), system("com.b", false), system("com.c", false))) }
        f.started.await()

        // The check is stuck sending; both must finish anyway.
        f.packages.recordReinstalls(listOf(system("com.b")))
        f.packages.recordUninstalls(listOf(system("com.c"), system("com.d")), batchSize = 2)
        assertEquals(false, check.isCompleted)
        f.gate.complete(Unit)
        check.join()

        // com.a is resolved, com.b stays removed, and the new uninstalls are not mistaken for the old one.
        val pending = f.settings.pendingRebootFlow.first()
        assertEquals(listOf("com.a", "com.c", "com.d"), pending.map { it.pkg })
        assertEquals(old.first().copy(survived = true), pending.first())
        assertEquals(listOf("boot2" to false, "boot2" to false), pending.drop(1).map { it.bootId to it.survived })
    }

    @Test
    fun turningAnalyticsOffDuringACheckKeepsThePendingListEmpty() = runTest {
        val f = Fixture(gated = true)
        f.settings.setAnalyticsEnabled(true)
        f.pending("com.a")
        f.handler.boot = "boot2"
        val check = launch { f.packages.resolveSurvivors(listOf(system("com.a", false))) }
        f.started.await()

        f.settings.setAnalyticsEnabled(false)
        f.packages.clearPending()
        f.gate.complete(Unit)
        check.join()

        assertEquals(gone, f.settings.pendingRebootFlow.first())
    }

    @Test
    fun turningAnalyticsOffDuringAnUninstallRecordsNothing() = runTest {
        val f = Fixture()
        f.settings.setAnalyticsEnabled(true)
        val (reading, proceed) = f.holdBootId()
        val recording = launch { f.packages.recordUninstalls(listOf(system("com.a")), batchSize = 1) }
        reading.await()

        f.settings.setAnalyticsEnabled(false)
        f.packages.clearPending()
        proceed.complete(Unit)
        recording.join()

        f.assertNothingLeft()
    }

    @Test
    fun turningAnalyticsOffDuringAReinstallRecordsNothing() = runTest {
        val f = Fixture()
        f.settings.setAnalyticsEnabled(true)
        f.pending("com.a")
        val (reading, proceed) = f.holdBootId()
        val recording = launch { f.packages.recordReinstalls(listOf(system("com.a"))) }
        reading.await()

        f.settings.setAnalyticsEnabled(false)
        val clearing = launch(start = CoroutineStart.UNDISPATCHED) { f.packages.clearPending() }
        proceed.complete(Unit)
        recording.join()
        clearing.join()

        f.assertNothingLeft()
    }

    private fun system(pkg: String, installed: Boolean = true) =
        AppInfo(PackageDetails(packageName = pkg, installed = installed, isSystem = true))

    /** Talks to a server that (when [gated]) answers only once [gate] completes. */
    private inner class Fixture(gated: Boolean = false) {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>().apply { if (!gated) complete(Unit) }
        private val payloads = mutableListOf<String>()
        val handler = FakeHandler().apply { boot = "boot1" }
        val settings = CantaSettings(MemoryStorage())
        private val client = HttpClient(MockEngine { request ->
            started.complete(Unit)
            gate.await()
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            body["payload"]?.let { payloads += it.jsonPrimitive.content }
            respond("{\"challenge\":\"00112233445566778899aabbccddeeff.1790000000\",\"sig\":\"abcd\"}")
        })
        val telemetry = Telemetry(client, "android", CoroutineScope(Job()), { settings.analyticsEnabledFlow.first() })
        val packages = PackageTelemetry(
            handler, telemetry, settings, PublishedScores(client, MemoryStorage(), conditional = true),
            object : Clock {
                override fun now() = this@PackageTelemetryTest.now
            },
        )

        /** Makes the next read of the boot id wait: completes the first when it starts, continues on the second. */
        fun holdBootId(): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
            val reading = CompletableDeferred<Unit>()
            val proceed = CompletableDeferred<Unit>()
            handler.onBootId = { reading.complete(Unit); proceed.await() }
            return reading to proceed
        }

        /** Also when analytics is turned on again: nothing from before may be sent then. */
        suspend fun assertNothingLeft() {
            assertEquals(gone, settings.pendingRebootFlow.first())
            settings.setAnalyticsEnabled(true)
            telemetry.flush()
            assertEquals(emptyList(), sentEvents())
        }

        fun sentEvents() = payloads.flatMap { Json.parseToJsonElement(it).jsonObject["events"]!!.jsonArray }
            .map { it.jsonObject["e"]!!.jsonPrimitive.content }

        suspend fun pending(vararg pkgs: String) = pkgs.map { entry(it) }.also { settings.setPendingReboot(it) }
    }

    @Test
    fun pendingEntriesMatchOnPackageAndDevice() {
        val a = entry("com.a").copy(deviceKey = "A")
        assertEquals(true, a.isFor("com.a", "A"))
        assertEquals(false, a.isFor("com.a", "B"))
        assertEquals(false, a.isFor("com.b", "A"))
        assertEquals(true, entry("com.a").isFor("com.a", "B"))
    }
}
