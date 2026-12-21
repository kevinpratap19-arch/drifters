package com.drifters.app.worker

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.drifters.app.DriftersApp
import com.drifters.app.MainActivity
import com.drifters.app.R
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Daily background WorkManager job that checks synced Maintenance km intervals
 * and Insurance / PUC / RC document expiry dates, pushing native Android alerts.
 */
class ReminderWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val UNIQUE_WORK_NAME = "drifters_daily_reminders"

        fun scheduleDaily(context: Context) {
            val req = PeriodicWorkRequestBuilder<ReminderWorker>(12, TimeUnit.HOURS).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }

    override suspend fun doWork(): Result {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                applicationContext, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return Result.success()
        }

        val prefs = applicationContext.getSharedPreferences(DriftersApp.PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString("synced_state_json", null) ?: return Result.success()

        val alerts = mutableListOf<String>()
        try {
            val root = JSONObject(raw)
            val vehicles = root.optJSONArray("vehicles") ?: JSONArray()
            val maint = root.optJSONArray("maintenance") ?: JSONArray()
            val odoByVeh = mutableMapOf<Long, Pair<String, Double>>()
            val nowMs = System.currentTimeMillis()
            val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)

            for (i in 0 until vehicles.length()) {
                val v = vehicles.getJSONObject(i)
                val vid = v.optLong("id")
                val name = v.optString("name", "Vehicle")
                val odo = v.optDouble("odometerKm", 0.0)
                odoByVeh[vid] = name to odo

                val docs = v.optJSONObject("docs") ?: continue
                listOf("insuranceExpiry" to "Insurance", "pucExpiry" to "PUC", "rcExpiry" to "RC").forEach { (key, lbl) ->
                    val dStr = docs.optString(key, "")
                    if (dStr.isNotBlank()) {
                        val parsed = try { df.parse(dStr)?.time } catch (_: Exception) { null }
                        if (parsed != null) {
                            val daysLeft = ceil((parsed + 86399000L - nowMs) / 86400000.0).toInt()
                            if (daysLeft < 0) alerts.add("$name $lbl expired ${-daysLeft}d ago")
                            else if (daysLeft <= 30) alerts.add("$name $lbl expires in ${daysLeft}d")
                        }
                    }
                }
            }

            for (i in 0 until maint.length()) {
                val m = maint.getJSONObject(i)
                val vid = m.optLong("vehicleId")
                val info = odoByVeh[vid] ?: continue
                val interval = maxOf(100.0, m.optDouble("intervalKm", 1000.0))
                val lastDone = m.optDouble("lastDoneKm", 0.0)
                val remKm = (lastDone + interval) - info.second
                val soonWin = minOf(250.0, maxOf(80.0, interval * 0.15))
                if (remKm <= 0) alerts.add("${info.first}: ${m.optString("title")} OVERDUE (${(-remKm).toInt()} km)")
                else if (remKm <= soonWin) alerts.add("${info.first}: ${m.optString("title")} due in ${remKm.toInt()} km")
            }
        } catch (_: Exception) {
            return Result.success()
        }

        if (alerts.isNotEmpty()) {
            val pi = PendingIntent.getActivity(
                applicationContext, 301,
                Intent(applicationContext, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (alerts.size == 1) "Drifters Garage Reminder" else "Drifters: ${alerts.size} Garage Alerts"
            val notif = NotificationCompat.Builder(applicationContext, DriftersApp.CHANNEL_REMINDERS)
                .setSmallIcon(R.drawable.ic_notification_moto)
                .setContentTitle(title)
                .setContentText(alerts.first())
                .setStyle(NotificationCompat.BigTextStyle().bigText(alerts.joinToString("\n")))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            applicationContext.getSystemService(NotificationManager::class.java)?.notify(3010, notif)
        }
        return Result.success()
    }
}
