package com.spotmute

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Runs in the background once the user grants "Notification access".
 * Also runs as a persistent Foreground Service so Android does not freeze or kill it when the
 * app is minimized, the screen is off, or the task is swiped away.
 *
 * Inputs : Spotify's media session (metadata + playback state), Spotify broadcasts, and Spotify's notification text.
 * Output : lowers the music volume while the evidence says an ad is playing, restores it after.
 *
 * Everything runs on the main thread (callbacks are registered with a main-looper Handler),
 * so no locking is needed for the fields below.
 *
 * Background reliability (v1.0.4):
 *  - a heartbeat re-reads Spotify's session every few seconds, so a missed callback while the
 *    process was throttled in the background can no longer leave an ad unmuted (or music muted);
 *  - watchers are registered exactly once per connection (no duplicate callbacks after a rebind);
 *  - if Android disconnects the listener, we keep asking it to rebind until it does;
 *  - a partial wake lock is held only while an ad is muted, so the restore fires on time with
 *    the screen off;
 *  - the "stuck ad" safety timeout is per ad item and does not re-mute the same item, which
 *    stops the mute/unmute flapping during long ad breaks.
 */
class SpotMuteListenerService : NotificationListenerService() {

    companion object {
        val SPOTIFY_PACKAGES = setOf("com.spotify.music", "com.spotify.lite")

        /** Wait this long before restoring, so a brief metadata flicker does not un-mute mid-ad. */
        private const val RESTORE_DELAY_MS = 300L

        /** A single Spotify ad item is never this long; past it we assume detection is stuck. */
        private const val SINGLE_AD_TIMEOUT_MS = 75_000L

        /** Heartbeat while Spotify has a session / while it does not. */
        private const val HEARTBEAT_ACTIVE_MS = 4_000L
        private const val HEARTBEAT_IDLE_MS = 15_000L

        private const val REBIND_RETRY_MS = 30_000L
        private const val WAKELOCK_TIMEOUT_MS = 3 * 60_000L

        private const val CHANNEL_ID = "spotmute_fg_service"
        private const val NOTIFICATION_ID = 2026
    }

    private val handler = Handler(Looper.getMainLooper())
    private val me by lazy { ComponentName(this, SpotMuteListenerService::class.java) }
    private val sessions by lazy { getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager }
    private val volume by lazy { VolumeController(this) }
    private val audioPlayer by lazy { AdAudioPlayer(this) }

    private var connected = false
    private var watchersRegistered = false
    private var isForeground = false
    private var fgFailureLogged = false
    private var controller: MediaController? = null
    private var notifTitle = ""
    private var notifText = ""
    private var adActive = false
    private var adMutedStartTime = 0L
    private var restoreTask: Runnable? = null
    private var lastNotificationText = ""

    /** Identity of the ad item currently playing, and when that item started. */
    private var currentAdKey = ""
    private var currentAdStart = 0L
    /** Ad item the safety timeout gave up on; not muted again until a different item plays. */
    private var stuckAdKey = ""

    private var wakeLock: PowerManager.WakeLock? = null

    // Safety watchdog: poll every second while muted so the volume is restored even if callbacks are missed.
    private val muteWatchdog = object : Runnable {
        override fun run() {
            if (adActive || volume.isMutedByUs()) {
                evaluate("watchdog poll")
                handler.postDelayed(this, 1000L)
            }
        }
    }

