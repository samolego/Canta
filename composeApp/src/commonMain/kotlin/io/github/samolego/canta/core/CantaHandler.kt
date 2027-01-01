package io.github.samolego.canta.core

import androidx.compose.ui.graphics.ImageBitmap
import io.github.samolego.canta.data.app.AppInfo
import io.github.samolego.canta.packages.OperationResult
import io.github.samolego.canta.util.DeviceContext
import kotlinx.coroutines.flow.Flow

/**
 * Status of the privileged runtime (Shizuku / Sui on Android). Doesn't cover
 * direct root access, which can only be tried; see [RootAccess].
 */
enum class PrivilegeStatus {
    /** Privileged runtime is running and Canta is authorized. */
    ACTIVE,

    /** Runtime is running but hasn't authorized Canta yet. */
    NOT_AUTHORIZED,

    /** Runtime is installed but its service isn't running. */
    NOT_RUNNING,

    /** No privileged runtime is installed (always the case on desktop and web). */
    NOT_AVAILABLE
}

/**
 * OS-specific flavor of [DeviceConnectionFailure.AccessDenied], so the UI
 * can point at the real fix (udev rules on Linux, WinUSB driver on Windows)
 * instead of generic replug advice.
 */
enum class UsbAccessHint {
    Generic,
    LinuxUdev,
    WindowsDriver,
}

/**
 * Why connecting to a device failed. Carried from the handler to the UI so
 * failures can be explained instead of silently reloading the device list.
 */
sealed interface DeviceConnectionFailure {
    /** The OS/browser refused to open the device (e.g. WebUSB access denied). */
    data class AccessDenied(val hint: UsbAccessHint = UsbAccessHint.Generic) : DeviceConnectionFailure

    /** The device is already open, e.g. claimed by another tab or program. */
    data class DeviceBusy(val hint: UsbAccessHint = UsbAccessHint.Generic) : DeviceConnectionFailure

    /** The selected device disappeared from discovery. */
    data object DeviceUnavailable : DeviceConnectionFailure

    /** Canta's on-device helper couldn't be placed or verified on the device. */
    data object HelperUnavailable : DeviceConnectionFailure

    /** The device runs an Android version older than Canta supports. */
    data object UnsupportedAndroidVersion : DeviceConnectionFailure

    /** The platform cannot reach devices at all (e.g. no WebUSB support). */
    data object UnsupportedBrowser : DeviceConnectionFailure

    /** Anything else, with the technical detail for diagnosis. */
    data class Unknown(val detail: String) : DeviceConnectionFailure
}

/**
 * A physical device that Canta can manage over ADB (desktop) or WebUSB (web).
 *
 * @param id opaque identifier used to reconnect ([CantaHandler.selectDevice]).
 * @param displayName human-readable name (model, or serial when unknown).
 * @param detail secondary line (usually the serial), or null.
 */
data class CantaDevice(
    val id: String,
    val displayName: String,
    val detail: String? = null,
)

/**
 * An Android user or profile (e.g. a work profile) on the device, whose apps
 * Canta can manage.
 *
 * @param id the Android user id (0 is the main user).
 * @param name the user's display name; may be empty.
 */
data class DeviceUser(
    val id: Int,
    val name: String,
)

/** How the user picks the device Canta manages. */
enum class DeviceDiscovery {
    /** Always the local device (Android, through Shizuku or root access). */
    None,

    /** Canta lists reachable devices itself (desktop, through ADB). */
    List,

    /** A system picker grants access to and selects a device (web, the WebUSB chooser). */
    SystemPicker,
}

/**
 * Abstract contract that takes care of the platform-specific, low-level
 * operations: loading installed/uninstalled apps and uninstalling/reinstalling.
 *
 * Each target provides its own implementation:
 *  - Android: powered by Shizuku + hidden API bypass, or by root access.
 *  - Desktop: powered by ADB (dadb).
 *  - Web/WASM: powered by WebUSB (ya-webadb).
 *
 * Operations report their real outcome: they return once the device has
 * answered, not when the command was merely dispatched.
 */
interface CantaHandler {
    /**
     * Whether the device is connected (desktop, web) or Shizuku authorized
     * Canta (Android). Says nothing about root access; see [usesRoot].
     */
    val isAuthorized: Boolean

    /** State of the privileged runtime; only meaningful on Android (Shizuku). */
    val privilegeStatus: PrivilegeStatus
        get() = if (isAuthorized) PrivilegeStatus.ACTIVE else PrivilegeStatus.NOT_AVAILABLE

    /** Installed apps and apps uninstalled for the user (still on the device). */
    suspend fun loadApps(): List<AppInfo>

