package io.github.samolego.canta.ui.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.samolego.canta.CANTA_PACKAGE_NAME
import io.github.samolego.canta.core.CantaDevice
import io.github.samolego.canta.core.CantaHandler
import io.github.samolego.canta.core.CantaPlatform
import io.github.samolego.canta.core.DeviceDiscovery
import io.github.samolego.canta.core.RootAccess
import io.github.samolego.canta.data.CantaSettings
import io.github.samolego.canta.generated.resources.Res
import io.github.samolego.canta.generated.resources.auth_required
import io.github.samolego.canta.generated.resources.auth_required_description
import io.github.samolego.canta.generated.resources.cannot_uninstall_canta
import io.github.samolego.canta.generated.resources.device_unreachable
import io.github.samolego.canta.ui.AppsType
import io.github.samolego.canta.ui.dialog.failureMessage
import io.github.samolego.canta.ui.dialog.message
import io.github.samolego.canta.util.Verdict
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString

/** The dialog the main screen is showing; at most one at a time. */
sealed interface MainDialog {
    data class ConfirmUninstall(
        val appCount: Int,
        val canResetToFactory: Boolean,
        /** The community reports that at least one of the apps can cause a bootloop. */
        val bootloopRisk: Boolean = false,
    ) : MainDialog
    data class Success(val count: Int, val isReinstall: Boolean) : MainDialog
    data class OperationIncomplete(val succeeded: Int, val unconfirmedPackages: List<String>, val isReinstall: Boolean) : MainDialog
    /** Trying the chosen root access; keeps the selection from changing meanwhile. */
    data object CheckingRoot : MainDialog
    /** Nothing can be changed yet: set up Shizuku, or use root access instead. */
    data class ShizukuSetup(
        /** Root access is chosen but didn't work this time. */
        val rootLost: Boolean = false,
        val checkingRoot: Boolean = false,
        /** Why root access didn't work, if it was tried. */
        val rootFailure: RootAccess? = null,
    ) : MainDialog
    data class DeviceChooser(val devices: List<CantaDevice> = emptyList(), val isLoading: Boolean = false) : MainDialog
}

private val MainDialog?.isCheckingRoot: Boolean
    get() = this is MainDialog.CheckingRoot || (this is MainDialog.ShizukuSetup && checkingRoot)

/**
 * Drives the main screen's flows: connecting to a device and the
 * authorize → confirm → authenticate → uninstall/reinstall sequence, exposing
 * the current step as [dialog]. Also runs the settings' root switch, as it
 * tries root access the same way.
 */
