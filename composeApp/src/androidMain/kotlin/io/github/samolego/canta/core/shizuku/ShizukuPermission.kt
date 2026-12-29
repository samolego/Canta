package io.github.samolego.canta.core.shizuku

import android.content.pm.PackageManager
import io.github.samolego.canta.core.PrivilegeStatus
import io.github.samolego.canta.util.LogUtils
import rikka.shizuku.Shizuku
import rikka.sui.Sui

object ShizukuPermission {
    private const val SHIZUKU_PACKAGE_NAME = "moe.shizuku.privileged.api"
    private const val SHIZUKU_CODE = 0xCA07A

    private val TAG: String = ShizukuPermission::class.java.simpleName
    // Written from Shizuku's binder threads.
    @Volatile
    private var binderStatus = Shizuku.pingBinder()

    init {
        Shizuku.addBinderDeadListener { binderStatus = false }
        Shizuku.addBinderReceivedListener { binderStatus = true }
    }

    /**
     * Requests the Shizuku permission, reporting the result to
     * [onPermissionResult] (immediately if already decided). Call from the
     * main thread only!
     */
    fun requestShizukuPermission(onPermissionResult: (Int) -> Unit) {
        if (!checkRequirements()) {
            LogUtils.i(
                TAG,
                "Shizuku permission result: ping: ${Shizuku.pingBinder()}, preV11: ${Shizuku.isPreV11()}"
            )
            onPermissionResult(PackageManager.PERMISSION_DENIED)
        } else if (isPermissionGranted()) {
            LogUtils.i(
                TAG,
                "Shizuku permission result: ${Shizuku.checkSelfPermission()}, sui status: ${Sui.isSui()}"
            )
            onPermissionResult(PackageManager.PERMISSION_GRANTED)
        } else {
            LogUtils.i(TAG, "Requesting shizuku permission")
            val listener = object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    if (requestCode != SHIZUKU_CODE) return
                    // One-shot: otherwise listeners pile up and old callbacks re-fire.
                    Shizuku.removeRequestPermissionResultListener(this)
                    onPermissionResult(grantResult)
                }
            }
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(SHIZUKU_CODE)
        }
    }

    /** Whether Shizuku (or Sui) is up and supports runtime permissions. */
    private fun isRunning(): Boolean = binderStatus && !Shizuku.isPreV11()

    private fun checkRequirements(): Boolean {
        return isRunning() && !Shizuku.shouldShowRequestPermissionRationale()
    }

    /** Sui needs this check too: having its binder doesn't mean the user allowed Canta (#98). */
    private fun isPermissionGranted(): Boolean {
        return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Doesn't look at the "denied" flag [checkRequirements] uses: Shizuku caches
     * it, so it would hide a permission granted later in the Shizuku/Sui app.
     */
    fun isCantaAuthorized(): Boolean {
        return isRunning() && isPermissionGranted()
    }

    fun privilegeStatus(packageManager: PackageManager): PrivilegeStatus {
        if (isCantaAuthorized()) return PrivilegeStatus.ACTIVE
        // Before the package lookup: Sui is a Magisk module, with no app to find.
        if (isRunning()) return PrivilegeStatus.NOT_AUTHORIZED
        return try {
            packageManager.getPackageInfo(SHIZUKU_PACKAGE_NAME, 0)
            // Installed (the lookup above succeeded) but the service isn't up.
            PrivilegeStatus.NOT_RUNNING
        } catch (e: PackageManager.NameNotFoundException) {
            PrivilegeStatus.NOT_AVAILABLE
        }
    }
}