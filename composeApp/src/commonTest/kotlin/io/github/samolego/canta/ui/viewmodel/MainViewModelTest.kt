package io.github.samolego.canta.ui.viewmodel

import io.github.samolego.canta.CANTA_PACKAGE_NAME
import io.github.samolego.canta.core.CantaDevice
import io.github.samolego.canta.core.DeviceConnectionFailure
import io.github.samolego.canta.core.DeviceDiscovery
import io.github.samolego.canta.core.RootAccess
import io.github.samolego.canta.data.CantaSettings
import io.github.samolego.canta.generated.resources.Res
import io.github.samolego.canta.generated.resources.auth_required
import io.github.samolego.canta.generated.resources.auth_required_description
import io.github.samolego.canta.generated.resources.cannot_uninstall_canta
import io.github.samolego.canta.generated.resources.device_no_longer_available
import io.github.samolego.canta.generated.resources.device_unreachable
import io.github.samolego.canta.generated.resources.root_denied
import io.github.samolego.canta.testing.FakeHandler
import io.github.samolego.canta.testing.FakePlatform
import io.github.samolego.canta.testing.MemoryStorage
import io.github.samolego.canta.testing.offlineBloatRepository
import io.github.samolego.canta.ui.AppsType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.jetbrains.compose.resources.getString
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private val handler = FakeHandler()
    private val platform = FakePlatform()
    private val settings = CantaSettings(MemoryStorage())

    /**
     * Compose resources read a string file on an IO thread the first time, so
     * the view model's coroutines would finish at an unpredictable moment.
     * Cached strings resolve synchronously, keeping the view model on the
     * test dispatcher.
     */
    private fun runVmTest(body: suspend TestScope.() -> Unit): TestResult = runTest {
        listOf(
            Res.string.cannot_uninstall_canta,
            Res.string.auth_required,
            Res.string.auth_required_description,
            Res.string.device_no_longer_available,
            Res.string.root_denied,
            Res.string.device_unreachable,
        ).forEach { getString(it) }
        body()
    }

    private suspend fun mainViewModel(): Pair<MainViewModel, AppListViewModel> {
        val appList = AppListViewModel(handler, offlineBloatRepository())
        val main = MainViewModel(handler, platform, settings, appList)
        return main to appList
    }

    @Test
    fun cantaNeverUninstallsItself() = runVmTest {
        val (main, appList) = mainViewModel()
        appList.selectedApps.addAll(listOf("com.a", CANTA_PACKAGE_NAME))

        main.applyToSelected(AppsType.INSTALLED)

        assertEquals(listOf(getString(Res.string.cannot_uninstall_canta)), platform.shownMessages)
        assertTrue(handler.uninstallCalls.isEmpty())
        assertNull(main.dialog)
    }

    @Test
    fun uninstallIsConfirmedFirstAndReportsSuccess() = runVmTest {
        handler.resettable += "com.a"
        val (main, appList) = mainViewModel()
        appList.selectedApps.add("com.a")

        main.applyToSelected(AppsType.INSTALLED)
        assertEquals(MainDialog.ConfirmUninstall(appCount = 1, canResetToFactory = true), main.dialog)
        assertTrue(handler.uninstallCalls.isEmpty(), "nothing happens before confirming")

        main.onUninstallConfirmed(resetToFactory = true)
        assertEquals(listOf(listOf("com.a") to true), handler.uninstallCalls)
        assertEquals(MainDialog.Success(count = 1, isReinstall = false), main.dialog)
    }

    @Test
    fun rejectedUninstallIsReportedEvenWhenSuccessDialogsAreHidden() = runVmTest {
        settings.setHideSuccessDialog(true)
        handler.failing += "com.b"
        val (main, appList) = mainViewModel()
        appList.selectedApps += "com.b"

        main.applyToSelected(AppsType.INSTALLED)
        main.onUninstallConfirmed(resetToFactory = false)

        val result = assertIs<MainDialog.OperationIncomplete>(main.dialog)
        assertEquals(0, result.succeeded)
        assertEquals(listOf("com.b"), result.unconfirmedPackages)
        assertFalse(result.isReinstall)
    }

    @Test
    fun mixedUninstallDoesNotShowASuccessOnlyDialog() = runVmTest {
        handler.failing += "com.b"
        val (main, appList) = mainViewModel()
        appList.selectedApps.addAll(listOf("com.a", "com.b"))

        main.applyToSelected(AppsType.INSTALLED)
        main.onUninstallConfirmed(resetToFactory = false)

        val result = assertIs<MainDialog.OperationIncomplete>(main.dialog)
        assertEquals(1, result.succeeded)
        assertEquals(listOf("com.b"), result.unconfirmedPackages)
        assertFalse(result.isReinstall)
    }

    @Test
    fun reinstallSkipsConfirmationAndHiddenSuccessDialogStaysHidden() = runVmTest {
        settings.setHideSuccessDialog(true)
        val (main, appList) = mainViewModel()
        appList.selectedApps.add("com.a")

        main.applyToSelected(AppsType.UNINSTALLED)

        assertEquals(listOf(listOf("com.a")), handler.reinstallCalls)
        assertNull(main.dialog)
    }

    @Test
    fun nothingIsAppliedUntilBiometricsSucceed() = runVmTest {
        settings.setConfirmBeforeUninstall(false)
        settings.setAuthEnabled(true)
        val (main, appList) = mainViewModel()
        appList.selectedApps.add("com.a")

        main.applyToSelected(AppsType.INSTALLED)
        assertTrue(platform.biometricRequested)
        assertTrue(handler.uninstallCalls.isEmpty())

        platform.approveBiometric()
        assertEquals(listOf(listOf("com.a") to false), handler.uninstallCalls)
    }

    /** Starts uninstalling "com.a" on a rooted device, with [shizuku] authorized and root [chosen] or not. */
    private suspend fun uninstallOnRooted(shizuku: Boolean = false, chosen: Boolean = false): Pair<MainViewModel, AppListViewModel> {
        handler.authorized = shizuku
        handler.supportsRoot = true
        handler.useRoot = chosen
        val (main, appList) = mainViewModel()
        appList.selectedApps.add("com.a")
        main.applyToSelected(AppsType.INSTALLED)
        return main to appList
    }

    /** Makes root checks wait until the result is completed, which cancelling the check cancels too. */
    private fun holdRootCheck() = CompletableDeferred<RootAccess>().also { answer ->
        handler.onCheckRoot = {
            try {
                answer.await()
            } catch (e: CancellationException) {
                answer.cancel()
                throw e
            }
        }
    }

    @Test
    fun grantedRootContinuesWithThePendingUninstall() = runVmTest {
        val (main, _) = uninstallOnRooted()
        assertEquals(MainDialog.ShizukuSetup(), main.dialog)

        handler.onCheckRoot = { RootAccess.Granted }
        main.tryRoot()

        assertTrue(handler.useRoot)
        assertIs<MainDialog.ConfirmUninstall>(main.dialog)
        main.onUninstallConfirmed(resetToFactory = false)
        assertEquals(listOf(listOf("com.a") to false), handler.uninstallCalls)
    }

    @Test
    fun refusedRootIsExplainedAndCanBeTriedAgain() = runVmTest {
        val (main, _) = uninstallOnRooted()

        main.tryRoot()
        assertEquals(MainDialog.ShizukuSetup(rootFailure = RootAccess.Denied), main.dialog)

        handler.onCheckRoot = { RootAccess.Granted }
        main.tryRoot()
        assertIs<MainDialog.ConfirmUninstall>(main.dialog)
    }

    @Test
    fun workingRootIsUsedWithoutShizuku() = runVmTest {
        handler.onCheckRoot = { RootAccess.Granted }
        val (main, _) = uninstallOnRooted(shizuku = false, chosen = true)
        assertIs<MainDialog.ConfirmUninstall>(main.dialog)
    }

    @Test
    fun lostRootStopsBeforeAnythingChangesEvenIfShizukuIsReady() = runVmTest {
        settings.setConfirmBeforeUninstall(false)
        handler.onCheckRoot = { RootAccess.HelperFailed }

        val (main, _) = uninstallOnRooted(shizuku = true, chosen = true)

        assertEquals(MainDialog.ShizukuSetup(rootLost = true, rootFailure = RootAccess.HelperFailed), main.dialog)
        assertTrue(handler.uninstallCalls.isEmpty())
    }

    @Test
    fun cancellingTheCheckBeforeABatchStartsNothing() = runVmTest {
        settings.setConfirmBeforeUninstall(false)
        val answer = holdRootCheck()
        val (main, _) = uninstallOnRooted(chosen = true)
        assertEquals(MainDialog.CheckingRoot, main.dialog, "blocks the list while checking")

        main.dismissDialog()

        assertTrue(answer.isCancelled)
        assertNull(main.dialog)
        assertTrue(handler.uninstallCalls.isEmpty())
    }

    @Test
    fun cantaSelectedDuringTheCheckIsStillRefused() = runVmTest {
        settings.setConfirmBeforeUninstall(false)
        val answer = holdRootCheck()
        val (main, appList) = uninstallOnRooted(chosen = true)

        appList.selectedApps.add(CANTA_PACKAGE_NAME)
        answer.complete(RootAccess.Granted)

        assertEquals(listOf(getString(Res.string.cannot_uninstall_canta)), platform.shownMessages)
        assertTrue(handler.uninstallCalls.isEmpty())
        assertNull(main.dialog)
    }

    @Test
    fun closingTheSetupDialogCancelsItsRootCheck() = runVmTest {
        val (main, _) = uninstallOnRooted()
        val answer = holdRootCheck()

        main.tryRoot()
        assertEquals(MainDialog.ShizukuSetup(checkingRoot = true), main.dialog)
        main.onShizukuSetupClosed(proceed = false)

        assertTrue(answer.isCancelled, "otherwise root would be turned on later")
        assertFalse(handler.useRoot)
        assertNull(main.dialog)
        assertTrue(handler.uninstallCalls.isEmpty())
    }

    @Test
    fun choosingShizukuNeverFallsBackToRoot() = runVmTest {
        val (main, _) = uninstallOnRooted(chosen = true)
        handler.onCheckRoot = { error("must not try root") }
        handler.authorizationAnswer = false

        main.onShizukuSetupClosed(proceed = true)
        assertNull(main.dialog)
        assertTrue(handler.uninstallCalls.isEmpty())

        handler.onCheckRoot = { RootAccess.Denied }
        main.applyToSelected(AppsType.INSTALLED)
        handler.authorizationAnswer = true
        main.onShizukuSetupClosed(proceed = true)
        assertFalse(handler.useRoot)
        assertIs<MainDialog.ConfirmUninstall>(main.dialog)
    }

    @Test
    fun rootSwitchStaysOffWhenRootIsRefused() = runVmTest {
        val (main, _) = mainViewModel()

        main.setUseRoot(true)

        assertFalse(main.enablingRoot)
        assertFalse(handler.useRoot)
        assertEquals(listOf(getString(Res.string.root_denied)), platform.shownMessages)
    }

    @Test
    fun rootSwitchTurnsOffWithoutTryingRoot() = runVmTest {
        handler.useRoot = true
        handler.onCheckRoot = { error("must not try root") }
        val (main, _) = mainViewModel()

        main.setUseRoot(false)

        assertFalse(handler.useRoot)
    }

    @Test
    fun setupDialogCanTryRootWhileTheSwitchIsWaiting() = runVmTest {
        val (main, _) = uninstallOnRooted()
        val switchAnswer = holdRootCheck()
        main.setUseRoot(true)
        assertTrue(main.enablingRoot)

        handler.onCheckRoot = { RootAccess.Granted }
        main.tryRoot()

        assertTrue(switchAnswer.isCancelled)
        assertFalse(main.enablingRoot)
        assertIs<MainDialog.ConfirmUninstall>(main.dialog)
    }

    @Test
    fun failedConnectionIsExplainedAndTheChooserStaysOpen() = runVmTest {
        val device = CantaDevice(id = "serial", displayName = "Phone")
        val adbHandler = FakeHandler(authorized = false, deviceDiscovery = DeviceDiscovery.List).apply {
            devices = listOf(device)
            connectFailure = DeviceConnectionFailure.DeviceUnavailable
        }
        val appList = AppListViewModel(adbHandler, offlineBloatRepository())
        val main = MainViewModel(adbHandler, platform, settings, appList)
        assertEquals(MainDialog.DeviceChooser(devices = listOf(device)), main.dialog, "opens with discovered devices")

        main.selectDevice(device)

        assertEquals(listOf(getString(Res.string.device_no_longer_available)), platform.shownMessages)
        assertIs<MainDialog.DeviceChooser>(main.dialog)
        assertTrue(appList.apps.isEmpty(), "no apps without a device")

        adbHandler.connectFailure = null
        main.selectDevice(device)

        assertNull(main.dialog, "chooser closes once connected")
        assertFalse(appList.apps.isEmpty(), "apps load after connecting")
    }
}
