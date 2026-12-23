package com.chipherlock.app

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import android.widget.RemoteViews

/**
 * PATCH 8 — autofill that asks for authentication first.
 *
 * Before: the service read the vault directly, but the vault is always locked
 * while another app is on screen, so nothing was ever filled.
 *
 * Now: this service never touches the vault. For a login screen it shows one row,
 * "Unlock CipherLock to fill". Tapping it opens AutofillAuthActivity, which asks
 * for a fingerprint (or the Master Key), looks up the matching logins and returns
 * them. Nothing is decrypted until the user has authenticated, every time.
 */
class ChipherLockAutofillService : AutofillService() {

    override fun onFillRequest(
        request: FillRequest,
        cancellationSignal: CancellationSignal,
        callback: FillCallback
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) { callback.onSuccess(null); return }

        val structure = request.fillContexts.lastOrNull()?.structure
            ?: return callback.onSuccess(null)
        val callingPackage = structure.activityComponent?.packageName
            ?: return callback.onSuccess(null)

        // Never offer to fill CipherLock's own screens, and do nothing without a vault.
        if (callingPackage == packageName || !VaultKeyManager.isEnrolled(this)) {
            return callback.onSuccess(null)
        }

        val parsed = AutofillFields.parse(structure)
        val passwordId = parsed.passwordId ?: return callback.onSuccess(null)

        // The system adds the screen structure to this intent, so it must be mutable.
        val flags = PendingIntent.FLAG_CANCEL_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        val authIntent = PendingIntent.getActivity(
            this, request.id, Intent(this, AutofillAuthActivity::class.java), flags
        ).intentSender

        val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, "Unlock CipherLock to fill")
        }
        val ids = listOfNotNull(parsed.usernameId, passwordId).toTypedArray()

        callback.onSuccess(
            FillResponse.Builder()
                .setAuthentication(ids, authIntent, presentation)
                .build()
        )
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        callback.onSuccess()
    }
}
