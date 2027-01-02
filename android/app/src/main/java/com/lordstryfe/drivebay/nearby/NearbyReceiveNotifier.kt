package com.lordstryfe.drivebay.nearby

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** "<device> wants to send <file>" with Decline and Accept, in the notification shade. */
object NearbyReceiveNotifier {
    const val CHANNEL = "nearby_files"
    const val ACTION_ACCEPT = "com.lordstryfe.drivebay.NEARBY_ACCEPT"
    const val ACTION_DECLINE = "com.lordstryfe.drivebay.NEARBY_DECLINE"
    const val EXTRA_OFFER = "nearbyOfferId"
    private const val ID_BASE = 0x4E00

    fun notificationId(offerId: String) = ID_BASE + (offerId.hashCode() and 0x0FFF)

    fun message(from: String, file: String, size: Long) =
        from.ifBlank { "A nearby device" } + " wants to send " + file + " (" + NearbyChunks.sizeText(size) + ")"

    private fun ensureChannel(c: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val m = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (m.getNotificationChannel(CHANNEL) == null) {
            m.createNotificationChannel(NotificationChannel(CHANNEL, "Nearby files", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    private fun action(c: Context, a: String, offerId: String): PendingIntent {
        val i = Intent(c, NearbyReceiveReceiver::class.java).setAction(a).putExtra(EXTRA_OFFER, offerId)
        i.data = Uri.parse("drivebay-nearby://" + a.substringAfterLast('.') + "/" + Uri.encode(offerId))
        return PendingIntent.getBroadcast(c, notificationId(offerId), i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun show(context: Context, offerId: String, from: String, file: String, size: Long) {
        ensureChannel(context)
        val open = PendingIntent.getActivity(context, notificationId(offerId),
            Intent(context, NearbyActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = message(from, file, size)
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Nearby file")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setTimeoutAfter(120_000)
            .addAction(0, "Decline", action(context, ACTION_DECLINE, offerId))
            .addAction(0, "Accept", action(context, ACTION_ACCEPT, offerId))
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notificationId(offerId), n) }
    }

    fun cancel(context: Context, offerId: String) {
        runCatching { NotificationManagerCompat.from(context).cancel(notificationId(offerId)) }
    }
}

class NearbyReceiveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(NearbyReceiveNotifier.EXTRA_OFFER).orEmpty()
        if (id.isBlank()) return
        NearbyEngine.attach(context)
        when (intent.action) {
            NearbyReceiveNotifier.ACTION_ACCEPT -> NearbyEngine.answerOffer(id, true)
            NearbyReceiveNotifier.ACTION_DECLINE -> NearbyEngine.answerOffer(id, false)
        }
        NearbyReceiveNotifier.cancel(context, id)
    }
}
