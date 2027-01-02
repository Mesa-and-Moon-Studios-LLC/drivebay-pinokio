package com.lordstryfe.drivebay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlin.concurrent.thread

/**
 * Join-request notifications on a phone host (3.39.3).
 * When another device asks to join this phone, the notification shade shows
 * "<device name> is trying to join your network." with Deny, Approve, and Review.
 * Deny and Approve act from the notification through [JoinRequestReceiver]; Review opens My devices.
 */
object JoinRequestNotifier {
    const val CHANNEL = "join_requests"
    const val ACTION_APPROVE = "com.lordstryfe.drivebay.JOIN_APPROVE"
    const val ACTION_DENY = "com.lordstryfe.drivebay.JOIN_DENY"
    const val EXTRA_REQUEST_ID = "joinRequestId"
    const val EXTRA_REVIEW = "reviewJoinRequests"
    private const val ID_BASE = 0x4A00
    val ACTION_ORDER = listOf("Deny", "Approve", "Review")

    fun install(context: Context) {
        val app = context.applicationContext
        MesaSponsor.attach(app)
        ensureChannel(app)
        MesaSponsor.onNewHostRequest = { row -> show(app, row) }
        MesaSponsor.onHostRequestClosed = { id -> cancel(app, id) }
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Join requests", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Another device is trying to join your Drivebay network"
            },
        )
    }

    fun notificationId(requestId: String): Int = ID_BASE + (requestId.hashCode() and 0x0FFF)

    fun message(name: String): String = name.ifBlank { "A device" } + " is trying to join your network."

    private fun reviewIntent(context: Context, requestId: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(EXTRA_REVIEW, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(context, notificationId(requestId), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun actionIntent(context: Context, action: String, requestId: String): PendingIntent {
        val intent = Intent(context, JoinRequestReceiver::class.java).setAction(action).putExtra(EXTRA_REQUEST_ID, requestId)
        // Distinct data so Approve and Deny never share one PendingIntent.
        intent.data = android.net.Uri.parse("drivebay-join://" + action.substringAfterLast('.') + "/" + requestId)
        return PendingIntent.getBroadcast(context, notificationId(requestId), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun show(context: Context, row: MesaSponsor.HostRequest) {
        ensureChannel(context)
        val review = reviewIntent(context, row.id)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Drivebay join request")
            .setContentText(message(row.name))
            .setStyle(NotificationCompat.BigTextStyle().bigText(message(row.name)))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setAutoCancel(true)
            .setContentIntent(review)
            .addAction(0, "Deny", actionIntent(context, ACTION_DENY, row.id))
            .addAction(0, "Approve", actionIntent(context, ACTION_APPROVE, row.id))
            .addAction(0, "Review", review)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notificationId(row.id), notification) }
    }

    /** Replace the request notification with the result, no buttons. */
    fun showResult(context: Context, requestId: String, text: String) {
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Drivebay join request")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setTimeoutAfter(60_000)
            .setContentIntent(reviewIntent(context, requestId))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notificationId(requestId), notification) }
    }

    fun cancel(context: Context, requestId: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(notificationId(requestId)) }
    }
}

/** Handles Deny and Approve tapped on a join-request notification, without opening the app. */
class JoinRequestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(JoinRequestNotifier.EXTRA_REQUEST_ID).orEmpty()
        val action = intent.action
        if (id.isBlank() || (action != JoinRequestNotifier.ACTION_APPROVE && action != JoinRequestNotifier.ACTION_DENY)) return
        val app = context.applicationContext
        MesaSponsor.attach(app)
        val pending = goAsync()
        thread(name = "mesa-join-notification") {
            try {
                val row = MesaSponsor.localRequest(id)
                val name = row?.name?.ifBlank { "That device" } ?: "That device"
                val error = if (action == JoinRequestNotifier.ACTION_APPROVE) MesaSponsor.approveLocal(id) else MesaSponsor.denyLocal(id)
                val text = when {
                    error != null -> "That join request is no longer waiting."
                    action == JoinRequestNotifier.ACTION_APPROVE -> "Approved. $name can now join this phone."
                    else -> "Denied. $name was not allowed to join."
                }
                JoinRequestNotifier.showResult(app, id, text)
            } finally {
                pending.finish()
            }
        }
    }
}
