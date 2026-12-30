# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.1.2] - 2026-12-30

### Fixed

- Outgoing calls after `updateToken()` / `registerSubscriber()` now use the new token's permissions: a connection opened with a previous token is closed and reopened before the call (previously Infobip RTC kept using the old token while connected, e.g. rejecting calls after switching from a receive-only token)
- `startOutgoingCall()` returns failure when the call is hung up or replaced before it is placed, and no longer retries it
- Outgoing-call retries request a new token from `tokenProvider` only when the current one is expired or invalid
- Outgoing ringback tone stops when the call cannot be placed

## [1.1.1] - 2026-12-01

### Fixed

- Terminal hangup/error/decline/logout paths force-release any leftover InfobipRTC active/application/room call so a zombie call cannot leave the identity BUSY
- `clearSubscriber()` clears the incoming-calls gate before teardown waits, and skips socket disconnect when a newer `registerSubscriber` ran during logout (avoids undoing a concurrent re-login)
- `registerForIncomingCalls()` rolls the incoming-calls gate back off if registration fails after push enable
- Blank `pushConfigId` now fails `registerForIncomingCalls()` instead of silently skipping FCM (avoids “No device tokens” / socket-only delivery)

### Changed

- Every local `decline()` / `hangup()` / room `leave()` is logged with `reason` and `callId` for CDR/incident correlation

## [1.1.0] - 2026-11-30

### Added

- `InfobipCallConfig.incomingCallRingtoneUri` to customize the IncomingCall ringtone (falls back to the system default)
- `InfobipCallConfig.outgoingCallWaitingRingtoneUri` to customize the outgoing waiting/ringback tone (falls back to SDK `R.raw.outgoing_waiting_ringtone`)
- SDK default outgoing waiting ringtone asset (`R.raw.outgoing_waiting_ringtone`)
- `destinationDisplayName` on outgoing calls so the callee name is shown on the outgoing call UI
- `InfobipCallClient.callDurationSeconds()` for live call duration from Infobip RTC
- `CallSession` timestamps from Infobip RTC (`startedAt`, `startTime`, `endTime`)
- Host-configurable call UI: `CallAppearance`, `CallColors`, `CallFonts`, `CallMetrics`, `CallIcons`, `CallStrings`, and `InfobipCallSdk.Theme(appearance, strings)` (legacy `Theme(theme)` overload retained)
- Per-component overrides on building blocks (`CallAvatar`, `CallStatus`, `CallControlBar`, `AcceptCallButton`, `DeclineCallButton`, `HangUpCallButton`, `MicButton`, `SpeakerButton`, `MessageButton`): optional icon, color, and text-style parameters fall back to `CallAppearance`
- `CallControlStyle` for per-control styling on the convenience `CallControlBar(client, …)` overload
- Optional `onPress` on `MicButton` / `SpeakerButton`, and `onMicPress` / `onSpeakerPress` on `CallControlBar`, for host analytics or side effects before mute/speaker toggles
- `CallStrings.micPermissionTitle` / `micPermissionMessage` / `micPermissionConfirm` / `micPermissionDismiss` for the mic settings dialog copy
- Audio routing APIs: `AudioRoute`, `audioRoutes()`, `activeAudioRoute()`, `selectAudioRoute(id)`; `CallSession.audioRoutes` / `activeAudioRouteId`
- `InfobipCallClient.retryLastCall()` and `sendDtmf(digit)` (preserves destination identity, custom data, and display name on retry)
- Compose screens: `UnreachableCallScreen`, `AudioRouteSheet`, `KeypadScreen`
- `CallBackground` is a public building-block for custom call screens
- `CallEndCode` / `CallEndedBy` on `CallSession` so hosts can identify Infobip hangup outcomes (busy, cancel, reject, local vs remote hangup)
- `CallNetworkQuality` + `CallSession.localNetworkQuality` / `remoteNetworkQuality` from Infobip RTC network-quality events (map the enum for custom per-level text, or use `CallSignalStrength` for default strong/weak copy)
- `CallSignalStrength` text building-block for custom call screens (strong / weak)
- `CallColors.signalStrong` / `signalWeak` and `CallStrings.strongSignal` / `weakSignal`
- Active calls seed `localNetworkQuality` / `remoteNetworkQuality` to `Excellent` (Infobip only emits events on quality *changes* from that baseline)

### Fixed

