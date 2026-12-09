package com.infobip.uisdk.internal.push

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import com.infobip.uisdk.internal.InfobipCallSdkRegistry

internal object IncomingCallRingtonePlayer {

    private var mediaPlayer: MediaPlayer? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var vibrator: Vibrator? = null
    private var previousStreamVolume: Int? = null

    /**
     * Bumped on every [stop] (and each new [start]) so an in-flight [MediaPlayer]
     * prepare/start that loses the race with hangup is released instead of orphaned.
     */
    private var startGeneration: Int = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoStopRunnable = Runnable {
        Log.i(TAG, "Auto-stopping incoming ringtone after timeout")
        stop()
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> stop()
        }
    }

    fun start(context: Context) {
        val (generation, staleResources) = synchronized(this) {
            if (isPlayerActivelyPlaying()) {
                return
            }
            val nextGeneration = ++startGeneration
            nextGeneration to detachPlayerResources()
        }
        releaseDetachedResources(staleResources)
        scheduleAutoStop()

        val appContext = context.applicationContext
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val manager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        synchronized(this) {
            if (generation != startGeneration) {
                return
            }
            audioManager = manager
            // Volume / focus / wake lock must never abort incoming-call delivery
            // (e.g. SecurityException when Do Not Disturb blocks STREAM_RING changes).
            runCatching { setStreamToMaxVolume(manager) }
                .onFailure { Log.w(TAG, "Failed to raise ringtone stream volume", it) }
            runCatching { requestAudioFocus(manager, attributes) }
                .onFailure { Log.w(TAG, "Failed to request ringtone audio focus", it) }
            runCatching { acquireWakeLock(appContext) }
                .onFailure { Log.w(TAG, "Failed to acquire ringtone wake lock", it) }
            startVibration(appContext)
        }

        val ringtoneUri = resolveRingtoneUri(appContext)
        if (ringtoneUri == null) {
            Log.w(TAG, "No default ringtone URI available; vibration only")
            return
        }

        var player: MediaPlayer? = null
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(attributes)
                isLooping = true
                setVolume(MEDIA_PLAYER_MAX_VOLUME, MEDIA_PLAYER_MAX_VOLUME)
                setDataSource(appContext, ringtoneUri)
                prepare()
            }
            synchronized(this) {
                if (generation != startGeneration) {
                    // Hangup/stop won the race while prepare() was blocking.
                    runCatching { player?.release() }
                    return
                }
                player?.start()
                mediaPlayer = player
                player = null
            }
        } catch (error: Exception) {
            Log.w(TAG, "Failed to start incoming call ringtone", error)
            runCatching { player?.release() }
            stop()
        }
    }

    fun stop() {
        cancelAutoStop()
        val resources = synchronized(this) {
            startGeneration++
            detachPlayerResources()
        }
        releaseDetachedResources(resources)
    }

    private fun isPlayerActivelyPlaying(): Boolean {
        val player = mediaPlayer ?: return false
        return runCatching { player.isPlaying }.getOrDefault(false)
    }

    private fun scheduleAutoStop() {
        cancelAutoStop()
        mainHandler.postDelayed(autoStopRunnable, RINGTONE_MAX_DURATION_MS)
    }

    private fun cancelAutoStop() {
        mainHandler.removeCallbacks(autoStopRunnable)
    }

    private fun resolveRingtoneUri(context: Context): Uri? {
        InfobipCallSdkRegistry.config?.incomingCallRingtoneUri?.let { return it }

        return RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            ?: Settings.System.DEFAULT_RINGTONE_URI
            ?: runCatching {
                RingtoneManager(context).getRingtoneUri(0)
            }.getOrNull()
    }

    private fun startVibration(context: Context) {
        val vib = resolveVibrator(context) ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(
                    VibrationEffect.createWaveform(VIBRATION_PATTERN, /* repeatIndex */ 0),
                )
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(VIBRATION_PATTERN, /* repeat */ 0)
            }
            vibrator = vib
        } catch (error: Exception) {
            Log.w(TAG, "Failed to start incoming call vibration", error)
        }
    }

    private fun resolveVibrator(context: Context): Vibrator? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    private fun setStreamToMaxVolume(manager: AudioManager) {
        previousStreamVolume = manager.getStreamVolume(PLAYBACK_STREAM)
        val maxVolume = manager.getStreamMaxVolume(PLAYBACK_STREAM)
        // Throws SecurityException when Do Not Disturb / volume policy blocks changes.
        manager.setStreamVolume(PLAYBACK_STREAM, maxVolume, 0)
    }

    private fun requestAudioFocus(manager: AudioManager, attributes: AudioAttributes) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
            audioFocusRequest = request
            manager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(
                audioFocusListener,
                PLAYBACK_STREAM,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            )
        }
    }

    private fun acquireWakeLock(context: Context) {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "InfobipUiSdk:IncomingCallRingtone",
        ).apply {
            acquire(RINGTONE_WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun detachPlayerResources(): PlayerResources {
        val resources = PlayerResources(
            player = mediaPlayer,
            manager = audioManager,
            focusRequest = audioFocusRequest,
            lock = wakeLock,
            vib = vibrator,
            savedStreamVolume = previousStreamVolume,
        )
        mediaPlayer = null
        audioManager = null
        audioFocusRequest = null
        wakeLock = null
        vibrator = null
        previousStreamVolume = null
        return resources
    }

    private fun releaseDetachedResources(resources: PlayerResources) {
        resources.player?.run {
            try {
                if (isPlaying) {
                    stop()
                }
            } catch (_: Exception) {
            }
            release()
        }

        resources.vib?.cancel()

        resources.manager?.let { manager ->
            resources.savedStreamVolume?.let { volume ->
                runCatching { manager.setStreamVolume(PLAYBACK_STREAM, volume, 0) }
                    .onFailure { Log.w(TAG, "Failed to restore ringtone stream volume", it) }
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    resources.focusRequest?.let { manager.abandonAudioFocusRequest(it) }
                } else {
                    @Suppress("DEPRECATION")
                    manager.abandonAudioFocus(audioFocusListener)
                }
            }.onFailure { Log.w(TAG, "Failed to abandon ringtone audio focus", it) }
        }

        resources.lock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
            }
        }
    }

    private data class PlayerResources(
        val player: MediaPlayer?,
        val manager: AudioManager?,
        val focusRequest: AudioFocusRequest?,
        val lock: PowerManager.WakeLock?,
        val vib: Vibrator?,
        val savedStreamVolume: Int?,
    )

    private const val TAG = "IncomingCallRingtone"
    private const val PLAYBACK_STREAM = AudioManager.STREAM_RING
    private const val MEDIA_PLAYER_MAX_VOLUME = 1f
    private const val RINGTONE_WAKE_LOCK_TIMEOUT_MS = 60_000L
    /** Safety net when Infobip never delivers hangup/error (MediaPlayer loops forever). */
    private const val RINGTONE_MAX_DURATION_MS = 60_000L
    private val VIBRATION_PATTERN = longArrayOf(0, 1000, 1000)
}
