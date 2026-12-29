package io.github.samolego.canta.core

import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.fragment.app.FragmentActivity
import io.github.samolego.canta.util.LogUtils

class AndroidCantaPlatform(
    private val context: Context,
) : CantaPlatform {

    companion object {
        private const val TAG = "AndroidCantaPlatform"
    }

    @Volatile
    private var biometricActivity: FragmentActivity? = null

    /** Attach the activity (from `onCreate`); used for biometric prompts. */
    fun attachActivity(activity: FragmentActivity) {
        biometricActivity = activity
    }

    /** Detach the activity when it is destroyed. */
    fun detachActivity(activity: FragmentActivity) {
        if (biometricActivity === activity) {
            biometricActivity = null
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

        fun promptWith(authenticators: Int) = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators)

        // BIOMETRIC_STRONG | DEVICE_CREDENTIAL throws IllegalArgumentException
        // on API 29 and below (https://github.com/samolego/Canta/issues/420),
        // so fall back to the credential-compatible weak set there, and to
        // strong-only if even that is rejected by the device.
        val promptInfo = try {
            promptWith(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                else
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } catch (e: IllegalArgumentException) {
            LogUtils.w(TAG, "Credential combo rejected, falling back to strong biometrics only")
            try {
                promptWith(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            } catch (e: IllegalArgumentException) {
                LogUtils.e(TAG, "No supported authenticator combination on this device")
                return
            }
        }.build()

        // Nothing to authenticate against: there is no enrolled biometric
        // sensor or credential, so prompting would only error out and block
        // uninstalling forever. Continue without authentication.
        val authenticators = promptInfo.allowedAuthenticators
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        // androidx canAuthenticate(int) handles the API-level mapping itself;
        // isKeyguardSecure covers the credential half of the combo on API 29,
        // where androidx cannot see credentials.
        val enrolled = BiometricManager.from(context)
            .canAuthenticate(authenticators) !=
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ||
            keyguard.isKeyguardSecure
        if (!enrolled) {
            LogUtils.w(TAG, "No biometrics or credential enrolled; continuing without authentication")
            onSuccess()
            return
        }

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