package com.drifters.app.bridge

import android.Manifest
import android.app.NotificationManager
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.telephony.SmsManager
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.drifters.app.BuildConfig
import com.drifters.app.DriftersApp
import com.drifters.app.MainActivity
import com.drifters.app.cache.OfflineTileCache
import com.drifters.app.crash.CrashAlarm
import com.drifters.app.crash.SosContact
import com.drifters.app.ride.RideSettings
import com.drifters.app.service.DriftersRideService
import com.drifters.app.update.PageUpdater
import com.drifters.app.widget.DriftersWidgetProvider
import com.drifters.app.worker.ReminderWorker
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Native Android JavaScript Interface (`window.DriftersNative`).
 * Connects Drifters-UpgradeC.html to Android Foreground GPS, Hardware Sensors,
 * Hands-Free Auto-SMS SOS, Bluetooth Paired Picker, Offline Map Cache, Widget,
 * WorkManager Push Reminders, Native TTS, Brightness/WakeLock, and FileProvider Share.
 */
class DriftersJsBridge(
    private val activity: MainActivity,
    private val tileCache: OfflineTileCache
) {

    @JavascriptInterface
    fun isNativeAndroid(): Boolean = true

    // ---- Self-updating page (see update/PageUpdateCore.kt) ----

    /** The page calls this once it has started properly; a new page is only kept after this. */
    @JavascriptInterface
    fun confirmPageHealthy() {
        activity.onPageHealthy()
    }

    /** {build, source: bundled|good|trial, bundledBuild, pendingBuild, apkVersionCode, lastCheckMs, lastResult, rejected} */
    @JavascriptInterface
    fun getPageInfo(): String = PageUpdater.get(activity).infoJson()

    /** Checks GitHub now; the result arrives as DriftersOnNativeAction('PAGE_UPDATE_STATUS', json). */
    @JavascriptInterface
    fun checkForPageUpdate() {
        activity.checkForPageUpdate(manual = true)
    }

    /** Restart the screen so a downloaded page takes over (the page only offers this when no ride is running). */
    @JavascriptInterface
    fun applyPageUpdateNow() {
        activity.runOnUiThread { activity.recreate() }
    }

    @JavascriptInterface
    fun getNativeCapabilities(): String {
        val sm = activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
        val hasLoc = ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasBgLoc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else hasLoc
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val hasSms = ContextCompat.checkSelfPermission(activity, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

        return JSONObject()
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("barometer", sm.getDefaultSensor(Sensor.TYPE_PRESSURE) != null)
            .put("rotationVector", sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null || sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null)
            .put("proximity", sm.getDefaultSensor(Sensor.TYPE_PROXIMITY) != null)
            .put("locationPermission", hasLoc)
            .put("backgroundLocation", hasBgLoc)
            .put("notificationsPermission", hasNotif)
            .put("smsPermission", hasSms)
            .put("fullScreenAlert", canCoverLockScreen())
            .put("batteryExempt", pm.isIgnoringBatteryOptimizations(activity.packageName))
            .toString()
    }

    // ---- Ride service without the page (screen off): settings, crash alarm, SOS ----

    /** {crashDetect, contacts:[{name,phone}], vehicle, tts, imperial, overspeed, fatigueMins, breakSec, resumeKmh, accGateM} */
    @JavascriptInterface
    fun syncRideSettings(json: String) {
        RideSettings.save(activity.applicationContext, json)
    }

    @JavascriptInterface
    fun isRideServiceRunning(): Boolean = RideEventBus.isRideRunning

    /** Full alarm (sound, countdown, lock screen) that never sends an SMS. */
    @JavascriptInterface
    fun testCrashAlarm() {
        activity.runOnUiThread { CrashAlarm.start(activity, 0.0, test = true) }
    }

    /** "SENDING" = accepted; the outcome arrives as DriftersOnNativeAction('SOS_RESULT', {status, names}). */
    @JavascriptInterface
    fun sendSosToAll(contactsJson: String, message: String): String {
        val contacts = try { SosContact.listFrom(JSONArray(contactsJson)) } catch (_: Exception) { emptyList() }
        if (contacts.isEmpty()) return "INVALID_PHONE"
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return "NEEDS_PERMISSION"
        activity.runOnUiThread { CrashAlarm.sendFromPage(activity, contacts, message) }
        return "SENDING"
    }

    private fun canCoverLockScreen(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            activity.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() != false

    @JavascriptInterface
    fun openFullScreenAlertSettings() {
        activity.runOnUiThread {
            val pkg = Uri.parse("package:${activity.packageName}")
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pkg))
                } else {
                    activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
                }
            } catch (_: Exception) {
                try { activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) } catch (_: Exception) {}
            }
        }
    }

    @JavascriptInterface
    fun startLocationService(configJson: String) {
        activity.runOnUiThread {
            if (!activity.hasLocationPermission()) {
                // Starting a "location" foreground service without the permission crashes the app on
                // Android 14+. Ask first; MainActivity starts the service as soon as it is granted.
                activity.startRideServiceWhenPermitted = true
                activity.requestRidePermissions()
                return@runOnUiThread
            }
            activity.startRideService()
        }
    }

    @JavascriptInterface
    fun stopLocationService() {
        activity.runOnUiThread {
            val i = Intent(activity, DriftersRideService::class.java).apply {
                action = DriftersRideService.ACTION_STOP
            }
            activity.startService(i)
        }
    }

    @JavascriptInterface
    fun updateRideNotification(stateJson: String) {
        // Only while the page is on screen: in the background its figures are old and the service has newer ones
        if (!RideEventBus.isRideRunning || !RideEventBus.isWebViewForeground) return
        val i = Intent(activity, DriftersRideService::class.java).apply {
            action = DriftersRideService.ACTION_UPDATE_NOTIF
            putExtra(DriftersRideService.EXTRA_NOTIF_JSON, stateJson)
        }
        try { activity.startService(i) } catch (_: Exception) {}
    }

    @JavascriptInterface
    fun flushPendingFixes(): String = RideEventBus.drainBufferedFixesJson()

    @JavascriptInterface
    fun sendSosSms(phone: String, message: String): String {
        val cleanPhone = phone.replace(Regex("[^\\d+]"), "")
        if (cleanPhone.isEmpty()) return "INVALID_PHONE"
        val hasSms = ContextCompat.checkSelfPermission(activity, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        if (!hasSms) return "NEEDS_PERMISSION"

        return try {
            val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                activity.getSystemService(SmsManager::class.java) ?: return "FALLBACK_COMPOSER"
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            val parts = smsManager.divideMessage(message)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(cleanPhone, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(cleanPhone, null, message, null, null)
            }
            "SENT"
        } catch (_: Exception) {
            "FALLBACK_COMPOSER"
        }
    }

    @JavascriptInterface
    fun requestSosPermissions() {
        activity.runOnUiThread { activity.requestSmsPermission() }
    }

    @JavascriptInterface
    fun requestAllRidePermissions() {
        activity.runOnUiThread { activity.requestRidePermissions() }
    }

    @SuppressLint("BatteryLife")
    @JavascriptInterface
    fun openBatteryOptimizationSettings() {
        activity.runOnUiThread {
            try {
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${activity.packageName}")
                }
                activity.startActivity(i)
            } catch (_: Exception) {
                try {
                    val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:${activity.packageName}")
                    }
                    activity.startActivity(fallback)
                } catch (_: Exception) {}
            }
        }
    }

    @JavascriptInterface
    fun setPocketBrightness(dim: Boolean) {
        activity.runOnUiThread { activity.setPocketWindowBrightness(dim) }
    }

    @JavascriptInterface
    fun setKeepScreenOn(on: Boolean) {
        activity.runOnUiThread { activity.setWindowKeepScreenOn(on) }
    }

    @JavascriptInterface
    fun setAutoPocketProximity(enabled: Boolean) {
        RideEventBus.autoPocketProximityEnabled = enabled
    }

    @JavascriptInterface
    fun syncRemindersAndWidget(payloadJson: String) {
        val prefs = activity.getSharedPreferences(DriftersApp.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("synced_state_json", payloadJson).apply()
        DriftersWidgetProvider.refreshAll(activity)
        ReminderWorker.scheduleDaily(activity)
    }

    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun getPairedBluetoothDevices(): String {
        val arr = JSONArray()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                return "[]"
            }
        }
        return try {
            val btMgr = activity.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val bonded = btMgr?.adapter?.bondedDevices ?: emptySet()
            for (d in bonded) {
                val name = d.name?.trim() ?: continue
                if (name.isNotEmpty()) {
                    arr.put(JSONObject().put("name", name).put("address", d.address ?: ""))
                }
            }
            arr.toString()
        } catch (_: Exception) {
            "[]"
        }
    }

    @JavascriptInterface
    fun shareFileBase64(filename: String, mime: String, base64Data: String, title: String) {
        activity.runOnUiThread {
            try {
                val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val dir = File(activity.cacheDir, "exports").apply { mkdirs() }
                val outFile = File(dir, safeName)
                outFile.writeBytes(Base64.decode(base64Data, Base64.DEFAULT))
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", outFile)
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(Intent.createChooser(shareIntent, title.ifBlank { "Share via Drifters" }))
            } catch (_: Exception) {}
        }
    }

    @JavascriptInterface
    fun getOfflineMapCacheInfo(): String = tileCache.getStatsJson()

    @JavascriptInterface
    fun clearOfflineMapCache(): Boolean = tileCache.clearAll()

    @JavascriptInterface
    fun speakNativeTts(text: String) {
        activity.runOnUiThread { activity.speakTts(text) }
    }

    @JavascriptInterface
    fun vibratePattern(patternCsv: String) {
        try {
            val timings = patternCsv.split(",").mapNotNull { it.trim().toLongOrNull() }.toLongArray()
            if (timings.isEmpty()) return
            val vib: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = activity.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                activity.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (timings.size == 1) {
                vib.vibrate(VibrationEffect.createOneShot(timings[0].coerceAtLeast(10L), VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                vib.vibrate(VibrationEffect.createWaveform(timings, -1))
            }
        } catch (_: Exception) {}
    }
}