class MainViewModel(
    private val handler: CantaHandler,
    private val platform: CantaPlatform,
    private val settings: CantaSettings,
    private val appList: AppListViewModel,
) : ViewModel() {

    var dialog by mutableStateOf<MainDialog?>(null)
        private set

    /** What to do once the pending connection/authorization succeeds. */
    private var afterConnect: (suspend () -> Unit)? = null

    /** The running root check, wherever it was started from. */
    private var rootCheck: Job? = null

    /** Whether the settings switch is waiting for root access. */
    var enablingRoot by mutableStateOf(false)
        private set

    init {
        if (handler.requiresDeviceSelection && !handler.isAuthorized) {
            openDeviceChooser { appList.loadApps() }
        } else {
            appList.loadApps()
        }
    }

    fun dismissDialog() {
        // So that root access granted later changes nothing and can't start what was just dismissed.
        if (dialog.isCheckingRoot) rootCheck?.cancel()
        dialog = null
        afterConnect = null
    }

    /** The FAB: uninstall ([AppsType.INSTALLED]) or reinstall the selected apps. */
    fun applyToSelected(type: AppsType) {
        viewModelScope.launch {
            if (dialog.isCheckingRoot || refusesSelection()) return@launch
            // Authorizing can take a while, so look at the selection again after it.
            whenAuthorized { if (!refusesSelection()) confirm(type) }
        }
    }

    /** Canta can't change itself; tells the user if it's selected. */
    private suspend fun refusesSelection(): Boolean {
        if (CANTA_PACKAGE_NAME !in appList.selectedApps) return false
        platform.showMessage(getString(Res.string.cannot_uninstall_canta))
        return true
    }

    private suspend fun whenAuthorized(action: suspend () -> Unit) {
        when {
            handler.usesRoot() -> {
                rootCheck = currentCoroutineContext().job
                dialog = MainDialog.CheckingRoot
                val access = handler.checkRoot()
                rootCheck = null // This job goes on to change apps, which must not be cancelled.
                dialog = null
                if (access == RootAccess.Granted) {
                    action()
                } else {
                    afterConnect = action
                    dialog = MainDialog.ShizukuSetup(rootLost = true, rootFailure = access)
                }
            }
            handler.isAuthorized -> action()
            handler.requiresDeviceSelection -> openDeviceChooser(action)
            else -> {
                afterConnect = action
                dialog = MainDialog.ShizukuSetup()
            }
        }
    }

    /** [MainDialog.ShizukuSetup] closed; [proceed] requests the Shizuku permission. */
    fun onShizukuSetupClosed(proceed: Boolean) {
        val action = afterConnect
        dismissDialog()
        if (!proceed || action == null) return
        viewModelScope.launch {
            handler.requestAuthorization()
            // Not root access: the user just chose Shizuku instead.
            if (handler.isAuthorized) action() else platform.showMessage(getString(Res.string.device_unreachable))
        }
    }

    /** Tries root access from [MainDialog.ShizukuSetup], continuing with the pending action if it works. */
    fun tryRoot() {
        if (dialog !is MainDialog.ShizukuSetup || dialog.isCheckingRoot) return
        rootCheck?.cancel() // Possibly the settings switch's; this one replaces it.
        rootCheck = viewModelScope.launch {
            updateSetup { copy(checkingRoot = true, rootFailure = null) }
            val access = handler.requestRoot()
            if (access == RootAccess.Granted) {
                val action = afterConnect
                rootCheck = null // This job goes on to change apps, which must not be cancelled.
                dismissDialog()
                action?.invoke()
            } else {
                updateSetup { copy(checkingRoot = false, rootFailure = access) }
            }
        }
    }

    /** The settings switch; root access is only turned on if it works. */
    fun setUseRoot(enabled: Boolean) {
        if (enablingRoot) return
        rootCheck = viewModelScope.launch {
            if (!enabled) {
                handler.stopUsingRoot()
                return@launch
            }
            enablingRoot = true
            try {
                val access = handler.requestRoot()
                if (access != RootAccess.Granted) platform.showMessage(getString(access.failureMessage))
            } finally {
                enablingRoot = false
            }
        }
    }

    private fun updateSetup(update: MainDialog.ShizukuSetup.() -> MainDialog.ShizukuSetup) {
        (dialog as? MainDialog.ShizukuSetup)?.let { dialog = it.update() }
    }

    private suspend fun confirm(type: AppsType) {
        if (type == AppsType.INSTALLED && settings.confirmBeforeUninstallFlow.first()) {
            val selected = appList.selectedApps.toList()
            if (selected.isEmpty()) return
            dialog = MainDialog.ConfirmUninstall(
                appCount = selected.size,
                canResetToFactory = selected.any { handler.canResetToFactory(it) },
                bootloopRisk = selected.any { appList.scores.value[it]?.verdict == Verdict.BOOTLOOP },
            )
        } else {
            authenticateAndApply(type, resetToFactory = false)
        }
    }

    fun onUninstallConfirmed(resetToFactory: Boolean) {
        dialog = null
        viewModelScope.launch { authenticateAndApply(AppsType.INSTALLED, resetToFactory) }
    }

    private suspend fun authenticateAndApply(type: AppsType, resetToFactory: Boolean) {
        if (settings.authEnabledFlow.first()) {
            platform.requireBiometric(
                title = getString(Res.string.auth_required),
                subtitle = getString(Res.string.auth_required_description),
            ) { viewModelScope.launch { apply(type, resetToFactory) } }
        } else {
            apply(type, resetToFactory)
        }
    }

    private suspend fun apply(type: AppsType, resetToFactory: Boolean) {
        val summary = appList.applyToSelected(type, resetToFactory)
        val isReinstall = type == AppsType.UNINSTALLED
        when {
            summary.unconfirmedPackages.isNotEmpty() -> {
                dialog = MainDialog.OperationIncomplete(
                    succeeded = summary.succeeded,
                    unconfirmedPackages = summary.unconfirmedPackages,
                    isReinstall = isReinstall,
                )
            }
            summary.succeeded > 0 && !settings.hideSuccessDialogFlow.first() -> {
                dialog = MainDialog.Success(count = summary.succeeded, isReinstall = isReinstall)
            }
        }
    }

    // Device selection (desktop, web).

    private fun openDeviceChooser(then: suspend () -> Unit) {
        afterConnect = then
        dialog = MainDialog.DeviceChooser()
        if (handler.deviceDiscovery == DeviceDiscovery.List) refreshDevices()
    }

    fun refreshDevices() {
        viewModelScope.launch {
            updateChooser { copy(isLoading = true) }
            val devices = handler.availableDevices()
            updateChooser { copy(devices = devices, isLoading = false) }
        }
    }

    fun selectDevice(device: CantaDevice) = connect {
        handler.selectDevice(device)
        handler.isAuthorized
    }

    fun pickSystemDevice() = connect { handler.pickSystemDevice() != null }

    private fun connect(attempt: suspend () -> Boolean) {
        viewModelScope.launch {
            updateChooser { copy(isLoading = true) }
            if (attempt()) {
                val action = afterConnect
                dismissDialog()
                action?.invoke()
            } else {
                updateChooser { copy(isLoading = false) }
                handler.lastConnectionFailure?.let { platform.showMessage(it.message()) }
                if (handler.deviceDiscovery == DeviceDiscovery.List) refreshDevices()
            }
        }
    }

    private fun updateChooser(update: MainDialog.DeviceChooser.() -> MainDialog.DeviceChooser) {
        (dialog as? MainDialog.DeviceChooser)?.let { dialog = it.update() }
    }
}
