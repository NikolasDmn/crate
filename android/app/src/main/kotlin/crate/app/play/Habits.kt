package crate.app.play

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import crate.app.R
import crate.app.graph
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/** What to do when a pair of headphones or a speaker connects: set the volume, and start playing. */
object Habits {
    private const val CHANNEL = "headphones"
    private const val NOTICE = 7_001

    /** Sets the volume that [output] is meant to have. True when the music should start as well. */
    suspend fun greet(context: Context, output: Output): Boolean {
        val habit = context.graph.settings.choices.value.habits[output.key] ?: return false
        // The phone brings back its own volume for the new output first.
        delay(1_000)
        val audio = context.getSystemService(AudioManager::class.java)
        habit.volume?.let { share ->
            // Refused by some phones while they are set to do not disturb.
            runCatching {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, (share * audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).roundToInt(), 0)
            }
        }
        // Headphones put on for a video or a call are not for music.
        return habit.play && !audio.isMusicActive && audio.mode == AudioManager.MODE_NORMAL
    }

    /** Starts the music the way a headphone button does, or offers to when Android won't allow it from here. */
    fun play(context: Context, output: Output) {
        if (!SavedQueue.exists(context, context.graph.accountKey)) return
        try {
            ContextCompat.startForegroundService(context, playIntent(context))
        } catch (e: IllegalStateException) {
            offer(context, output)
        }
    }

    /** One tap to start the music. */
    fun offer(context: Context, output: Output) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = NotificationManagerCompat.from(context)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Headphones", NotificationManager.IMPORTANCE_DEFAULT))
        val tap = PendingIntent.getForegroundService(context, 0, playIntent(context), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(
            NOTICE,
            NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_play)
                .setContentTitle("Play on ${output.name}").setContentText("Tap to continue your queue")
                .setContentIntent(tap).setAutoCancel(true).setTimeoutAfter(10 * 60_000).setSilent(true).build(),
        )
    }

    fun clear(context: Context) = NotificationManagerCompat.from(context).cancel(NOTICE)

    private fun playIntent(context: Context) = Intent(Intent.ACTION_MEDIA_BUTTON).setClass(context, PlaybackService::class.java)
        .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))

    /** Whether headphones are noticed while crate is closed. */
    fun worksClosed(context: Context) = Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}

/** Bluetooth headphones that connect while nothing plays. [PlaybackService] notices them by itself while it runs. */
class HeadphoneReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED || PlaybackService.audioSession != 0) return
        val graph = context.graph
        if (graph.settings.choices.value.habits.isEmpty()) return
        val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        // Watches and keyboards connect too. Without the permission to read its name, any device may be the one.
        val name = try { device?.name } catch (e: SecurityException) { null }
        if (name != null && "bluetooth $name" !in graph.settings.choices.value.habits) return
        val pending = goAsync()
        graph.scope.launch {
            try {
                // Connected comes first, and ready for music a moment later.
                val output = withTimeoutOrNull(7_000) { graph.outputs.now.first { it.key.startsWith("bluetooth") && it.key in graph.settings.choices.value.habits } }
                if (output != null && Habits.greet(context, output) && PlaybackService.audioSession == 0) Habits.play(context, output)
            } finally {
                pending.finish()
            }
        }
    }
}
