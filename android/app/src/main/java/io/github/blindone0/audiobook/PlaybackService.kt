package io.github.blindone0.audiobook

import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Media.init(this)
    }
}

/**
 * Keeps playback alive when the app is not on screen and connects it to the system: the notification, lock screen,
 * headset and car buttons. Media3 puts the service in the foreground while playing and drops it when paused.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        Engine.init(applicationContext)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, Engine.sessionPlayer).setSessionActivity(open).build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** Swiping the app away: keep playing if something is playing, otherwise stop the service. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Engine.saveNow(true)
        if (!Engine.player.playWhenReady || Engine.player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        Engine.saveNow(true)
        session?.release()
        session = null
        super.onDestroy()
    }
}