- Incoming calls after the first work again: a previous `Ended`/`Failed` session no longer blocks publishing a new `Incoming` session
- `registerForIncomingCalls()` reconnects via Infobip `connectWithTimeout` on the existing active-connection instance (does not replace the singleton / orphan EventBuses); enables the incoming-calls gate right after push enable
- `registerSubscriber()` always clears any previous Infobip push/socket registration first (same or different identity; including prefs after process death), then installs the new subscriber
- Failed push-unregister retries can use a persisted pending WebRTC token after a newer login overwrote the in-memory cache; marking pending for a different identity no longer keeps the previous identity's token
- After `clearSubscriber()`, FCM `onNewToken` no longer calls Infobip `updatePushRegistration` while the incoming-calls gate is off (token refresh could silently re-attach push for the previous subscriber)
- `IncomingCallsEnabledStore` uses `commit()` so a concurrent FCM delivery cannot still read `enabled=true` right after logout
- Late Infobip `disablePushNotification` success no longer wipes a newer `registerSubscriber` that ran while disable was in flight (subscriber generation guard)
- Pending push-unregister retry no longer clears a live `registerSubscriber` session (same-identity re-login after a failed logout previously failed `registerForIncomingCalls` with "Call registerSubscriber() before…")
- Example app keeps the WebRTC token on failed `clearSubscriber()` so a later retry can still disable Infobip push
- Incoming-call ringtone no longer keeps looping after the caller cancels / the call errors: `onCallTerminated` always dismisses notification + ringtone, `onError` clears call refs like hangup, `IncomingCallRingtonePlayer` drops in-flight `MediaPlayer` prepare/start that races with `stop()`, and FCM only shows/rings when `handlePushNotification` succeeds and the session is still `Incoming`
- Incoming-call setup no longer republishes `Incoming` / restarts ringtone after a remote hangup that races the incoming-call listener; Active/terminal state changes also dismiss the incoming ringtone; ringtone auto-stops after 60s if hangup never arrives
- `clearSubscriber()` now awaits Infobip `disablePushNotification`, surfaces success/failure to the host, fetches a fresh token when the cache is empty, keeps token/identity until disable succeeds, and persists a pending-unregister retry across process death / SDK init / re-register (previously fire-and-forget; missing cache skipped disable with no log)
- Pending push-unregister identity is stored separately from the active login identity (a new `registerSubscriber` no longer erases who still needs Infobip disable)
- Push disable/enable is serialized and successful unregister only clears in-memory state when it still matches the unregistered identity (init retry can no longer wipe a newer login)
- `callDurationSeconds()` no longer crashes when Infobip RTC has torn down the underlying `ApplicationCall` during hangup (host custom UIs can keep polling safely)
- Call timing helpers (`startTime` / `establishTime` / `endTime`) tolerate the same teardown race
- Incoming-call ringtone no longer aborts call delivery when Do Not Disturb blocks `STREAM_RING` volume changes (`SecurityException`)
- Outgoing calls no longer clear the token from `registerSubscriber()` when `tokenProvider` is unset (previously failed with "No cached token")
- Outgoing calls no longer drop the cached token when `registerForIncomingCalls()` has not run yet (`registeredIdentity == null`)
- Incoming call ringtone now plays the system default ringtone (`MediaPlayer` previously had no data source, so sound never started)
- Incoming call vibration is started with the ringtone (and the notification channel enables vibration)
- Outgoing waiting ringtone now plays the SDK `R.raw.outgoing_waiting_ringtone` asset (previously `MediaPlayer` had no data source / silent ToneGenerator fallback; optionally overridden via config)
- Outgoing waiting ringtone starts from the call repository (so custom outgoing screens such as the example `CustomOutgoingCallScreen` hear ringback, not only `OutgoingCallScreen`)
- `registerForIncomingCalls()` failures are propagated to the host instead of being swallowed (silent registration failure no longer looks like success)
- After `clearSubscriber()` / force logout, this device ignores stale IncomingCall FCM and declines unexpected WebSocket incoming calls via a persisted incoming-calls-enabled gate

### Changed

- `InfobipCallClient.clearSubscriber()` is now `suspend` and returns `Result<Unit>`; optional `identity` / `token` parameters support logout after process death
- `MicButton` requests `RECORD_AUDIO` when tapped without permission; if permanently denied, shows a settings dialog (copy from `CallStrings`) and treats the control as muted until access is granted
- After `clearSubscriber()`, `registerForIncomingCalls()` reconnects the existing Infobip RTC active connection (previously a no-op once `ActiveConnectionInfobipRTC` was created)
- `clearSubscriber()` always disconnects the active connection socket, including when Infobip reports `isConnected == false` (e.g. CONNECTING / RECONNECTING)
- `clearSubscriber()` dismisses incoming-call notification/ringtone, ends any local ringing/active call refs, and clears the persisted incoming-calls gate before disabling push
- Cached token is only invalidated when a `tokenProvider` can refill it (hosts without a provider keep the `registerSubscriber` / `updateToken` token)
- `CallSignalStrength` accepts optional `strongText` / `weakText` (falls back to `CallStrings.strongSignal` / `weakSignal`)
- `MicButton`, `SpeakerButton`, and `MessageButton` accept optional label text overrides (`label` / `activeLabel` on mic; `label` on speaker and message); unset values fall back to `CallStrings`
- `CallControlStyle` includes `label` / `activeLabel` for per-control label overrides on `CallControlBar`
- `registerForIncomingCalls(pushConfigId: String? = null)` accepts an optional push config ID override (falls back to `InfobipCallConfig.pushConfigId`)
- Blank `pushConfigId` skips FCM registration with a warning (foreground WebSocket only)
- Call status / duration UI now uses Infobip RTC duration instead of a local timer
- `clearSubscriber()` disconnects the foreground Infobip RTC active connection and disables push notifications on unregister
- Default call screens and components read branding from `CallAppearance` / `CallStrings` composition locals
- SDK manifest declares `VIBRATE` for incoming-call vibration
