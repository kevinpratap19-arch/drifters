package com.drifters.app.receiver

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.drifters.app.DriftersApp
import com.drifters.app.MainActivity
import com.drifters.app.R
import com.drifters.app.bridge.RideEventBus
import org.json.JSONArray
import org.json.JSONObject

/**
 * Listens for Bluetooth device connections (helmet intercom, bike TFT console, car audio).
 * When a paired device matches a Garage vehicle's `btDevice`, posts a 1-tap Start Ride prompt
 * that selects that exact vehicle and starts live GPS recording cleanly under Android 14/15/16 rules.
 */
class BluetoothRideReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        if (RideEventBus.isRideRunning) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btOk = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            if (!btOk) return
        }

        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val devName = device?.name?.trim() ?: return
        if (devName.isEmpty()) return

        val prefs = context.getSharedPreferences(DriftersApp.PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString("synced_state_json", null) ?: return

        try {
            val vehicles = JSONObject(raw).optJSONArray("vehicles") ?: JSONArray()
            for (i in 0 until vehicles.length()) {
                val v = vehicles.getJSONObject(i)
                val targetBt = v.optString("btDevice", "").trim()
                if (targetBt.isNotEmpty() && devName.contains(targetBt, ignoreCase = true)) {
                    val vid = v.optLong("id")
                    val vName = v.optString("name", "Vehicle")
                    postStartPromptNotification(context, vid, vName, devName)
                    break
                }
            }
        } catch (_: Exception) {}
    }

    private fun postStartPromptNotification(context: Context, vehicleId: Long, vehicleName: String, btName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val nOk = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (!nOk) return
        }
        val startIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_BT_VEHICLE_ID, vehicleId)
        }
        val pi = PendingIntent.getActivity(
            context, 405, startIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, DriftersApp.CHANNEL_BT_TRIGGER)
            .setSmallIcon(R.drawable.ic_notification_moto)
            .setContentTitle("Connected to $btName")
            .setContentText("Tap to start tracking with $vehicleName")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .addAction(0, "▶ Start Ride", pi)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java)?.notify(4050, notif)
    }
}