    // Heartbeat: re-sync with Spotify's session periodically for as long as the listener is connected.
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!connected) return
            resyncSessions()
            if (controller != null) evaluate("heartbeat")
            handler.postDelayed(this, if (controller != null) HEARTBEAT_ACTIVE_MS else HEARTBEAT_IDLE_MS)
        }
    }

    // Keep asking Android to reconnect us after a disconnect, until it does.
    private val rebindRetry = object : Runnable {
        override fun run() {
            if (connected) return
            try {
                NotificationListenerService.requestRebind(me)
            } catch (_: Exception) {}
            handler.postDelayed(this, REBIND_RETRY_MS)
        }
    }

    // Direct Spotify BroadcastReceiver for instant track change detection
    // (works when "Device Broadcast Status" is on in Spotify settings).
    private val spotifyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                "com.spotify.music.metadatachanged",
                "com.spotify.music.playbackstatechanged",
                "com.spotify.music.queuechanged" -> evaluate("Spotify broadcast ($action)")
            }
        }
    }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { list -> attach(list.orEmpty()) }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = evaluate("metadata changed")
        override fun onPlaybackStateChanged(state: PlaybackState?) = evaluate("playback state changed")
        override fun onSessionDestroyed() {
            detach()
            evaluate("Spotify session ended")
            // Spotify often recreates its session (e.g. around ads); pick up the new one right away.
            resyncSessions()
        }
    }

    // Re-evaluate when the user changes a setting in the UI (not on our own mute-state writes).
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.K_ENABLED || key == Prefs.K_AD_PERCENT || key == Prefs.K_EXTRA_TITLES ||
            key == Prefs.K_SUBSTITUTE_MUSIC || key == Prefs.K_MUTE_SYSTEM_VOLUME) {
            if (!Prefs.isSubstituteMusicEnabled(this)) {
                audioPlayer.cutOff()
            }
            if (key == Prefs.K_EXTRA_TITLES) stuckAdKey = ""
            evaluate("settings changed")
        }
    }

    // ---- Lifecycle & Foreground Service management -----------------------------------------

    override fun onCreate() {
        super.onCreate()
        startForegroundServiceCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundServiceCompat()
        if (connected) {
            evaluate("service start command")
        } else {
            // Started (e.g. by the app or a sticky restart) but Android has not bound the listener yet.
            handler.removeCallbacks(rebindRetry)
            handler.post(rebindRetry)
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        SpotMuteBus.addLog("App swiped away, background listener stays active")
        startForegroundServiceCompat()
        if (!connected) {
            try { NotificationListenerService.requestRebind(me) } catch (_: Exception) {}
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SpotMute Background Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps SpotMute running in background to detect and mute Spotify ads"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SpotMute")
            .setContentText(statusText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun currentNotificationText(): String = when {
        !Prefs.isEnabled(this) -> "SpotMute is paused"
        adActive -> "Ad detected — Volume muted"
        connected -> "Active — Monitoring Spotify"
        else -> "Waiting for notification access…"
    }

    private fun startForegroundServiceCompat() {
        createNotificationChannel()
        val text = currentNotificationText()
        val notification = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForeground = true
            fgFailureLogged = false
            lastNotificationText = text
        } catch (e: Exception) {
            // Android 12+ refuses to start a foreground service from the background in some cases.
            // The listener still works; we retry on the next app open / start command.
            if (!fgFailureLogged) {
                SpotMuteBus.addLog("Foreground mode not allowed right now (${e.javaClass.simpleName}); open SpotMute once to re-enable it")
                fgFailureLogged = true
            }
        }
    }

    private fun updateNotification(text: String) {
        if (text == lastNotificationText) return
        lastNotificationText = text
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {}
    }

    // ---- NotificationListenerService lifecycle ---------------------------------------------

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        handler.removeCallbacks(rebindRetry)
        startForegroundServiceCompat()
        registerWatchers()

        try {
            activeNotifications
                ?.firstOrNull { it.packageName in SPOTIFY_PACKAGES }
                ?.let { readNotification(it) }
        } catch (_: Exception) {
            // best effort only
        }
        SpotMuteBus.addLog("Listener connected")
        resyncSessions()
        evaluate("listener connected")
        updateNotification(currentNotificationText())

        handler.removeCallbacks(heartbeat)
        handler.postDelayed(heartbeat, HEARTBEAT_ACTIVE_MS)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        restoreNow("listener disconnected")
        connected = false
        shutdownWatchers()
        SpotMuteBus.publish(Status(listenerConnected = false))
        SpotMuteBus.addLog("Listener disconnected by Android, asking to reconnect")
        updateNotification("Reconnecting… tap to check permissions")
        // Ask the system to reconnect us, and keep asking until it does.
        handler.removeCallbacks(rebindRetry)
        handler.post(rebindRetry)
    }

    override fun onDestroy() {
        restoreNow("service destroyed")
        connected = false
        shutdownWatchers()
        handler.removeCallbacks(rebindRetry)
        audioPlayer.release()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName !in SPOTIFY_PACKAGES) return
        readNotification(sbn)
        if (controller == null) resyncSessions()
        evaluate("Spotify notification updated")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName !in SPOTIFY_PACKAGES) return
        notifTitle = ""
        notifText = ""
        evaluate("Spotify notification removed")
    }

    // ---- Watchers & session handling -------------------------------------------------------

    private fun registerWatchers() {
        if (watchersRegistered) return
        watchersRegistered = true
        Prefs.register(this, prefsListener)

        try {
            val filter = IntentFilter().apply {
                addAction("com.spotify.music.metadatachanged")
                addAction("com.spotify.music.playbackstatechanged")
                addAction("com.spotify.music.queuechanged")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(spotifyReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(spotifyReceiver, filter)
            }
        } catch (e: Exception) {
            SpotMuteBus.addLog("Spotify broadcast registration failed: ${e.message}")
        }

        try {
            sessions.addOnActiveSessionsChangedListener(sessionsListener, me, handler)
        } catch (e: SecurityException) {
            SpotMuteBus.addLog("Media session access denied: ${e.message}")
        }
    }

    private fun shutdownWatchers() {
        cancelRestore()
        audioPlayer.cutOff()
        handler.removeCallbacks(muteWatchdog)
        handler.removeCallbacks(heartbeat)
        adMutedStartTime = 0L
        detach()
        if (watchersRegistered) {
            watchersRegistered = false
            try { unregisterReceiver(spotifyReceiver) } catch (_: Exception) {}
            try { sessions.removeOnActiveSessionsChangedListener(sessionsListener) } catch (_: Exception) {}
            Prefs.unregister(this, prefsListener)
        }
    }

    /** Re-read the active sessions; re-attaches if Spotify's session changed while we were not looking. */
    private fun resyncSessions() {
        if (!connected) return
        try {
            attach(sessions.getActiveSessions(me))
        } catch (e: SecurityException) {
            SpotMuteBus.addLog("Media session access denied: ${e.message}")
        } catch (_: Exception) {}
    }

    private fun attach(list: List<MediaController>) {
        val spotify = list.firstOrNull { it.packageName in SPOTIFY_PACKAGES }
        val current = controller
        if (spotify == null && current == null) return
        if (spotify != null && current != null && spotify.sessionToken == current.sessionToken) return
        detach()
        controller = spotify
        spotify?.registerCallback(controllerCallback, handler)
        SpotMuteBus.addLog(if (spotify != null) "Attached to Spotify media session" else "Spotify session gone")
        evaluate("session changed")
    }

    private fun detach() {
        try { controller?.unregisterCallback(controllerCallback) } catch (_: Exception) {}
        controller = null
    }

    private fun readNotification(sbn: StatusBarNotification) {
        val extras = sbn.notification?.extras ?: return
        notifTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        notifText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
    }

    private fun snapshot(c: MediaController): MetaSnapshot {
        val m = c.metadata
        val ps = c.playbackState
        fun str(key: String): String = m?.getString(key).orEmpty()

        val title = str(MediaMetadata.METADATA_KEY_TITLE).ifEmpty { str(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) }
        val artist = str(MediaMetadata.METADATA_KEY_ARTIST).ifEmpty { str(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) }
        val state = ps?.state

        // If metadata has clearly moved to a new track, don't pass stale notification text
        val useNotif = notifTitle.isEmpty() || notifTitle.equals(title, ignoreCase = true) || title.equals("spotify", ignoreCase = true)
        val effectiveNotifTitle = if (useNotif) notifTitle else ""
        val effectiveNotifText = if (useNotif) notifText else ""

        return MetaSnapshot(
            title = title,
            artist = artist,
            album = str(MediaMetadata.METADATA_KEY_ALBUM),
            mediaId = str(MediaMetadata.METADATA_KEY_MEDIA_ID),
            durationMs = m?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
            canSkipNext = ps?.let { (it.actions and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L },
            playing = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING,
            notifTitle = effectiveNotifTitle,
            notifText = effectiveNotifText,
        )
    }

    private fun adKeyOf(s: MetaSnapshot): String =
        "${s.title.trim().lowercase()}|${s.artist.trim().lowercase()}|${s.mediaId.trim().lowercase()}|${s.durationMs}"

    // ---- Core decision -----------------------------------------------------------------------

    private fun evaluate(reason: String) {
        if (!connected) return
        val c = controller
        val enabled = Prefs.isEnabled(this)

        var snap: MetaSnapshot? = null
        var verdict = Verdict(false, 0, emptyList())
        if (c != null && enabled) {
            snap = try { snapshot(c) } catch (_: Exception) { null }
            if (snap != null) {
                verdict = AdDetector.evaluate(snap, AdDetector.parseExtra(Prefs.extraTitles(this)))
            }
        }
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val playing = snap?.playing == true || audioManager.isMusicActive

        // Per-item safety timeout: if the same "ad" item has been muted for too long, detection is
        // probably wrong for this track. Restore once and leave that item alone until it changes.
        var adNow = verdict.isAd
        if (adNow && snap != null) {
            val key = adKeyOf(snap)
            val now = System.currentTimeMillis()
            if (key == stuckAdKey) {
                adNow = false
            } else {
                if (key != currentAdKey) {
                    currentAdKey = key
                    currentAdStart = now
                } else if (snap.playing && now - currentAdStart > SINGLE_AD_TIMEOUT_MS) {
                    SpotMuteBus.addLog("Safety timeout: \"${snap.title}\" muted for ${(now - currentAdStart) / 1000}s, restoring and ignoring this item")
                    stuckAdKey = key
                    adNow = false
                }
            }
        } else if (!adNow) {
            currentAdKey = ""
            currentAdStart = 0L
            if (snap != null && stuckAdKey.isNotEmpty() && adKeyOf(snap) != stuckAdKey) stuckAdKey = ""
        }

        if (adNow) {
            cancelRestore()
            if (!adActive) {
                adMutedStartTime = System.currentTimeMillis()
                SpotMuteBus.addLog("AD detected (score ${verdict.score}; $reason): ${verdict.signals.joinToString("; ")}")
                acquireWakeLock()
                handler.removeCallbacks(muteWatchdog)
                handler.postDelayed(muteWatchdog, 1000L)
                if (Prefs.isSubstituteMusicEnabled(this)) {
                    audioPlayer.startPlaying()
                }
            }
            val muteMsg = volume.muteForAd()
            if (muteMsg.isNotEmpty()) {
                SpotMuteBus.addLog("Mute: $muteMsg")
            }
        } else {
            if (adActive) {
                SpotMuteBus.addLog("Ad no longer detected ($reason)")
                audioPlayer.cutOff()
                recordAdStats()
            }
            if (volume.isMutedByUs()) {
                scheduleRestore(if (!enabled) "SpotMute switched off" else "ad ended")
            } else {
                handler.removeCallbacks(muteWatchdog)
                releaseWakeLock()
            }
        }
        adActive = adNow
        updateNotification(currentNotificationText())

        publishStatus(c, enabled, snap, verdict.copy(isAd = adNow), playing, adNow)
    }

    private fun recordAdStats() {
        if (adMutedStartTime > 0L) {
            val elapsedSec = ((System.currentTimeMillis() - adMutedStartTime) / 1000L).coerceIn(1L, 120L)
            Prefs.incrementAdStats(this, elapsedSec)
            SpotMuteBus.addLog("Ad silenced for ${elapsedSec}s (total ads: ${Prefs.adsMutedCount(this)})")
            adMutedStartTime = 0L
        }
    }

    private fun publishStatus(
        c: MediaController?,
        enabled: Boolean,
        snap: MetaSnapshot?,
        verdict: Verdict,
        playing: Boolean,
        adNow: Boolean
    ) {
        SpotMuteBus.publish(
            Status(
                listenerConnected = connected,
                spotifyFound = c != null,
                state = when {
                    !enabled -> "off"
                    c == null -> "idle"
                    adNow -> "ad"
                    else -> "music"
                },
                playing = playing,
                mutedByUs = volume.isMutedByUs(),
                title = snap?.title.orEmpty(),
                artist = snap?.artist.orEmpty(),
                album = snap?.album.orEmpty(),
                score = verdict.score,
                signals = verdict.signals,
                adsMutedCount = Prefs.adsMutedCount(this),
                timeSavedSeconds = Prefs.timeSavedSec(this),
            )
        )
    }

    // ---- Wake lock (only while an ad is muted) ------------------------------------------------

    private fun acquireWakeLock() {
        try {
            val wl = wakeLock ?: (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SpotMute:adMute")
                .also { it.setReferenceCounted(false); wakeLock = it }
            wl.acquire(WAKELOCK_TIMEOUT_MS)
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
    }

    // ---- Restore helpers ---------------------------------------------------------------------

    private fun scheduleRestore(why: String) {
        if (restoreTask != null) return
        val task = Runnable {
            restoreTask = null
            audioPlayer.cutOff()
            val out = volume.restoreAfterAd()
            SpotMuteBus.addLog("Restore ($why): ${out.message}")
            recordAdStats()
            adActive = false
            handler.removeCallbacks(muteWatchdog)
            releaseWakeLock()
            // Re-check right away: if a new ad started during the delay, it gets muted again.
            evaluate("after restore")
        }
        restoreTask = task
        handler.postDelayed(task, RESTORE_DELAY_MS)
    }

    private fun cancelRestore() {
        restoreTask?.let { handler.removeCallbacks(it) }
        restoreTask = null
    }

    private fun restoreNow(why: String) {
        cancelRestore()
        audioPlayer.cutOff()
        handler.removeCallbacks(muteWatchdog)
        if (adActive) recordAdStats()
        adMutedStartTime = 0L
        adActive = false
        if (volume.isMutedByUs()) {
            SpotMuteBus.addLog("Restore ($why): ${volume.restoreAfterAd().message}")
        }
        releaseWakeLock()
        val c = controller
        val enabled = Prefs.isEnabled(this)
        val snap = c?.let { try { snapshot(it) } catch (_: Exception) { null } }
        val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        val playing = snap?.playing == true || audioManager.isMusicActive
        publishStatus(c, enabled, snap, Verdict(false, 0, emptyList()), playing, false)
    }
}
