package com.drifters.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.drifters.app.ride.RideWatchdog
import com.drifters.app.worker.ReminderWorker

class BootReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            ReminderWorker.scheduleDaily(context)
            // The phone restarted in the middle of a ride
            if (RideWatchdog.isRideMarked(context)) RideWatchdog.notifyStopped(context)
        }
    }
}
