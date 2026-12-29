package io.github.samolego.canta.core

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PermissionInfoCompat
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import io.github.samolego.canta.util.LogUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AndroidCantaPlatform(
    private val context: Context,
) : CantaPlatform {

    companion object {
        private const val TAG = "AndroidCantaPlatform"

        /**
         * Runtime permission some Chinese ROMs (HyperOS, ...) require for
         * listing apps, on top of `QUERY_ALL_PACKAGES`. Unknown to other ROMs.
         */
        private const val GET_INSTALLED_APPS = "com.android.permission.GET_INSTALLED_APPS"
    }

    @Volatile
    private var biometricActivity: FragmentActivity? = null

    private var appListLauncher: ActivityResultLauncher<String>? = null

    /**
     * The answer to the app list prompt; null until asked. Kept once answered,
     * so a user who declined isn't asked on every reload. Main thread only.
     */
    private var appListAnswer: CompletableDeferred<Boolean>? = null

    /** Attach the activity (from `onCreate`); used for biometric and permission prompts. */
    fun attachActivity(activity: FragmentActivity) {
        biometricActivity = activity
        appListLauncher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            LogUtils.i(TAG, "App list permission granted: $granted")
            appListAnswer?.complete(granted)
        }
    }

    /** Detach the activity when it is destroyed. */
    fun detachActivity(activity: FragmentActivity) {
        if (biometricActivity === activity) {
            biometricActivity = null
            appListLauncher = null
        }
        // A recreated activity still gets the answer; a finished one never will.
        if (activity.isFinishing && appListAnswer?.isCompleted == false) {
            appListAnswer?.complete(false)
            appListAnswer = null
        }
    }

    /**
     * On ROMs that hide other apps until the user agrees (#399), asks for that
     * and waits for the answer. Returns right away everywhere else, and when
     * there is no activity to ask from.
     */
    suspend fun requestAppListAccess() = withContext(Dispatchers.Main) {
        if (!needsAppListPermission()) return@withContext
        val answer = appListAnswer ?: run {
            val launcher = appListLauncher ?: return@withContext
            CompletableDeferred<Boolean>().also {
                appListAnswer = it
                launcher.launch(GET_INSTALLED_APPS)
            }
        }
        if (!answer.await()) LogUtils.w(TAG, "No permission to list apps; the app list will be incomplete")
    }

    private fun needsAppListPermission(): Boolean {
        if (ContextCompat.checkSelfPermission(context, GET_INSTALLED_APPS) == PackageManager.PERMISSION_GRANTED) return false
        return try {
            val permission = context.packageManager.getPermissionInfo(GET_INSTALLED_APPS, 0)
            PermissionInfoCompat.getProtection(permission) == PermissionInfo.PROTECTION_DANGEROUS
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    override fun showMessage(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    override fun openUrl(url: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            // The exception's message holds the URL, whose query can hold a crash report.
            LogUtils.e(TAG, "No app to open '${url.substringBefore('?')}'")
            false
        }
    }

    override fun requireBiometric(title: String, subtitle: String, onSuccess: () -> Unit) {
        val activity = biometricActivity
        if (activity == null) {
            // Fail closed: skipping authentication would bypass the setting.
            LogUtils.e(TAG, "No FragmentActivity attached; cannot authenticate")
            return
        }
        val executor = ContextCompat.getMainExecutor(context)

        // Android 9 and 10 only support device credential together with BIOMETRIC_WEAK.
        val biometricType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        } else {
            BiometricManager.Authenticators.BIOMETRIC_WEAK
        }

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(
                biometricType or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            .build()

        val biometricPrompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    LogUtils.e(
                        TAG,
                        "Biometric error. Code: $errorCode, message: $errString"
                    )
                }

                override fun onAuthenticationFailed() {
                    LogUtils.w(TAG, "Biometric authentication failed!")
                }
            })

        biometricPrompt.authenticate(promptInfo)
    }

    override fun copyToClipboard(text: String): Boolean {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("Canta", text))
        return true
    }

    override fun readClipboard(): String? {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).text?.toString()
    }
}