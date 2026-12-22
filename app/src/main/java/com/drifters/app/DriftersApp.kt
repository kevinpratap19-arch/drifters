package com.drifters.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.drifters.app.bridge.RideEventBus
import com.drifters.app.worker.ReminderWorker
import java.io.File

class DriftersApp : Application() {

    companion object {
        const val CHANNEL_RIDE_LIVE = "drifters_ride_live"
        const val CHANNEL_REMINDERS = "drifters_reminders"
        const val CHANNEL_BT_TRIGGER = "drifters_bt_trigger"
        const val CHANNEL_SOS = "drifters_sos"
        const val CHANNEL_TRACKING = "drifters_tracking"
        const val PREFS_NAME = "drifters_native_state"
    }

    override fun onCreate() {
        super.onCreate()
        // GPS points recorded while the page isn't listening go here, so they survive the app being killed
        RideEventBus.spoolFile = File(filesDir, "pending_fixes.jsonl")
        createNotificationChannels()
        ReminderWorker.scheduleDaily(this)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_RIDE_LIVE,
                "Active Trip Telemetry",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent lock-screen speed, distance & Break/Resume controls while riding"
                setShowBadge(false)
            }
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_REMINDERS,
                "Maintenance & Document Alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Service km reminders and Insurance, PUC & RC expiry alerts"
            }
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_BT_TRIGGER,
                "Bluetooth Auto-Start",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Prompts to start a ride when your helmet intercom, bike cluster, or car stereo connects"
            }
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_TRACKING,
                "Ride tracking stopped",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Tells you when Android closed Drifters in the middle of a ride"
            }
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SOS,
                "Crash & Emergency SOS",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "High-priority alerts when a possible crash impact is detected"
            }
        )
    }
}
