package crate.app.play

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import crate.app.MainActivity
import crate.app.R
import crate.app.graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Keeps this phone answering guests while the music is paused and the screen is off. Android would
 * put the app to sleep otherwise. Its notification says that the page is open, and closes it.
 */
class GuestService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var awake: PowerManager.WakeLock? = null

    // The queue lives in PlaybackService, which stays for as long as somebody is connected to it.
    private var player: ListenableFuture<MediaController>? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) graph.guests.stop()
        // Android wants it even from a service that is about to end.
        try {
            ServiceCompat.startForeground(this, NOTICE, notice(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (e: IllegalStateException) {
            stopSelf() // Not allowed now. Guests are still answered while the app is open or music plays.
            return START_NOT_STICKY
        }
        if (player == null) begin()
        return START_NOT_STICKY
    }

    private fun begin() {
        player = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "crate:guests").apply { acquire(LASTS_MS) }
        scope.launch {
            graph.guests.open.first { it == null }
            stopSelf()
        }
        scope.launch {
            // Nobody wants last night's page to keep the phone awake.
            delay(LASTS_MS)
            graph.guests.stop()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        player?.let(MediaController::releaseFuture)
        awake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun notice(): Notification {
        NotificationManagerCompat.from(this).createNotificationChannel(NotificationChannel(CHANNEL, "Guests", NotificationManager.IMPORTANCE_LOW))
        val app = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, GuestService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_qr)
            .setContentTitle("Guests can add songs").setContentIntent(app)
            .addAction(0, "Stop", stop).setOngoing(true).setSilent(true).build()
    }

    companion object {
        const val CHANNEL = "guests"
        private const val STOP = "crate.app.STOP_GUESTS"
        private const val NOTICE = 7_002
        private const val LASTS_MS = 12 * 3_600_000L

        /** From the page in the app, as Android allows it only from there. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, GuestService::class.java))
            } catch (e: IllegalStateException) {
                // The app was left meanwhile.
            }
        }
    }
}
