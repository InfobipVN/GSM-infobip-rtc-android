package com.infobip.uisdk.internal

import android.content.Context

/**
 * Persists the active push-registration identity and a separate pending-unregister identity.
 *
 * [setActiveIdentity] never overwrites [getPendingIdentity], so a later login cannot erase
 * the identity that still needs Infobip `disablePushNotification`.
 *
 * When disable fails (or an account switch leaves a previous identity), [getPendingToken] keeps
 * the WebRTC token needed to retry Infobip disable even after a new login overwrote [cachedToken].
 */
internal object PushRegistrationStore {

    private const val PREFS_NAME = "infobip_uisdk_push_registration"
    private const val KEY_ACTIVE_IDENTITY = "identity"
    private const val KEY_PENDING_UNREGISTER = "pending_unregister"
    private const val KEY_PENDING_IDENTITY = "pending_identity"
    private const val KEY_PENDING_TOKEN = "pending_token"

    fun getActiveIdentity(context: Context): String? =
        prefs(context).getString(KEY_ACTIVE_IDENTITY, null)?.takeIf { it.isNotBlank() }

    fun setActiveIdentity(context: Context, identity: String) {
        prefs(context)
            .edit()
            .putString(KEY_ACTIVE_IDENTITY, identity.trim())
            .apply()
    }

    fun clearActiveIdentity(context: Context) {
        prefs(context).edit().remove(KEY_ACTIVE_IDENTITY).apply()
    }

    fun isPendingUnregister(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PENDING_UNREGISTER, false)

    fun getPendingIdentity(context: Context): String? =
        prefs(context).getString(KEY_PENDING_IDENTITY, null)?.takeIf { it.isNotBlank() }
            // Legacy: older builds stored pending identity in KEY_ACTIVE_IDENTITY only.
            ?: if (isPendingUnregister(context)) getActiveIdentity(context) else null

    fun getPendingToken(context: Context): String? =
        prefs(context).getString(KEY_PENDING_TOKEN, null)?.takeIf { it.isNotBlank() }

    fun markPendingUnregister(
        context: Context,
        identity: String?,
        token: String? = null,
    ) {
        val existingIdentity = getPendingIdentity(context)
        val editor = prefs(context).edit().putBoolean(KEY_PENDING_UNREGISTER, true)
        val trimmedIdentity = identity?.trim()?.takeIf { it.isNotBlank() }
        val trimmedToken = token?.trim()?.takeIf { it.isNotBlank() }

        if (trimmedIdentity != null) {
            editor.putString(KEY_PENDING_IDENTITY, trimmedIdentity)
            when {
                trimmedToken != null -> editor.putString(KEY_PENDING_TOKEN, trimmedToken)
                // Different identity without a token must not keep the previous identity's token.
                trimmedIdentity != existingIdentity -> editor.remove(KEY_PENDING_TOKEN)
                // Same identity, no new token: keep any token already stored for retry.
            }
        } else if (trimmedToken != null) {
            editor.putString(KEY_PENDING_TOKEN, trimmedToken)
        }

        editor.apply()
    }

    fun clearPendingUnregister(context: Context) {
        prefs(context)
            .edit()
            .putBoolean(KEY_PENDING_UNREGISTER, false)
            .remove(KEY_PENDING_IDENTITY)
            .remove(KEY_PENDING_TOKEN)
            .apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
