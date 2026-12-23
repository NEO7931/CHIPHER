package com.chipherlock.app

import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity

object VaultAuthManager {

    // The session lasts until markLocked(): the app locks when it leaves the foreground, not on a timer.
    @Volatile private var lastUnlockMs: Long = 0L

    fun isUnlocked(): Boolean =
        VaultKeyManager.isUnlocked() && lastUnlockMs != 0L

    fun markUnlocked() { lastUnlockMs = System.currentTimeMillis() }

    fun markLocked() {
        lastUnlockMs = 0L
        VaultKeyManager.lockVault()
    }

    fun shouldGate(): Boolean = !isUnlocked()

    // PATCH 10 — which authenticator combinations Android accepts depends on its version.
    //   Android 11+ (API 30+): strong biometric OR the screen lock (PIN/pattern), also with a CryptoObject.
    //   Android 8-10 (API 26-29): strong biometric only. DEVICE_CREDENTIAL, alone or combined,
    //   makes the prompt throw IllegalArgumentException, and those versions also need a
    //   negative button ("Use Master Key") instead.
    private fun authenticators(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
        else
            BiometricManager.Authenticators.BIOMETRIC_STRONG

    private fun needsNegativeButton(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R

    private fun buildInfo(
        title: CharSequence,
        subtitle: CharSequence,
        confirmationRequired: Boolean,
        negativeText: String
    ): BiometricPrompt.PromptInfo {
        val b = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators())
            .setConfirmationRequired(confirmationRequired)
        if (needsNegativeButton()) b.setNegativeButtonText(negativeText)
        return b.build()
    }

    fun canAuthenticate(ctx: Context): Boolean = try {
        BiometricManager.from(ctx).canAuthenticate(authenticators()) ==
                BiometricManager.BIOMETRIC_SUCCESS
    } catch (_: Exception) { false }

    // ── CryptoObject-bound prompt — use this for vault unlock ────────────────
    //
    // Pass the Cipher from VaultKeyManager.getBioDecryptCipher() as the cryptoObject.
    // After onSuccess fires, call VaultKeyManager.unlockWithBiometric(result.cryptoObject!!.cipher!!, ctx).
    //
    // The hardware only completes the Cipher operation if biometric auth succeeds
    // right now for this specific operation. There is no session flag to bypass.

    fun promptWithCryptoObject(
        activity:     FragmentActivity,
        cryptoObject: BiometricPrompt.CryptoObject,
        title:        String = "Unlock CipherLock vault",
        subtitle:     String = "Authenticate to view saved passwords",
        onSuccess:    (BiometricPrompt.AuthenticationResult) -> Unit,
        onFallback:   () -> Unit = {},
        onError:      (Int, CharSequence) -> Unit = { _, _ -> }
    ) {
        val executor = androidx.core.content.ContextCompat.getMainExecutor(activity)

        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                markUnlocked()
                LockoutCounter.reset(activity)
                onSuccess(result)
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                // PATCH 3 — cancels and system errors are not Master Key guesses.
                when (errorCode) {
                    BiometricPrompt.ERROR_NO_BIOMETRICS,
                    BiometricPrompt.ERROR_HW_NOT_PRESENT,
                    BiometricPrompt.ERROR_HW_UNAVAILABLE,
                    BiometricPrompt.ERROR_NEGATIVE_BUTTON -> onFallback()
                    else -> onError(errorCode, errString)
                }
            }
            override fun onAuthenticationFailed() {
                // PATCH 3 — Android already rate-limits biometric attempts itself;
                // the Master Key lockout only counts wrong Master Keys.
            }
        }

        try {
            val info = buildInfo(title, subtitle, true, "Use Master Key")
            BiometricPrompt(activity, executor, callback).authenticate(info, cryptoObject)
        } catch (_: Exception) {
            // PATCH 10 — a prompt that cannot start must never crash the app or leave the
            // caller waiting (LoginScreen sets authInProgress, which pauses the session lock).
            onFallback()
        }
    }

    // ── Plain prompt — use this for confirm-before-action dialogs only ────────
    //
    // Do NOT use this for vault unlock. Use promptWithCryptoObject() instead.

    fun prompt(
        activity:  FragmentActivity,
        title:     String = "Confirm identity",
        subtitle:  String = "Authentication required",
        onSuccess: () -> Unit,
        onError:   (Int, CharSequence) -> Unit = { _, _ -> }
    ) {
        // PATCH 10 — say so instead of failing silently when nothing can confirm the user.
        if (!canAuthenticate(activity)) {
            onError(
                BiometricPrompt.ERROR_NO_BIOMETRICS,
                "Confirming needs a fingerprint, face unlock or screen lock set up in Android settings."
            )
            return
        }

        val executor = androidx.core.content.ContextCompat.getMainExecutor(activity)

        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                LockoutCounter.reset(activity)
                onSuccess()
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                // PATCH 3 — cancels and system errors are not Master Key guesses.
                onError(errorCode, errString)
            }
            override fun onAuthenticationFailed() {
                // PATCH 3 — Android already rate-limits biometric attempts itself;
                // the Master Key lockout only counts wrong Master Keys.
            }
        }

        try {
            val info = buildInfo(title, subtitle, false, "Cancel")
            BiometricPrompt(activity, executor, callback).authenticate(info)
        } catch (_: Exception) {
            onError(BiometricPrompt.ERROR_HW_UNAVAILABLE, "Could not start the confirmation prompt.")
        }
    }
}