    /**
     * Icons for the apps from the last [loadApps], as (package name, icon)
     * pairs streamed in display order, so the list can show before they are
     * all rendered: in-process on Android, by the on-device helper over ADB.
     * Fails if loading breaks off; without a failure, an app that got no icon
     * has none.
     *
     * @param skip packages whose icons the caller already has (or knows are
     *   missing); they are not rendered or decoded again.
     */
    fun loadIcons(skip: Set<String> = emptySet()): Flow<Pair<String, ImageBitmap>>

    /** Whether [packageName] is an updated system app that can be reset to its factory version. */
    suspend fun canResetToFactory(packageName: String): Boolean

    /**
     * Uninstalls [packageNames] for the user, optionally resetting updated
     * system apps to their factory version first. Emits one result per
     * package as each one completes.
     */
    fun uninstallApps(packageNames: List<String>, resetToFactory: Boolean = false): Flow<OperationResult>

    /** Reinstalls apps previously uninstalled for the user; one result per package. */
    fun reinstallApps(packageNames: List<String>): Flow<OperationResult>

    /**
     * The device's boot id (changes on every boot), or null when it can't be
     * read. Used to tell whether a reboot happened since an uninstall.
     */
    suspend fun bootId(): String? = null

    /**
     * The device's build fingerprint, or null when it can't be read. Only compared
     * locally to tell an OS update from anything else; never sent.
     */
    suspend fun buildFingerprint(): String? = null

    /**
     * Identifies the connected device (a hash, never sent) so pending uninstalls are only
     * resolved against the device they happened on; null when it can't be read. A handler that
     * always talks to the same device returns a constant.
     */
    suspend fun deviceKey(): String? = null

    /**
     * Whether [packageName] was (re)installed for the current user after the
     * current boot started, or null when the platform can't tell.
     */
    suspend fun installedSinceBoot(packageName: String): Boolean? = null

    /**
     * Coarse description of the connected device (brand, ROM family and
     * version, Android API level), or null when it can't be read.
     */
    suspend fun deviceContext(): DeviceContext? = null

    /** Whether the given package is on the device (installed or uninstalled for the user). */
    suspend fun packageExists(packageName: String): Boolean

    /**
     * Opens the system's app details (App info) page for [packageName]:
     * the Settings screen on Android itself, the on-device Settings screen
     * over ADB elsewhere. Only called for installed apps.
     */
    suspend fun openAppDetails(packageName: String) {}

    /**
     * Requests authorization from the privileged runtime (Android: the
     * Shizuku permission prompt). Only used where [deviceDiscovery] is
     * [DeviceDiscovery.None].
     * If it is granted, Canta also stops using root access.
     */
    suspend fun requestAuthorization() {}

    /** Whether the user can choose root access instead of the privileged runtime (Android). */
    val supportsRoot: Boolean
        get() = false

    /**
     * Whether the user chose root access. Apps are then changed through it
     * whatever [isAuthorized] says, so call [checkRoot] before every batch.
     */
    suspend fun usesRoot(): Boolean = false

    /** Tries root access, which may make the root manager ask the user. Changes nothing. */
    suspend fun checkRoot(): RootAccess = RootAccess.Denied

    /** Like [checkRoot], but if it works, root access is used from now on ([usesRoot]). */
    suspend fun requestRoot(): RootAccess = RootAccess.Denied

    /** Goes back to the privileged runtime. */
    suspend fun stopUsingRoot() {}

    /** How the device is chosen; see [DeviceDiscovery]. */
    val deviceDiscovery: DeviceDiscovery
        get() = DeviceDiscovery.None

    /** Whether the user must pick a device before apps can load. */
    val requiresDeviceSelection: Boolean
        get() = deviceDiscovery != DeviceDiscovery.None

    /** Devices available for selection ([DeviceDiscovery.List] only). */
    suspend fun availableDevices(): List<CantaDevice> = emptyList()

    /** Connects to a device previously returned by [availableDevices]. */
    suspend fun selectDevice(device: CantaDevice) {}

    /**
     * Opens the system device picker and connects to the chosen device
     * ([DeviceDiscovery.SystemPicker] only). Returns null when cancelled/failed.
     */
    suspend fun pickSystemDevice(): CantaDevice? = null

    /** Users and profiles on the device whose apps can be managed; empty when the choice doesn't exist (Android). */
    suspend fun availableUsers(): List<DeviceUser> = emptyList()

    /** The id of the user whose apps are managed, or null when there is no choice. Not persisted. */
    val selectedUserId: Int?
        get() = null

    /** Switches to the user [id] from [availableUsers]; apps must then be reloaded. */
    suspend fun selectUser(id: Int) {}

    /**
     * Whether the platform can reach devices at all. Web returns false when
     * the browser has no WebUSB support; everything else defaults to true.
     */
    val connectionSupported: Boolean
        get() = true

    /** Why the last connection attempt failed, if any, so the UI can explain it. */
    val lastConnectionFailure: DeviceConnectionFailure?
        get() = null
}
