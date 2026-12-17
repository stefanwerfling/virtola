package app.virtola

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock

/**
 * Asks the user to unlock with what the phone offers: fingerprint, face, or
 * the screen lock (PIN, pattern, password). Android checks it, so Virtola
 * never sees it.
 *
 * Before Android 11 only the screen lock is asked for; activities using this
 * must pass their onActivityResult to [onActivityResult].
 */
object UserAuth {
    private const val REQUEST = 0x5a17
    private var pending: ((Boolean) -> Unit)? = null

    /** Elapsed realtime of the last successful unlock, 0 if none. */
    @Volatile var lastSuccess = 0L
        private set

    /** Whether a screen lock is set; without one nothing can be checked. */
    fun deviceSecure(context: Context) =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    fun authenticate(activity: Activity, title: String, subtitle: String?, done: (Boolean) -> Unit) {
        if (!deviceSecure(activity)) return done(false)
        val finish = { ok: Boolean ->
            if (ok) lastSuccess = SystemClock.elapsedRealtime()
            done(ok)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val prompt = BiometricPrompt.Builder(activity)
                .setTitle(title)
                .apply { if (subtitle != null) setSubtitle(subtitle) }
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                )
                .build()
            prompt.authenticate(
                CancellationSignal(),
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = finish(true)
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = finish(false)
                },
            )
        } else {
            @Suppress("DEPRECATION")
            val intent = activity.getSystemService(KeyguardManager::class.java)
                ?.createConfirmDeviceCredentialIntent(title, subtitle)
                ?: return finish(true) // no lock: nothing to confirm
            pending = finish
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQUEST)
        }
    }

    /** True if the result was this one's. */
    fun onActivityResult(requestCode: Int, resultCode: Int): Boolean {
        if (requestCode != REQUEST) return false
        pending?.invoke(resultCode == Activity.RESULT_OK)
        pending = null
        return true
    }
}
