package com.infobip.uisdk.internal

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.infobip.uisdk.InfobipCallConfig
import com.infobip.uisdk.InfobipTokenProvider
import com.infobip.uisdk.internal.push.IncomingCallNotifier
import com.infobip.uisdk.internal.push.IncomingCallRingtonePlayer
import com.infobip.uisdk.model.AudioRoute
import com.infobip.uisdk.model.AudioRouteIds
import com.infobip.uisdk.model.AudioRouteType
import com.infobip.uisdk.model.CallEndCode
import com.infobip.uisdk.model.CallEndedBy
import com.infobip.uisdk.model.CallNetworkQuality
import com.infobip.uisdk.model.CallParticipant
import com.infobip.uisdk.model.CallSession
import com.infobip.uisdk.model.CallState
import com.infobip.uisdk.model.CallType
import com.infobip.webrtc.sdk.api.InfobipRTC
import com.infobip.webrtc.sdk.api.call.Call
import com.infobip.webrtc.sdk.api.call.IncomingWebrtcCall
import com.infobip.webrtc.sdk.api.call.WebrtcCall
import com.infobip.webrtc.sdk.api.event.call.CallEarlyMediaEvent
import com.infobip.webrtc.sdk.api.event.call.CallEstablishedEvent
import com.infobip.webrtc.sdk.api.event.call.CallHangupEvent
import com.infobip.webrtc.sdk.api.event.call.CallRingingEvent
import com.infobip.webrtc.sdk.api.event.call.ErrorEvent
import com.infobip.webrtc.sdk.api.event.call.ReconnectedEvent
import com.infobip.webrtc.sdk.api.event.call.ReconnectingEvent
import com.infobip.webrtc.sdk.api.event.call.RemoteDisconnectedEvent
import com.infobip.webrtc.sdk.api.event.call.RemoteReconnectedEvent
import com.infobip.webrtc.sdk.api.event.listener.IncomingCallEventListener
import com.infobip.webrtc.sdk.api.event.listener.WebrtcCallEventListener
import com.infobip.webrtc.sdk.api.exception.ExpiredTokenException
import com.infobip.webrtc.sdk.api.exception.InvalidTokenException
import com.infobip.webrtc.sdk.api.model.ErrorCode
import com.infobip.webrtc.sdk.api.model.device.AudioDevice
import com.infobip.webrtc.sdk.api.model.device.AudioDeviceType
import com.infobip.webrtc.sdk.api.model.network.NetworkQuality
import com.infobip.webrtc.sdk.api.options.WebrtcCallOptions
import com.infobip.webrtc.sdk.api.model.push.Status
import com.infobip.webrtc.sdk.api.request.CallWebrtcRequest
import com.infobip.webrtc.sdk.impl.DefaultInfobipRTC
import com.infobip.webrtc.sdk.impl.event.listener.DefaultWebrtcCallEventListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class InfobipRtcCallRepository(
    private val appContext: Context,
    private val config: InfobipCallConfig,
    private val subscriberIdentityStore: SubscriberIdentityStore,
) {
    private val _activeSession = MutableStateFlow<CallSession?>(null)
    val activeSession: StateFlow<CallSession?> = _activeSession.asStateFlow()

    private val infobipRtc: InfobipRTC
        get() = InfobipRTC.getInstance()

    private var activeCall: WebrtcCall? = null
    private var incomingCall: IncomingWebrtcCall? = null
    private var cachedToken: String? = null
    private var registeredIdentity: String? = null

    private var lastOutgoingDestination: String? = null
    private var lastOutgoingCustomData: Map<String, String> = emptyMap()
    private var lastOutgoingDisplayName: String? = null

    /** True when this device initiated hangup / decline; consumed in [onHangup]. */
    private var localHangupRequested: Boolean = false

    private val tokenProvider: InfobipTokenProvider?
        get() = config.tokenProvider

    /** Serializes Infobip push disable/enable so init retry cannot race a new login. */
    private val pushRegistrationMutex = Mutex()

    /**
     * Guards in-memory subscriber fields against a late [onPushUnregisterSuccess] wiping a
     * newer [registerSubscriber] that ran while Infobip disable was in flight.
     */
    private val subscriberStateLock = Any()

    /** Keeps outgoing calls from reusing a socket opened with a previous token. */
    private val connectionTokenGuard = ActiveConnectionTokenGuard(
        isConnected = ::isRtcConnected,
        disconnect = ::disconnectActiveConnection,
    )

    /** Bumped on every [registerSubscriber]; compared when applying unregister success. */
    private var subscriberGeneration: Int = 0

    /**
     * Caches the logged-in subscriber. Always tears down any previous Infobip push/socket
     * registration first (same or different identity; best-effort) so every register is a
     * fresh registration. Failures are persisted as pending-unregister.
     */
    suspend fun registerSubscriber(identity: String, displayName: String, token: String) {
        require(identity.isNotBlank()) { "identity must not be blank." }
        require(token.isNotBlank()) { "token must not be blank." }
        val trimmedIdentity = identity.trim()
        val trimmedToken = token.trim()

        pushRegistrationMutex.withLock {
            val (memoryIdentity, previousToken, generationAtStart) =
                synchronized(subscriberStateLock) {
                    Triple(
                        subscriberIdentityStore.getIdentity(),
                        cachedToken,
                        subscriberGeneration,
                    )
                }
            // SubscriberIdentityStore is in-memory only; after process death the previous
            // push identity still lives in prefs.
            val previousIdentity = memoryIdentity
                ?: PushRegistrationStore.getActiveIdentity(appContext)

            if (previousIdentity != null) {
                Log.i(
                    TAG,
                    "Registering subscriber $trimmedIdentity;" +
                        " clearing previous Infobip push registration first" +
                        " (previous=$previousIdentity)",
                )
                // Ignore stale pushes until registerForIncomingCalls() finishes.
                // Socket teardown happens once in registerForActiveConnection() to avoid
                // double-disconnect leaving the Infobip gateway unable to accept calls.
                IncomingCallsEnabledStore.setEnabled(appContext, false)
                disablePushRegistrationLocked(
                    identity = previousIdentity,
                    token = previousToken,
                    reason = "registerSubscriber",
                    forPendingRetry = false,
                    generationAtStart = generationAtStart,
                ).onFailure { error ->
                    Log.w(
                        TAG,
                        "Failed to disable previous subscriber before register" +
                            " (identity=$previousIdentity); continuing with new registration",
                        error,
                    )
                }
            }

            synchronized(subscriberStateLock) {
                subscriberGeneration++
                subscriberIdentityStore.save(trimmedIdentity, displayName)
                cachedToken = trimmedToken
                // Always invalidate so registerForIncomingCalls reconnects with this token.
                registeredIdentity = null
            }
            PushRegistrationStore.setActiveIdentity(appContext, trimmedIdentity)
        }
    }

    fun updateToken(token: String) {
        require(token.isNotBlank()) { "token must not be blank." }
        synchronized(subscriberStateLock) {
            cachedToken = token.trim()
        }
    }

    /**
     * Logout / force-logout teardown.
     *
     * Always disconnects the active connection and clears the local incoming-calls gate.
     * Disables Infobip push and only clears token/identity after that succeeds. On failure,
     * persists a pending-unregister flag for retry on next init / [clearSubscriber] /
     * [registerForIncomingCalls].
     */
    suspend fun clearSubscriber(
        identity: String? = null,
        token: String? = null,
    ): Result<Unit> {
        IncomingCallNotifier.dismiss(appContext)
        OutgoingCallWaitingRingtonePlayer.stop()

        // Snapshot before any await so a concurrent registerSubscriber is detectable.
        val generationAtStart = synchronized(subscriberStateLock) { subscriberGeneration }

        // Clear gate immediately (before teardown waits) so in-flight FCM is ignored and a
        // later late gate-off cannot undo a newer registerForIncomingCalls that ran during wait.
        IncomingCallsEnabledStore.setEnabled(appContext, false)
        // Invalidate immediately so the next registerForIncomingCalls always reconnects,
        // even when Infobip disable fails and keeps identity/token for retry.
        synchronized(subscriberStateLock) {
            registeredIdentity = null
        }

        localHangupRequested = true
        declineCall(incomingCall, reason = "clearSubscriber.incoming")
        hangupCall(activeCall, reason = "clearSubscriber.active")
        releaseOrphanedInfobipCalls(reason = "clearSubscriber")
        waitForCallTeardown()
        incomingCall = null
        activeCall = null
        _activeSession.value = null
        localHangupRequested = false

        lastOutgoingDestination = null
        lastOutgoingCustomData = emptyMap()
        lastOutgoingDisplayName = null

        val stillSameSubscriber = synchronized(subscriberStateLock) {
            subscriberGeneration == generationAtStart
        }
        if (stillSameSubscriber) {
            disconnectActiveConnection()
            (infobipRtc as? DefaultInfobipRTC)?.let { waitUntilActiveConnectionDisconnected(it) }
        } else {
            Log.i(
                TAG,
                "Skipping socket disconnect after clearSubscriber:" +
                    " newer registerSubscriber ran during teardown" +
                    " (genAtStart=$generationAtStart)",
            )
        }

        return pushRegistrationMutex.withLock {
            disablePushRegistrationLocked(
                identity = identity,
                token = token,
                reason = "clearSubscriber",
                forPendingRetry = false,
                generationAtStart = generationAtStart,
            )
        }
    }

    /**
     * Best-effort retry when a previous [clearSubscriber] could not disable Infobip push.
     * Safe to call on SDK init and before re-registration.
     */
    suspend fun retryPendingUnregister(): Result<Unit> =
        pushRegistrationMutex.withLock { retryPendingUnregisterLocked() }

    private suspend fun retryPendingUnregisterLocked(): Result<Unit> {
        if (!PushRegistrationStore.isPendingUnregister(appContext)) {
            return Result.success(Unit)
        }
        Log.i(TAG, "Retrying pending push unregister")
        val generationAtStart = synchronized(subscriberStateLock) { subscriberGeneration }
        return disablePushRegistrationLocked(
            reason = "pendingUnregisterRetry",
            forPendingRetry = true,
            generationAtStart = generationAtStart,
        )
    }

    private suspend fun disablePushRegistrationLocked(
        identity: String? = null,
        token: String? = null,
        reason: String,
        forPendingRetry: Boolean,
        generationAtStart: Int,
    ): Result<Unit> {
        val resolvedIdentity = resolveUnregisterIdentity(identity, forPendingRetry)
        val resolvedToken = resolveUnregisterToken(token, resolvedIdentity)
        if (resolvedToken.isNullOrBlank()) {
            if (resolvedIdentity != null) {
                PushRegistrationStore.markPendingUnregister(
                    appContext,
                    resolvedIdentity,
                    token = null,
                )
            }
            val message =
                "No token: cannot disable push notifications" +
                    " (reason=$reason, identity=$resolvedIdentity, " +
                    "hasTokenProvider=${tokenProvider != null})"
            logUnregisterFailure(
                status = "NO_TOKEN",
                description = message,
                identity = resolvedIdentity,
            )
            return Result.failure(IllegalStateException(message))
        }

        val result = runCatching {
            suspendCancellableCoroutine { continuation ->
                infobipRtc.disablePushNotification(resolvedToken, appContext) { disableResult ->
                    continuation.resume(disableResult)
                }
            }
        }.getOrElse { error ->
            if (resolvedIdentity != null) {
                PushRegistrationStore.markPendingUnregister(
                    appContext,
                    resolvedIdentity,
                    token = resolvedToken,
                )
            }
            logUnregisterFailure(
                status = "EXCEPTION",
                description = error.message ?: error.toString(),
                identity = resolvedIdentity,
            )
            return Result.failure(error)
        }

        if (result.status != Status.SUCCESS) {
            PushRegistrationStore.markPendingUnregister(
                appContext,
                resolvedIdentity,
                token = resolvedToken,
            )
            val description = result.description ?: "Failed to disable push notifications"
            logUnregisterFailure(
                status = result.status?.name ?: "FAILURE",
                description = description,
                identity = resolvedIdentity,
            )
            return Result.failure(IllegalStateException(description))
        }

        onPushUnregisterSuccess(
            unregisteredIdentity = resolvedIdentity,
            reason = reason,
            generationAtStart = generationAtStart,
            forPendingRetry = forPendingRetry,
        )
        return Result.success(Unit)
    }

    /**
     * Clears pending / active prefs and in-memory subscriber state only when they still
     * belong to [unregisteredIdentity] and no newer [registerSubscriber] ran while disable
     * was in flight (see [subscriberGeneration]).
     *
     * Pending-retry success only clears the pending flag: the user may already have called
     * [registerSubscriber] again (often the same identity), and wiping that live session
     * would break the following [registerForIncomingCalls].
     */
    private fun onPushUnregisterSuccess(
        unregisteredIdentity: String?,
        reason: String,
        generationAtStart: Int,
        forPendingRetry: Boolean,
    ) {
        val pendingIdentity = PushRegistrationStore.getPendingIdentity(appContext)
        if (PushRegistrationStore.isPendingUnregister(appContext)) {
            if (pendingIdentity == null || pendingIdentity == unregisteredIdentity) {
                PushRegistrationStore.clearPendingUnregister(appContext)
            }
            // else pending belongs to a different identity — keep retrying that one
        }

        if (forPendingRetry) {
            Log.i(
                TAG,
                "Successfully unregistered push notifications" +
                    " (reason=$reason, identity=$unregisteredIdentity," +
                    " pushConfigId=${config.pushConfigId}," +
                    " appVersion=${appVersionName()};" +
                    " local subscriber kept)",
            )
            return
        }

        val generationNow = synchronized(subscriberStateLock) {
            if (subscriberGeneration != generationAtStart) {
                subscriberGeneration
            } else {
                if (
                    unregisteredIdentity != null &&
                    PushRegistrationStore.getActiveIdentity(appContext) == unregisteredIdentity
                ) {
                    PushRegistrationStore.clearActiveIdentity(appContext)
                }

                val currentIdentity = subscriberIdentityStore.getIdentity()
                if (unregisteredIdentity != null && currentIdentity == unregisteredIdentity) {
                    subscriberIdentityStore.clear()
                    cachedToken = null
                    registeredIdentity = null
                }
                null
            }
        }

        if (generationNow != null) {
            Log.i(
                TAG,
                "Infobip push unregistered but local subscriber kept" +
                    " (newer registerSubscriber while disable was in flight;" +
                    " reason=$reason, identity=$unregisteredIdentity," +
                    " genNow=$generationNow, genAtStart=$generationAtStart)",
            )
        } else {
            Log.i(
                TAG,
                "Successfully unregistered push notifications" +
                    " (reason=$reason, identity=$unregisteredIdentity," +
                    " pushConfigId=${config.pushConfigId}," +
                    " appVersion=${appVersionName()})",
            )
        }
    }

    private fun resolveUnregisterIdentity(
        identity: String?,
        forPendingRetry: Boolean,
    ): String? {
        identity?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        if (forPendingRetry) {
            return PushRegistrationStore.getPendingIdentity(appContext)
                ?: PushRegistrationStore.getActiveIdentity(appContext)
        }
        return subscriberIdentityStore.getIdentity()
            ?: PushRegistrationStore.getActiveIdentity(appContext)
            ?: PushRegistrationStore.getPendingIdentity(appContext)
    }

    private suspend fun resolveUnregisterToken(
        token: String?,
        identity: String?,
    ): String? {
        token?.trim()?.takeIf { it.isNotBlank() }?.let { return it }

        // Token saved when a prior disable failed / account switch — survives a newer login.
        val pendingIdentity = PushRegistrationStore.getPendingIdentity(appContext)
        val pendingToken = PushRegistrationStore.getPendingToken(appContext)
        if (
            !pendingToken.isNullOrBlank() &&
            (identity == null || pendingIdentity == null || pendingIdentity == identity)
        ) {
            return pendingToken
        }

        // Never reuse the cached token for a different identity (e.g. pending Alice while Bob is logged in).
        val (currentIdentity, cached) = synchronized(subscriberStateLock) {
            subscriberIdentityStore.getIdentity() to cachedToken
        }
        val cacheBelongsToTarget =
            identity == null || currentIdentity == null || currentIdentity == identity
        if (cacheBelongsToTarget) {
            cached?.takeIf { it.isNotBlank() }?.let { return it }
        }

        val provider = tokenProvider ?: return null
        val resolvedIdentity = identity ?: return null
        return runCatching {
            provider.getToken(resolvedIdentity).trim().takeIf { it.isNotBlank() }
        }.onFailure { error ->
            Log.w(TAG, "Failed to fetch token for push unregister (identity=$resolvedIdentity)", error)
        }.getOrNull()
    }

    private fun logUnregisterFailure(
        status: String,
        description: String,
        identity: String?,
    ) {
        Log.w(
            TAG,
            "Failed to unregister push notifications:" +
                " status=$status" +
                " description=$description" +
                " identity=$identity" +
                " pushConfigId=${config.pushConfigId}" +
                " appVersion=${appVersionName()}" +
                " timestamp=${System.currentTimeMillis()}",
        )
    }

    private fun appVersionName(): String =
        runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "unknown" }

    private fun isRtcConnected(): Boolean =
        (infobipRtc as? DefaultInfobipRTC)?.isConnected == true

    // Uses impl DefaultInfobipRTC.disconnect(); not exposed on public InfobipRTC.
    private fun disconnectActiveConnection() {
        runCatching {
            val rtc = infobipRtc as? DefaultInfobipRTC
            if (rtc == null) {
                Log.w(TAG, "Unable to disconnect active connection: unexpected InfobipRTC type")
                return
            }
            // Always call disconnect(): gateway may be CONNECTING/RECONNECTING where
            // isConnected() is false but a socket is still open.
            rtc.disconnect()
            Log.i(TAG, "Disconnected active connection socket")
        }.onFailure { error ->
            Log.w(TAG, "Failed to disconnect active connection socket", error)
        }
    }

    /** Waits until Infobip reports disconnected, or [DISCONNECT_WAIT_TIMEOUT_MS] elapses. */
    private suspend fun waitUntilActiveConnectionDisconnected(rtc: DefaultInfobipRTC) {
        if (!rtc.isConnected) return
        val deadline = System.currentTimeMillis() + DISCONNECT_WAIT_TIMEOUT_MS
        while (rtc.isConnected && System.currentTimeMillis() < deadline) {
            delay(DISCONNECT_WAIT_POLL_MS)
        }
        if (rtc.isConnected) {
            Log.w(
                TAG,
                "InfobipRTC still reports isConnected after disconnect wait" +
                    " (${DISCONNECT_WAIT_TIMEOUT_MS}ms); proceeding with reconnect anyway",
            )
        }
    }

    private fun createCallEventListener(
        label: String,
        forCall: () -> WebrtcCall?,
    ): WebrtcCallEventListener {
        return object : DefaultWebrtcCallEventListener() {
            private fun trackedCall(forCall: () -> WebrtcCall?): WebrtcCall? {
                val call = forCall()
                return if (isTrackedCall(call)) call else null
            }

            override fun onRinging(callRingingEvent: CallRingingEvent) {
                trackedCall(forCall) ?: return
                if (label == "outgoing") {
                    onCallStateChanged(CallState.Ringing)
                }
            }

            override fun onEarlyMedia(callEarlyMediaEvent: CallEarlyMediaEvent) {
                trackedCall(forCall) ?: return
                // Remote early media / ringback is on the call; stop local waiting tone.
                OutgoingCallWaitingRingtonePlayer.stop()
            }

            override fun onEstablished(callEstablishedEvent: CallEstablishedEvent) {
                trackedCall(forCall) ?: return
                OutgoingCallWaitingRingtonePlayer.stop()
                onCallStateChanged(CallState.Active)
                syncAudioRoutesOnSession()
            }

            override fun onHangup(callHangupEvent: CallHangupEvent) {
                trackedCall(forCall) ?: return

                val errorCode = callHangupEvent.errorCode
                val endCode = errorCode?.toCallEndCode()
                    ?: CallEndCode.from(
                        id = CallEndCode.ID_NORMAL_HANGUP,
                        name = "NORMAL_HANGUP",
                        description = "The call has ended.",
                    )
                val endedBy = if (localHangupRequested) CallEndedBy.Local else CallEndedBy.Remote
                localHangupRequested = false

                val terminalState = terminalStateFor(endCode)
                onCallTerminated(
                    state = terminalState,
                    endCode = endCode,
                    endedBy = endedBy,
                )

                // Keep the terminal session so UI can observe endCode / endedBy.
                // Clearing immediately would conflate away the update on StateFlow.
                activeCall = null
                incomingCall = null
                // Hangup should clear InfobipRTC; if anything remains, force-release it.
                releaseOrphanedInfobipCalls(reason = "onHangup.$label")
            }

            override fun onError(errorEvent: ErrorEvent) {
                trackedCall(forCall) ?: return
                val errorCode = errorEvent.errorCode
                val endCode = errorCode?.toCallEndCode()
                    ?: CallEndCode.from(
                        id = CallEndCode.ID_UNKNOWN,
                        name = "UNKNOWN",
                        description = "An unexpected call error occurred.",
                    )
                val endedBy = if (localHangupRequested) CallEndedBy.Local else CallEndedBy.Remote
                localHangupRequested = false
                onCallTerminated(
                    state = CallState.Failed,
                    endCode = endCode,
                    endedBy = endedBy,
                )
                // Same teardown as onHangup so a failed/cancelled ring cannot leave
                // IncomingCallRingtonePlayer looping after the call object is gone.
                activeCall = null
                incomingCall = null
                releaseOrphanedInfobipCalls(reason = "onError.$label")
            }

            override fun onReconnecting(reconnectingEvent: ReconnectingEvent) {
                trackedCall(forCall)
            }

            override fun onReconnected(reconnectedEvent: ReconnectedEvent) {
                trackedCall(forCall)
            }

            override fun onRemoteDisconnected(remoteDisconnectedEvent: RemoteDisconnectedEvent) {
                trackedCall(forCall)
            }

            override fun onRemoteReconnected(remoteReconnectedEvent: RemoteReconnectedEvent) {
                trackedCall(forCall)
            }
        }
    }

    private fun isTrackedCall(call: WebrtcCall?): Boolean =
        call != null && (activeCall === call || incomingCall === call)

    private fun attachNetworkQualityListeners(call: WebrtcCall) {
        call.setNetworkQualityEventListener { event ->
            if (!isTrackedCall(call)) return@setNetworkQualityEventListener
            val quality = event.networkQuality?.toCallNetworkQuality() ?: return@setNetworkQualityEventListener
            Log.d(TAG, "localNetworkQuality → $quality")
            _activeSession.update { session ->
                session?.copy(localNetworkQuality = quality)
            }
        }
        call.setRemoteNetworkQualityEventListener { event ->
            if (!isTrackedCall(call)) return@setRemoteNetworkQualityEventListener
            val quality = event.networkQuality?.toCallNetworkQuality() ?: return@setRemoteNetworkQualityEventListener
            Log.d(TAG, "remoteNetworkQuality → $quality")
            _activeSession.update { session ->
                session?.copy(remoteNetworkQuality = quality)
            }
        }
    }

    private fun NetworkQuality.toCallNetworkQuality(): CallNetworkQuality =
        CallNetworkQuality.fromScore(score)

    private val incomingCallEventListener = IncomingCallEventListener { event ->
        val call = event.incomingWebrtcCall
        if (!IncomingCallsEnabledStore.isEnabled(appContext)) {
            declineCall(call, reason = "incomingCallsDisabled")
            return@IncomingCallEventListener
        }

        incomingCall = call
        call.eventListener = createCallEventListener("incoming") { call }
        attachNetworkQualityListeners(call)

        val source = call.source()
        val identity = source.identifier().orEmpty()
        val customData = event.customData.orEmpty()
        val customUserName = customData["userName"]?.takeIf { it.isNotBlank() }
        val customAvatarUrl = customData["avatarUrl"]?.takeIf { it.isNotBlank() }

        val displayName = customUserName ?: source.displayIdentifier()
            ?.takeIf { it.isNotBlank() }
            ?: identity

        // Publish session before ringing so a remote hangup that arrives during this
        // callback cannot be overwritten by a late Incoming session + restarted ringtone.
        onIncomingCallReceived(
            call,
            CallParticipant.fromIdentity(identity, displayName, avatarUrl = customAvatarUrl),
        )
        if (incomingCall === call) {
            showIncomingCallNotificationIfAllowed(appContext, displayName)
        } else {
            IncomingCallNotifier.dismiss(appContext)
        }
    }

    private suspend fun obtainSubscriberToken(): String {
        val (identity, cached) = synchronized(subscriberStateLock) {
            subscriberIdentityStore.getIdentity() to cachedToken
        }
        identity ?: error("Call registerSubscriber() before making or receiving calls.")

        cached?.let { return it }

        val provider = tokenProvider
            ?: error("No cached token. Call registerSubscriber() with a token first.")

        return provider.getToken(identity).also { token ->
            require(token.isNotBlank()) { "Token provider returned a blank token." }
            synchronized(subscriberStateLock) {
                cachedToken = token
            }
        }
    }

    /**
     * Drops the cached token only when [tokenProvider] can refill it.
     * Without a provider, keep the token from [registerSubscriber] / [updateToken].
     */
    private fun invalidateCachedTokenForRefresh() {
        if (tokenProvider != null) {
            synchronized(subscriberStateLock) {
                cachedToken = null
            }
        }
    }

    suspend fun registerForIncomingCalls(pushConfigId: String? = null) {
        val identity = subscriberIdentityStore.getIdentity()
            ?: error("Call registerSubscriber() before registering for incoming calls.")

        pushRegistrationMutex.withLock {
            // Best-effort: finish a prior failed unregister before enabling push again.
            retryPendingUnregisterLocked().onFailure { error ->
                Log.w(TAG, "Pending push unregister still failed before re-register", error)
            }

            try {
                registerForPushNotifications(pushConfigId)
                // Accept FCM as soon as push is enabled — do not wait for the WebSocket
                // reconnect (otherwise handleIncomingCall / UI are gated off).
                IncomingCallsEnabledStore.setEnabled(appContext, true)
                registerForActiveConnection()
                synchronized(subscriberStateLock) {
                    registeredIdentity = identity
                }
                PushRegistrationStore.setActiveIdentity(appContext, identity)
                // Abandoned logout: user logged back in as the same identity after a failed
                // disable. Drop that pending flag only — never clear a *different* identity's
                // pending unregister (Infobip disable for that identity may still be required).
                val pendingIdentity = PushRegistrationStore.getPendingIdentity(appContext)
                if (
                    PushRegistrationStore.isPendingUnregister(appContext) &&
                    (pendingIdentity == null || pendingIdentity == identity)
                ) {
                    PushRegistrationStore.clearPendingUnregister(appContext)
                }
            } catch (error: CancellationException) {
                // Roll back the gate if push enable had already turned it on.
                IncomingCallsEnabledStore.setEnabled(appContext, false)
                throw error
            } catch (error: Exception) {
                IncomingCallsEnabledStore.setEnabled(appContext, false)
                Log.w(TAG, "Failed to register for incoming calls", error)
                throw error
            }
        }
    }

    private suspend fun registerForPushNotifications(pushConfigId: String? = null) {
        val identity = synchronized(subscriberStateLock) { subscriberIdentityStore.getIdentity() }
        val resolvedPushConfigId = pushConfigId?.trim()?.takeIf { it.isNotBlank() }
            ?: config.pushConfigId.trim()
        if (resolvedPushConfigId.isBlank()) {
            val message =
                "pushConfigId is blank; cannot register FCM device tokens" +
                    " (identity=$identity). Background/killed incoming calls will not work."
            Log.e(TAG, message)
            throw IllegalStateException(message)
        }

        val token = obtainSubscriberToken()
        Log.i(
            TAG,
            "Registering FCM push notifications" +
                " (identity=$identity, pushConfigId=$resolvedPushConfigId)",
        )

        suspendCancellableCoroutine { continuation ->
            infobipRtc.enablePushNotification(token, appContext, resolvedPushConfigId) { result ->
                if (result.status == Status.SUCCESS) {
                    Log.i(
                        TAG,
                        "FCM push registration succeeded" +
                            " (identity=$identity, pushConfigId=$resolvedPushConfigId)." +
                            " Verify device tokens in Infobip/Vesta; mind the 6-device limit.",
                    )
                    continuation.resume(Unit)
                } else {
                    val message =
                        (result.description ?: "Failed to register for push notifications.") +
                            " (identity=$identity, pushConfigId=$resolvedPushConfigId," +
                            " status=${result.status})"
                    Log.e(TAG, message)
                    continuation.resumeWithException(IllegalStateException(message))
                }
            }
        }
    }

    private suspend fun registerForActiveConnection() {
        val token = obtainSubscriberToken()
        val identity = synchronized(subscriberStateLock) { subscriberIdentityStore.getIdentity() }
        val rtc = InfobipRTC.getInstance()
        // SDK only creates ActiveConnectionInfobipRTC when the singleton is still
        // PushInfobipRTC. After the first register, registerForActiveConnection() is a no-op.
        // Reconnect the existing instance with the new token (Infobip's own recovery path
        // uses connectWithTimeout). Do not replace the singleton — that orphans EventBuses
        // and breaks subsequent incoming calls.
        if (isActiveConnectionRtc(rtc)) {
            val defaultRtc = rtc as? DefaultInfobipRTC
            if (defaultRtc == null) {
                Log.w(TAG, "Unable to reconnect active connection: unexpected InfobipRTC type")
                return
            }
            bindIncomingCallListener(defaultRtc)
            if (defaultRtc.isConnected) {
                Log.i(
                    TAG,
                    "Disconnecting InfobipRTC before re-register (identity=$identity)",
                )
                disconnectActiveConnection()
                waitUntilActiveConnectionDisconnected(defaultRtc)
                delay(RECONNECT_DELAY_MS)
            }
            Log.i(TAG, "Connecting InfobipRTC active connection (identity=$identity)")
            connectionTokenGuard.onConnecting(token)
            reconnectActiveConnection(defaultRtc, token)
            waitUntilActiveConnectionConnected(defaultRtc)
            bindIncomingCallListener(defaultRtc)
            Log.i(
                TAG,
                "InfobipRTC active connection ready" +
                    " (identity=$identity, isConnected=${defaultRtc.isConnected})",
            )
        } else {
            connectionTokenGuard.onConnecting(token)
            rtc.registerForActiveConnection(token, appContext, incomingCallEventListener)
        }
    }

    private fun isActiveConnectionRtc(rtc: InfobipRTC): Boolean =
        rtc.javaClass.name == ACTIVE_CONNECTION_RTC_CLASS

    private fun bindIncomingCallListener(rtc: DefaultInfobipRTC) {
        runCatching {
            val field = DefaultInfobipRTC::class.java.getDeclaredField("incomingCallEventListener")
            field.isAccessible = true
            field.set(rtc, incomingCallEventListener)
        }.onFailure { error ->
            Log.w(TAG, "Failed to bind incoming call listener on reconnect", error)
        }
    }

    /**
     * Infobip's internal reconnect after disconnect uses [connectWithTimeout], not [connect].
     */
    private fun reconnectActiveConnection(rtc: DefaultInfobipRTC, token: String) {
        val accessTokenClass = Class.forName(ACCESS_TOKEN_CLASS)
        val accessToken = accessTokenClass.getConstructor(String::class.java).newInstance(token)
        val connect = DefaultInfobipRTC::class.java.getDeclaredMethod(
            "connectWithTimeout",
            accessTokenClass,
        )
        connect.isAccessible = true
        connect.invoke(rtc, accessToken)
    }

    private suspend fun waitUntilActiveConnectionConnected(rtc: DefaultInfobipRTC) {
        if (rtc.isConnected) return
        val deadline = System.currentTimeMillis() + CONNECT_WAIT_TIMEOUT_MS
        while (!rtc.isConnected && System.currentTimeMillis() < deadline) {
            delay(DISCONNECT_WAIT_POLL_MS)
        }
        if (!rtc.isConnected) {
            Log.w(
                TAG,
                "InfobipRTC still not connected after reconnect" +
                    " (${CONNECT_WAIT_TIMEOUT_MS}ms); incoming calls may rely on FCM only",
            )
        }
    }

    fun handleIncomingPushNotification(payload: Map<String, String>): Boolean {
        if (!infobipRtc.isIncomingCall(payload)) {
            return false
        }
        if (!IncomingCallsEnabledStore.isEnabled(appContext)) {
            Log.i(TAG, "Ignoring incoming-call push: subscriber cleared on this device")
            return false
        }

        infobipRtc.handleIncomingCall(payload, appContext, incomingCallEventListener)
        return true
    }

    private suspend fun disconnectExistingSession(clearActiveSession: Boolean = true) {
        IncomingCallNotifier.dismiss(appContext)
        OutgoingCallWaitingRingtonePlayer.stop()
        if (activeCall != null || incomingCall != null) {
            localHangupRequested = true
        }
        hangupCall(activeCall, reason = "disconnectExistingSession.active")
        declineCall(incomingCall, reason = "disconnectExistingSession.incoming")
        releaseOrphanedInfobipCalls(reason = "disconnectExistingSession")

        waitForCallTeardown()

        activeCall = null
        incomingCall = null
        if (clearActiveSession) {
            _activeSession.value = null
            localHangupRequested = false
        }
    }

    private fun callIdOf(call: Call?): String =
        runCatching { call?.id() }.getOrNull()?.takeIf { it.isNotBlank() } ?: "unknown"

    private fun hangupCall(call: Call?, reason: String) {
        if (call == null) return
        val callId = callIdOf(call)
        Log.i(TAG, "hangup() reason=$reason callId=$callId")
        runCatching { call.hangup() }
            .onFailure { error ->
                Log.w(TAG, "hangup() failed reason=$reason callId=$callId", error)
            }
    }

    private fun declineCall(call: IncomingWebrtcCall?, reason: String) {
        if (call == null) return
        val callId = callIdOf(call)
        Log.i(TAG, "decline() reason=$reason callId=$callId")
        runCatching { call.decline() }
            .onFailure { error ->
                Log.w(TAG, "decline() failed reason=$reason callId=$callId", error)
            }
    }

    /**
     * Best-effort cleanup when InfobipRTC still holds a call after we cleared local refs.
     * Prevents a zombie active call from making the identity look BUSY for new calls.
     */
    private fun releaseOrphanedInfobipCalls(reason: String) {
        val active = runCatching { infobipRtc.getActiveCall() }.getOrNull()
        val application = runCatching { infobipRtc.getActiveApplicationCall() }.getOrNull()
        val room = runCatching { infobipRtc.getActiveRoomCall() }.getOrNull()
        if (active == null && application == null && room == null) return

        val applicationCallId = runCatching { application?.id() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "unknown"
        val roomCallId = runCatching { room?.id() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "unknown"

        Log.w(
            TAG,
            "Releasing orphaned InfobipRTC call(s) reason=$reason" +
                " activeCallId=${callIdOf(active)}" +
                " applicationCallId=$applicationCallId" +
                " roomCallId=$roomCallId",
        )
        hangupCall(active, reason = "$reason.orphanedActive")
        if (application != null) {
            Log.i(TAG, "hangup() reason=$reason.orphanedApplication callId=$applicationCallId")
            runCatching { application.hangup() }
                .onFailure { error ->
                    Log.w(
                        TAG,
                        "hangup() failed reason=$reason.orphanedApplication callId=$applicationCallId",
                        error,
                    )
                }
        }
        if (room != null) {
            Log.i(TAG, "leave() reason=$reason.orphanedRoom callId=$roomCallId")
            runCatching { room.leave() }
                .onFailure { error ->
                    Log.w(
                        TAG,
                        "leave() failed reason=$reason.orphanedRoom callId=$roomCallId",
                        error,
                    )
                }
        }
    }

    private suspend fun waitForCallTeardown() {
        val deadline = System.currentTimeMillis() + CALL_TEARDOWN_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val sdkHasActiveSession = infobipRtc.getActiveCall() != null ||
                infobipRtc.getActiveApplicationCall() != null ||
                infobipRtc.getActiveRoomCall() != null
            if (!sdkHasActiveSession) {
                return
            }
            delay(CALL_TEARDOWN_POLL_MS)
        }
        Log.w(
            TAG,
            "InfobipRTC still reports an active call after teardown wait" +
                " (${CALL_TEARDOWN_TIMEOUT_MS}ms)" +
                " activeCallId=${callIdOf(runCatching { infobipRtc.getActiveCall() }.getOrNull())}",
        )
    }

    /** The outgoing call was hung up, or replaced by another session, before it was placed. */
    private class OutgoingCallAbortedException :
        IllegalStateException("The call was cancelled.")

    private fun ensureOutgoingCallNotAborted(sessionId: String) {
        val current = _activeSession.value
        if (current?.id != sessionId || current.state == CallState.Failed) {
            throw OutgoingCallAbortedException()
        }
    }

    /**
     * Reopens the socket when it was closed for an outgoing call that was then not placed.
     * Without it, Infobip RTC would not deliver incoming calls (it ignores call pushes once
     * registered for an active connection).
     */
    private suspend fun reopenConnectionIfNeeded() {
        if (!connectionTokenGuard.needsReopen) return
        withContext(NonCancellable) {
            delay(RECONNECT_DELAY_MS)
            // Another call, a registration or a logout may have taken over meanwhile.
            if (
                !connectionTokenGuard.needsReopen ||
                !IncomingCallsEnabledStore.isEnabled(appContext)
            ) {
                return@withContext
            }
            val rtc = infobipRtc as? DefaultInfobipRTC ?: return@withContext
            val token = synchronized(subscriberStateLock) { cachedToken }
            if (token == null || !isActiveConnectionRtc(rtc) || rtc.isConnected) return@withContext

            Log.i(TAG, "Reopening connection: outgoing call was not placed")
            connectionTokenGuard.onConnecting(token)
            runCatching { reconnectActiveConnection(rtc, token) }
                .onFailure { error -> Log.w(TAG, "Failed to reopen connection", error) }
        }
    }

    private suspend fun placeOutgoingCall(
        sessionId: String,
        destinationIdentity: String,
        customData: Map<String, String>,
        destinationDisplayName: String? = null,
    ): CallSession {
        val token = obtainSubscriberToken()
        val session = CallSession(
            id = sessionId,
            type = CallType.FreeCall,
            state = CallState.Connecting,
            remoteParticipant = CallParticipant.fromIdentity(
                identity = destinationIdentity,
                fallbackDisplayName = destinationDisplayName,
            ),
        )
        localHangupRequested = false
        _activeSession.value = session

        try {
            if (connectionTokenGuard.closeIfStale(token)) {
                Log.i(TAG, "Closed connection opened with a previous token before calling")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: IllegalStateException) {
            // Do not let the retry place a call the user no longer wants.
            ensureOutgoingCallNotAborted(sessionId)
            throw error
        }
        // The user may have hung up (or logged out) while the stale socket was closing.
        ensureOutgoingCallNotAborted(sessionId)
        // Mute / speaker may have been toggled while there was no call to apply them to.
        val requested = _activeSession.value ?: session

        // Start here so custom outgoing UIs (not only OutgoingCallScreen) hear ringback.
        OutgoingCallWaitingRingtonePlayer.start(appContext)

        val outboundCallRef = arrayOf<WebrtcCall?>(null)
        val callWebrtcRequest = CallWebrtcRequest(
            token,
            appContext,
            destinationIdentity,
            createCallEventListener("outgoing") { outboundCallRef[0] },
        )
        // Start muted through the options: mute() throws until the call media is set up.
        val options = WebrtcCallOptions.builder()
            .audio(!requested.isMuted)
            .customData(customData)
            .build()
        // Without an open socket, callWebrtc() opens one with this token.
        val opensConnection = !isRtcConnected()
        outboundCallRef[0] = infobipRtc.callWebrtc(callWebrtcRequest, options)
        if (opensConnection) connectionTokenGuard.onConnecting(token)
        activeCall = outboundCallRef[0]
        outboundCallRef[0]?.let { call ->
            attachNetworkQualityListeners(call)
            if (requested.isSpeakerOn) {
                runCatching { call.speakerphone(true) }
                    .onFailure { error -> Log.w(TAG, "Failed to turn the speaker on", error) }
            }
        }
        return _activeSession.value?.takeIf { it.id == sessionId } ?: session
    }

    suspend fun startOutgoingCall(
        destinationIdentity: String,
        customData: Map<String, String>,
        destinationDisplayName: String? = null,
    ): Result<CallSession> {
        val callerIdentity = subscriberIdentityStore.getIdentity()
            ?: return Result.failure(
                IllegalStateException("Call registerSubscriber() before making calls."),
            )

        val calleeIdentity = destinationIdentity.trim()
        val calleeDisplayName = destinationDisplayName?.trim()?.takeIf { it.isNotBlank() }
        if (calleeIdentity.isBlank()) {
            return Result.failure(IllegalArgumentException("Callee identity must not be blank."))
        }
        if (callerIdentity == calleeIdentity) {
            return Result.failure(
                IllegalArgumentException("Cannot call yourself. Use a different callee identity."),
            )
        }

        lastOutgoingDestination = calleeIdentity
        lastOutgoingCustomData = customData
        lastOutgoingDisplayName = calleeDisplayName
        val sessionId = UUID.randomUUID().toString()

        return runCatching {
            disconnectExistingSession(clearActiveSession = false)
            // registeredIdentity is only set after registerForIncomingCalls(); do not treat
            // null as a reason to drop the token from registerSubscriber().
            if (registeredIdentity != null && registeredIdentity != callerIdentity) {
                registeredIdentity = null
                invalidateCachedTokenForRefresh()
            }
            placeOutgoingCall(sessionId, calleeIdentity, customData, calleeDisplayName)
        }.recoverCatching { error ->
            if (error is CancellationException || error is OutgoingCallAbortedException) throw error
            val wasPublished = _activeSession.value?.id == sessionId
            disconnectExistingSession(clearActiveSession = false)
            registeredIdentity = null
            // A new token cannot fix e.g. a missing permission, and would needlessly close
            // the connection opened with the current one.
            if (error is ExpiredTokenException || error is InvalidTokenException) {
                invalidateCachedTokenForRefresh()
            }
            delay(RECONNECT_DELAY_MS)
            if (wasPublished) ensureOutgoingCallNotAborted(sessionId)
            placeOutgoingCall(sessionId, calleeIdentity, customData, calleeDisplayName)
        }.onFailure { error ->
            when (error) {
                // Keep the hung-up session, or the one that replaced it, for the UI.
                is OutgoingCallAbortedException -> Unit
                is CancellationException -> _activeSession.update { current ->
                    current?.takeIf { it.id != sessionId }
                }
                else -> {
                    OutgoingCallWaitingRingtonePlayer.stop()
                    activeCall = null
                    _activeSession.value = null
                }
            }
            reopenConnectionIfNeeded()
            if (error is CancellationException) throw error
        }
    }

    suspend fun retryLastCall(): Result<CallSession> {
        val destination = lastOutgoingDestination
            ?: return Result.failure(
                IllegalStateException("No previous outgoing call to retry."),
            )
        return startOutgoingCall(
            destinationIdentity = destination,
            customData = lastOutgoingCustomData,
            destinationDisplayName = lastOutgoingDisplayName,
        )
    }

    fun callDurationSeconds(): Int =
        // Infobip RTC DefaultCall.duration() NPEs when inner ApplicationCall is null
        // (common during hangup/teardown while UI still polls).
        runCatching { activeCall?.duration() ?: incomingCall?.duration() ?: 0 }
            .getOrDefault(0)

    suspend fun acceptIncomingCall() {
        val call = incomingCall ?: return
        IncomingCallNotifier.dismiss(appContext)
        call.accept()
        activeCall = call
        incomingCall = null
        // Accept sets Active before onEstablished; seed Excellent for the same reason as
        // onCallStateChanged (Infobip only notifies on quality *changes*).
        _activeSession.update { session ->
            session?.withCallTiming(call)?.copy(
                state = CallState.Active,
                localNetworkQuality = session.localNetworkQuality ?: CallNetworkQuality.Excellent,
                remoteNetworkQuality = session.remoteNetworkQuality ?: CallNetworkQuality.Excellent,
            )
        }
        syncAudioRoutesOnSession()
    }

    suspend fun declineIncomingCall() {
        IncomingCallNotifier.dismiss(appContext)
        val trackedIncomingCall = incomingCall
        if (trackedIncomingCall != null) {
            localHangupRequested = true
            declineCall(trackedIncomingCall, reason = "userDecline")
            // Prefer keeping a terminal session if onHangup arrives; otherwise set locally.
            if (_activeSession.value?.state == CallState.Incoming) {
                onCallTerminated(
                    state = CallState.Failed,
                    endCode = CallEndCode.from(
                        id = CallEndCode.ID_REJECTED,
                        name = "REJECTED",
                        description = "The call was declined.",
                    ),
                    endedBy = CallEndedBy.Local,
                )
            }
            incomingCall = null
            releaseOrphanedInfobipCalls(reason = "userDecline")
            waitForCallTeardown()
            return
        }

        if (activeCall != null) {
            hangUp()
            return
        }

        _activeSession.value = null
    }

    suspend fun hangUp() {
        localHangupRequested = true
        IncomingCallNotifier.dismiss(appContext)
        OutgoingCallWaitingRingtonePlayer.stop()

        val hadCall = activeCall != null || incomingCall != null
        hangupCall(activeCall, reason = "hangUp.active")
        declineCall(incomingCall, reason = "hangUp.incoming")
        releaseOrphanedInfobipCalls(reason = "hangUp")
        waitForCallTeardown()

        if (!hadCall) {
            onCallTerminated(
                state = CallState.Failed,
                endCode = CallEndCode.from(
                    id = CallEndCode.ID_CANCELLED,
                    name = "CANCELLED",
                    description = "The call was cancelled.",
                ),
                endedBy = CallEndedBy.Local,
            )
            localHangupRequested = false
            return
        }

        // Optimistic terminal state so clients see Local cancel/hangup immediately.
        // onHangup will refine endCode from Infobip and clear call refs.
        val current = _activeSession.value
        if (
            current != null &&
            current.state != CallState.Ended &&
            current.state != CallState.Failed
        ) {
            val wasConnected = current.state == CallState.Active
            val endCode = if (wasConnected) {
                CallEndCode.from(
                    id = CallEndCode.ID_NORMAL_HANGUP,
                    name = "NORMAL_HANGUP",
                    description = "The call has ended.",
                )
            } else {
                CallEndCode.from(
                    id = CallEndCode.ID_CANCELLED,
                    name = "CANCELLED",
                    description = "The call was cancelled.",
                )
            }
            onCallTerminated(
                state = if (wasConnected) CallState.Ended else CallState.Failed,
                endCode = endCode,
                endedBy = CallEndedBy.Local,
            )
        }
    }

    suspend fun setMuted(muted: Boolean) {
        activeCall?.mute(muted) ?: incomingCall?.mute(muted)
        _activeSession.update { session ->
            session?.copy(isMuted = muted)
        }
    }

    suspend fun setSpeakerOn(speakerOn: Boolean) {
        activeCall?.speakerphone(speakerOn) ?: incomingCall?.speakerphone(speakerOn)
        syncAudioRoutesOnSession(speakerOn = speakerOn)
    }

    fun audioRoutes(): List<AudioRoute> = mapAudioRoutes()

    fun activeAudioRoute(): AudioRoute? = audioRoutes().firstOrNull { it.isActive }

    suspend fun selectAudioRoute(id: String) {
        val call = activeCall ?: incomingCall ?: return
        val manager = call.audioDeviceManager()
        val device = manager.availableAudioDevices.firstOrNull { it.toRouteId() == id }
            ?: when (id) {
                AudioRouteIds.SPEAKER -> AudioDevice.SPEAKER
                AudioRouteIds.EARPIECE -> AudioDevice.EARPIECE
                else -> null
            }
            ?: return

        runCatching { manager.selectAudioDevice(device) }
        val speakerOn = device.audioDeviceType == AudioDeviceType.SPEAKER
        runCatching { call.speakerphone(speakerOn) }
        syncAudioRoutesOnSession(speakerOn = speakerOn)
    }

    suspend fun sendDtmf(digit: String) {
        val sanitized = digit.trim()
        if (sanitized.isEmpty()) return
        activeCall?.sendDTMF(sanitized) ?: incomingCall?.sendDTMF(sanitized)
    }

    private fun syncAudioRoutesOnSession(speakerOn: Boolean? = null) {
        val routes = mapAudioRoutes()
        val activeId = routes.firstOrNull { it.isActive }?.id
            ?: if (speakerOn == true) AudioRouteIds.SPEAKER else AudioRouteIds.EARPIECE
        val resolvedSpeaker = speakerOn
            ?: (activeId == AudioRouteIds.SPEAKER)
        _activeSession.update { session ->
            session?.copy(
                isSpeakerOn = resolvedSpeaker,
                audioRoutes = routes,
                activeAudioRouteId = activeId,
            )
        }
    }

    private fun mapAudioRoutes(): List<AudioRoute> {
        val call = activeCall ?: incomingCall ?: return emptyList()
        val manager = runCatching { call.audioDeviceManager() }.getOrNull() ?: return emptyList()
        val active = runCatching { manager.activeDevice }.getOrNull()
        val available = runCatching { manager.availableAudioDevices }.getOrNull().orEmpty()
        if (available.isEmpty()) {
            val speakerOn = runCatching { call.speakerphone() }.getOrDefault(false)
            return listOf(
                AudioRoute(
                    id = AudioRouteIds.EARPIECE,
                    name = AudioDeviceType.EARPIECE.name.lowercase().replaceFirstChar { it.titlecase() },
                    type = AudioRouteType.Earpiece,
                    isActive = !speakerOn,
                ),
                AudioRoute(
                    id = AudioRouteIds.SPEAKER,
                    name = AudioDeviceType.SPEAKER.name.lowercase().replaceFirstChar { it.titlecase() },
                    type = AudioRouteType.Speaker,
                    isActive = speakerOn,
                ),
            )
        }
        return available.map { device ->
            AudioRoute(
                id = device.toRouteId(),
                name = device.name,
                type = device.audioDeviceType.toRouteType(),
                isActive = active != null && active == device,
            )
        }
    }

    private fun AudioDevice.toRouteId(): String = when (audioDeviceType) {
        AudioDeviceType.EARPIECE -> AudioRouteIds.EARPIECE
        AudioDeviceType.SPEAKER -> AudioRouteIds.SPEAKER
        AudioDeviceType.BLUETOOTH -> "${AudioRouteIds.BLUETOOTH}:${name}"
        AudioDeviceType.WIRED_HEADSET -> "${AudioRouteIds.HEADPHONES}:${name}"
    }

    private fun AudioDeviceType.toRouteType(): AudioRouteType = when (this) {
        AudioDeviceType.EARPIECE -> AudioRouteType.Earpiece
        AudioDeviceType.SPEAKER -> AudioRouteType.Speaker
        AudioDeviceType.BLUETOOTH -> AudioRouteType.Bluetooth
        AudioDeviceType.WIRED_HEADSET -> AudioRouteType.Headphones
    }

    private fun onIncomingCallReceived(
        call: IncomingWebrtcCall,
        participant: CallParticipant,
    ) {
        // Hangup/error may have already cleared the ref (or replaced it) before we publish.
        if (incomingCall !== call) {
            IncomingCallNotifier.dismiss(appContext)
            return
        }

        localHangupRequested = false
        _activeSession.update { existing ->
            // Same-call hangup race: hangup clears [incomingCall] before/during this update.
            if (incomingCall !== call) {
                return@update existing
            }
            // Always publish a fresh Incoming session for this call. Keeping a previous
            // Ended/Failed session here blocked every call after the first (UI never left
            // the terminal state / never showed Incoming again).
            CallSession(
                id = UUID.randomUUID().toString(),
                type = CallType.FreeCall,
                state = CallState.Incoming,
                remoteParticipant = participant,
            )
        }

        if (incomingCall !== call || _activeSession.value?.state != CallState.Incoming) {
            IncomingCallNotifier.dismiss(appContext)
            return
        }

        runCatching { IncomingCallRingtonePlayer.start(appContext) }
            .onFailure { Log.w(TAG, "Failed to start incoming call ringtone", it) }
    }

    private fun onCallStateChanged(state: CallState, failureReason: String? = null) {
        if (
            state == CallState.Active ||
            state == CallState.Ended ||
            state == CallState.Failed
        ) {
            // Belt-and-suspenders: accept() dismisses eagerly, but any path that reaches
            // Active/terminal must not leave the incoming ringtone looping.
            IncomingCallNotifier.dismiss(appContext)
            OutgoingCallWaitingRingtonePlayer.stop()
        }

        val call = activeCall ?: incomingCall
        _activeSession.update { session ->
            session
                ?.withCallTiming(call)
                ?.copy(
                    state = state,
                    failureReason = failureReason,
                    endCode = if (state == CallState.Ended || state == CallState.Failed) {
                        session.endCode
                    } else {
                        null
                    },
                    endedBy = if (state == CallState.Ended || state == CallState.Failed) {
                        session.endedBy
                    } else {
                        null
                    },
                    // Infobip RTC only emits network-quality events on *change* from an
                    // Excellent baseline, so seed Excellent when the call becomes Active.
                    localNetworkQuality = if (state == CallState.Active) {
                        session.localNetworkQuality ?: CallNetworkQuality.Excellent
                    } else {
                        session.localNetworkQuality
                    },
                    remoteNetworkQuality = if (state == CallState.Active) {
                        session.remoteNetworkQuality ?: CallNetworkQuality.Excellent
                    } else {
                        session.remoteNetworkQuality
                    },
                )
        }
    }

    private fun onCallTerminated(
        state: CallState,
        endCode: CallEndCode,
        endedBy: CallEndedBy,
    ) {
        // Single place that always stops incoming ring + notification on any terminal
        // path (hangup, error, local decline/cancel). Accept/decline still dismiss
        // eagerly for snappier UX; stop() is idempotent.
        IncomingCallNotifier.dismiss(appContext)
        OutgoingCallWaitingRingtonePlayer.stop()

        val failureReason = formatFailureReason(endCode)
        Log.w(
            TAG,
            "Call terminated. state=$state endCode=${endCode.name}(${endCode.id}) " +
                "endedBy=$endedBy failureReason=$failureReason",
        )
        val call = activeCall ?: incomingCall
        _activeSession.update { session ->
            session
                ?.withCallTiming(call)
                ?.copy(
                    state = state,
                    failureReason = failureReason,
                    endCode = endCode,
                    endedBy = endedBy,
                )
        }
    }

    private fun CallSession.withCallTiming(call: WebrtcCall?): CallSession {
        if (call == null) return this
        // Same ApplicationCall-null hazard as duration() on hangup/teardown.
        return copy(
            startTime = runCatching { call.startTime()?.time }.getOrNull() ?: startTime,
            startedAt = runCatching { call.establishTime()?.time }.getOrNull() ?: startedAt,
            endTime = runCatching { call.endTime()?.time }.getOrNull() ?: endTime,
        )
    }

    private fun ErrorCode.toCallEndCode(): CallEndCode =
        CallEndCode.from(id = id, name = name, description = description)

    private fun terminalStateFor(endCode: CallEndCode): CallState =
        when (endCode.id) {
            CallEndCode.ID_NORMAL_HANGUP,
            CallEndCode.ID_ANSWERED_ELSEWHERE,
            CallEndCode.ID_MACHINE_DETECTED,
            CallEndCode.ID_HUMAN_DETECTED,
            -> CallState.Ended

            else -> CallState.Failed
        }

    private fun formatFailureReason(endCode: CallEndCode): String {
        if (
            endCode.id == CallEndCode.ID_BUSY ||
            endCode.id == CallEndCode.ID_NO_ANSWER ||
            endCode.id == CallEndCode.ID_REJECTED ||
            endCode.id == CallEndCode.ID_CANCELLED ||
            endCode.id == CallEndCode.ID_DESTINATION_UNAVAILABLE ||
            endCode.id == CallEndCode.ID_DESTINATION_NOT_FOUND ||
            endCode.id == CallEndCode.ID_NORMAL_HANGUP
        ) {
            return endCode.description
        }
        val base = "${endCode.name} (${endCode.id}): ${endCode.description}"
        if (endCode.id == CallEndCode.ID_FORBIDDEN) {
            return "$base. The callee must register for incoming calls on their device."
        }
        return base
    }

    @SuppressLint("MissingPermission")
    private fun showIncomingCallNotificationIfAllowed(context: Context, displayName: String) {
        if (!canPostIncomingCallNotification(context)) return
        runCatching {
            IncomingCallNotifier.show(context, displayName)
        }
    }

    private fun canPostIncomingCallNotification(context: Context): Boolean {
        val notificationManager = NotificationManagerCompat.from(context)
        if (!notificationManager.areNotificationsEnabled()) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private companion object {
        const val TAG = "InfobipRtcCallRepository"
        const val ACTIVE_CONNECTION_RTC_CLASS =
            "com.infobip.webrtc.sdk.impl.ActiveConnectionInfobipRTC"
        const val ACCESS_TOKEN_CLASS = "com.infobip.webrtc.sdk.impl.util.AccessToken"
        const val RECONNECT_DELAY_MS = 500L
        const val DISCONNECT_WAIT_TIMEOUT_MS = 2_000L
        const val DISCONNECT_WAIT_POLL_MS = 50L
        const val CONNECT_WAIT_TIMEOUT_MS = 3_000L
        const val CALL_TEARDOWN_TIMEOUT_MS = 3_000L
        const val CALL_TEARDOWN_POLL_MS = 50L
    }
}
