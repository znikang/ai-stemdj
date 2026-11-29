package com.example.stemdj

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat

/** Play / pause from outside the app (notification, lock screen, headset): set by the view model. */
object PlaybackControl {
    @Volatile var setPlaying: ((Boolean) -> Unit)? = null
    /** The activity is on screen (between onStart and onStop). */
    @Volatile var appVisible = true
}

/**
 * The app as a media player for Android: a media session with a "now playing"
 * notification (shade, lock screen, quick settings media controls; play / pause
 * there and on headsets), and a media-playback foreground service so playing
 * goes on with the screen off or another app in front.
 */
class PlaybackService : Service() {
    private lateinit var session: MediaSession
    private var foreground = false
    private var state = State("", "", 0, 0, false, 1f)

    data class State(val title: String, val subtitle: String, val durationMs: Long, val positionMs: Long,
                     val playing: Boolean, val speed: Float)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL_ID, "播放", NotificationManager.IMPORTANCE_LOW))
        session = MediaSession(this, "StemDJ").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { PlaybackControl.setPlaying?.invoke(true) }
                override fun onPause() { PlaybackControl.setPlaying?.invoke(false) }
                override fun onStop() { PlaybackControl.setPlaying?.invoke(false) }
            })
            setSessionActivity(openApp())
            isActive = true
        }
        instance = this
    }

    override fun onDestroy() {
        instance = null
        session.release()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_TOGGLE) PlaybackControl.setPlaying?.invoke(!state.playing)
        takePending()?.let { state = it }
        // startForegroundService() must be answered with startForeground() promptly.
        if (!foreground) show(force = true)
        apply(state)
        return START_NOT_STICKY
    }

    fun apply(s: State) {
        val changed = s.title != state.title || s.playing != state.playing || s.subtitle != state.subtitle
        state = s
        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, s.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, s.subtitle)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, s.durationMs)
            .build())
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
            .setState(if (s.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, s.positionMs,
                if (s.playing) s.speed else 0f)
            .build())
        if (changed || !foreground && s.playing) show(force = false)
    }

    private fun show(force: Boolean) {
        val n = notification()
        if (state.playing || force) {
            try {
                val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
                ServiceCompat.startForeground(this, NOTIFICATION_ID, n, type)
                foreground = true
            } catch (e: RuntimeException) {
                Log.w("StemDJ", "playback foreground refused", e)
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
            }
        }
        if (!state.playing && !force) {
            // Paused: keep the controls (to resume) but let Android stop the app if it needs to.
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
            foreground = false
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
        }
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notification(): Notification {
        val toggle = PendingIntent.getService(
            this, 1, Intent(this, PlaybackService::class.java).setAction(ACTION_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val action = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this,
                if (state.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play),
            if (state.playing) "暫停" else "播放", toggle,
        ).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(state.title.ifEmpty { "StemDJ" })
            .setContentText(state.subtitle)
            .setContentIntent(openApp())
            .setOngoing(state.playing)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0))
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 2
        private const val ACTION_TOGGLE = "com.example.stemdj.TOGGLE"
        @Volatile private var instance: PlaybackService? = null

        /**
         * Shows / updates the player. Starting it needs the app in front (call it
         * when a deck starts playing); afterwards updates go straight to it.
         */
        fun update(context: Context, s: State) {
            val svc = instance
            if (svc != null) { svc.apply(s); return }
            if (!s.playing) return
            runCatching {
                context.startForegroundService(Intent(context, PlaybackService::class.java))
            }.onFailure { Log.w("StemDJ", "playback service start refused", it) }
            pending = s
        }

        @Volatile private var pending: State? = null

        fun stop(context: Context) {
            context.stopService(Intent(context, PlaybackService::class.java))
        }

        internal fun takePending(): State? = pending.also { pending = null }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiped away from recents while paused: go away completely.
        if (!state.playing) stopSelf()
        super.onTaskRemoved(rootIntent)
    }
}
