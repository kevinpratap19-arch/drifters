package com.drifters.app.ride

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.drifters.app.DriftersApp
import com.drifters.app.MainActivity
import com.drifters.app.R
import com.drifters.app.bridge.RideEventBus

/**
 * Tells the rider when Android stopped tracking in the middle of a ride (some phone brands kill apps
 * to save battery). While a ride runs, an alarm checks every 10 minutes that the service is still alive.
 */
class RideWatchdog : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isRideMarked(context)) return
        if (RideEventBus.isRideRunning) schedule(context) else notifyStopped(context)
    }

    companion object {
        private const val KEY_ACTIVE = "ride_active"
        private const val NOTIF_ID = 4202
        private const val EVERY_MS = 10 * 60 * 1000L

        private fun prefs(c: Context) = c.getSharedPreferences(DriftersApp.PREFS_NAME, Context.MODE_PRIVATE)

        private fun pending(c: Context): PendingIntent = PendingIntent.getBroadcast(
            c, 4202, Intent(c, RideWatchdog::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        fun isRideMarked(c: Context): Boolean = prefs(c).getBoolean(KEY_ACTIVE, false)

        fun rideStarted(c: Context) {
            prefs(c).edit().putBoolean(KEY_ACTIVE, true).apply()
            c.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
            schedule(c)
        }

        fun rideEnded(c: Context) {
            prefs(c).edit().putBoolean(KEY_ACTIVE, false).apply()
            try { c.getSystemService(AlarmManager::class.java)?.cancel(pending(c)) } catch (_: Exception) {}
            c.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        }

        private fun schedule(c: Context) {
            try {
                c.getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + EVERY_MS, pending(c)
                )
            } catch (_: Exception) {}
        }

        /** Tapping it opens the app, which shows the interrupted ride with everything recorded so far. */
        fun notifyStopped(c: Context) {
            val open = PendingIntent.getActivity(
                c, 4203,
                Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(c, DriftersApp.CHANNEL_TRACKING)
                .setSmallIcon(R.drawable.ic_notification_moto)
                .setContentTitle("Ride tracking stopped")
                .setContentText("Android closed Drifters during your ride. Tap to resume.")
                .setStyle(NotificationCompat.BigTextStyle().bigText(
                    "Android closed Drifters during your ride. Tap to resume; everything recorded so far is safe. " +
                        "To prevent this, set the battery option for Drifters to Unrestricted."
                ))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            try { c.getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, n) } catch (_: Exception) {}
        }
    }
}
