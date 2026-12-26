package com.dreyev.vlink.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.dreyev.vlink.MainActivity
import com.dreyev.vlink.R
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.data.AppLog
import com.dreyev.vlink.data.TripMonitor

/** "Trip ended: keep these going?" as a notification, for when the phone is locked or on another app. */
object TripEndNotice {
    private const val CHANNEL = "trip_end"
    private const val ID = 2

    fun show(context: Context, q: TripMonitor.Question) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Trip ended", NotificationManager.IMPORTANCE_HIGH))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), flags)
        fun action(code: Int, name: String) = PendingIntent.getBroadcast(context, code, Intent(context, TripEndReceiver::class.java).setAction(name), flags)
        val title = "Trip ended. Keep these going?"
        // What the driver asked for stays off a locked screen that hides private notifications.
        val public = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_launcher_fg).setContentTitle(title).build()
        val text = q.items.joinToString("\n")
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle(title)
            .setContentText(q.items.joinToString(" · "))
            .setStyle(NotificationCompat.BigTextStyle().bigText("$text\nPaused now. They close in ${TripMonitor.ANSWER_MS / 60_000} minutes without an answer."))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public)
            .setTimeoutAfter(TripMonitor.ANSWER_MS)
            .setContentIntent(open)
            .addAction(0, "Keep going", action(1, TripEndReceiver.KEEP))
            .addAction(0, "Close them", action(2, TripEndReceiver.CLOSE))
            .build()
        try { nm.notify(ID, n) } catch (e: Exception) { AppLog.error("trip: notification", e) }
    }

    fun cancel(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(ID)
}

/** The notification's buttons. */
class TripEndReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? VLinkApp ?: return
        TripEndNotice.cancel(context)
        when (intent.action) { KEEP -> app.trip.keepGoing(); CLOSE -> app.trip.close() }
    }

    companion object { const val KEEP = "com.dreyev.vlink.TRIP_KEEP"; const val CLOSE = "com.dreyev.vlink.TRIP_CLOSE" }
}
