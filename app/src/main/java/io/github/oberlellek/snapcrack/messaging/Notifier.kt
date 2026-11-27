package io.github.oberlellek.snapcrack.messaging

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.oberlellek.snapcrack.MainActivity
import io.github.oberlellek.snapcrack.R

/** Local notifications. Their text is generated on the phone after decryption. */
object Notifier {
    const val CHANNEL_MESSAGES = "messages"
    const val CHANNEL_SYNC = "sync"
    const val EXTRA_OPEN_CHATS = "open_chats"
    const val SYNC_NOTIFICATION_ID = 1

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MESSAGES, "Snaps und Nachrichten", NotificationManager.IMPORTANCE_HIGH),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_SYNC, "Abrufen im Hintergrund", NotificationManager.IMPORTANCE_MIN),
        )
    }

    /** Android 13+ needs a runtime permission; older versions only the user's per-app switch. */
    fun canNotify(context: Context): Boolean {
        val enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (Build.VERSION.SDK_INT < 33) return enabled
        return enabled &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    fun notify(context: Context, peerId: String, title: String, text: String) {
        if (!canNotify(context)) return
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_OPEN_CHATS, true)
        val pending = PendingIntent.getActivity(
            context, peerId.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(peerId.hashCode(), notification)
        } catch (_: SecurityException) {
            // Permission revoked in the meantime.
        }
    }

    fun cancel(context: Context, peerId: String) {
        NotificationManagerCompat.from(context).cancel(peerId.hashCode())
    }

    fun syncNotification(context: Context) =
        NotificationCompat.Builder(context, CHANNEL_SYNC)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Snapcrack ruft Nachrichten ab")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .build()
}
