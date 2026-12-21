package com.drifters.app.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.drifters.app.DriftersApp
import com.drifters.app.MainActivity
import com.drifters.app.R
import com.drifters.app.bridge.RideEventBus
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Android 14/15/16 Foreground Location & Hardware Sensor Service:
 * - High-accuracy 1 Hz FusedLocationProvider GPS (survives screen-off & app switching)
 * - Calibrated Hardware Barometric Altimeter (TYPE_PRESSURE)
 * - Quaternion Sensor-Fused Lean Angle (TYPE_GAME_ROTATION_VECTOR / TYPE_ROTATION_VECTOR)
 * - Background Crash Impact Detector (>= 28 m/s²) that wakes MainActivity over lock screen
 * - Background Pothole / Road-Roughness Counter (11-27.5 m/s²)
 * - Hardware Proximity Sensor Auto-Pocket Lock trigger
 * - Persistent Lock-Screen Notification with interactive Break/Resume & Open controls
 */
class DriftersRideService : Service(), SensorEventListener {

    companion object {
        const val ACTION_START = "com.drifters.app.ACTION_START_RIDE"
        const val ACTION_STOP = "com.drifters.app.ACTION_STOP_RIDE"
        const val ACTION_UPDATE_NOTIF = "com.drifters.app.ACTION_UPDATE_NOTIF"
        const val ACTION_TOGGLE_BREAK = "com.drifters.app.ACTION_TOGGLE_BREAK"

        const val EXTRA_NOTIF_JSON = "extra_notif_json"
        const val NOTIF_ID = 4201
    }

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var sensorManager: SensorManager
    private var wakeLock: PowerManager.WakeLock? = null

    private var lastTitle = "Drifters • Live GPS Active"
    private var lastBody = "Waiting for movement..."
    private var lastState = "WAITING_FOR_MOVE"

    // Barometer calibration state
    private var lastPressureHpa: Float? = null
    private var baroCalibrationOffsetM: Double? = null

    // Hardware IMU state
    private val rotMatrix = FloatArray(9)
    private val orientAngles = FloatArray(3)
    private var liveLeanDeg: Double = 0.0
    private var maxLeanDeg: Double = 0.0
    private var potholeCount: Int = 0
    private var lastBumpMs: Long = 0L
    private var lastImpactMs: Long = 0L
    private var lastTelemetryPushMs: Long = 0L
    private var lastSpeedMs: Float = 0f

    private var proximitySensor: Sensor? = null

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (loc in result.locations) {
                emitLocationFix(loc)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTrackingAndShutdown()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_BREAK -> {
                RideEventBus.publishAction("TOGGLE_BREAK")
                return START_STICKY
            }
            ACTION_UPDATE_NOTIF -> {
                val raw = intent.getStringExtra(EXTRA_NOTIF_JSON)
                if (!raw.isNullOrBlank()) {
                    parseAndRefreshNotification(raw)
                }
                return START_STICKY
            }
            ACTION_START, null -> {
                if (!startForegroundSafe()) return START_NOT_STICKY
                // null intent = Android restarted us after killing the app: keep the spooled points
                beginTracking(freshRide = intent?.action == ACTION_START)
            }
        }
        return START_STICKY
    }

    /**
     * Returns false instead of crashing when Android refuses the foreground start: location permission
     * revoked, or a sticky restart after the process was killed (location FGS can't start from the
     * background without ACCESS_BACKGROUND_LOCATION). The page's crash-recovery checkpoint still has the ride.
     */
    private fun startForegroundSafe(): Boolean {
        val notif = buildRideNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (_: Exception) {
            RideEventBus.isRideRunning = false
            stopSelf()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun beginTracking(freshRide: Boolean) {
        if (RideEventBus.isRideRunning) return
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            stopSelf()
            return
        }

        RideEventBus.isRideRunning = true
        // The page drains the spool before it starts or resumes a ride, so clearing here only drops
        // leftovers. After an automatic restart the spool holds the interrupted ride: never clear it then.
        if (freshRide) RideEventBus.clearBuffer()
        potholeCount = 0
        maxLeanDeg = 0.0
        liveLeanDeg = 0.0
        baroCalibrationOffsetM = null

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Drifters::RideGpsWakeLock").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L) // Up to 12-hour touring day
        }

        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(800L)
            .setWaitForAccurateLocation(false)
            .build()
        fusedClient.requestLocationUpdates(req, locationCallback, Looper.getMainLooper())

        registerHardwareSensors()
    }

    private fun registerHardwareSensors() {
        sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        val rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        rotSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        proximitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    private fun emitLocationFix(loc: Location) {
        lastSpeedMs = if (loc.hasSpeed()) loc.speed else 0f

        // Calibrate hardware barometer against the first accurate GPS altitude (<= 18m)
        var baroAltM: Double? = null
        val pHpa = lastPressureHpa
        if (pHpa != null && pHpa > 300f) {
            val rawBaroM = 44330.0 * (1.0 - (pHpa / 1013.25).pow(0.190294957))
            if (baroCalibrationOffsetM == null && loc.hasAltitude() && loc.accuracy <= 18f) {
                baroCalibrationOffsetM = loc.altitude - rawBaroM
            }
            if (baroCalibrationOffsetM != null) {
                baroAltM = rawBaroM + baroCalibrationOffsetM!!
            }
        }

        val json = JSONObject().apply {
            put("ts", if (loc.time > 0) loc.time else System.currentTimeMillis())
            put("lat", loc.latitude)
            put("lon", loc.longitude)
            if (loc.hasAltitude()) put("alt", loc.altitude) else put("alt", JSONObject.NULL)
            if (baroAltM != null) put("baroAlt", baroAltM) else put("baroAlt", JSONObject.NULL)
            if (loc.hasSpeed()) put("dopplerSpeedMs", loc.speed.toDouble()) else put("dopplerSpeedMs", JSONObject.NULL)
            put("acc", if (loc.hasAccuracy()) loc.accuracy.toDouble() else 12.0)
        }
        RideEventBus.publishFix(json)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_PRESSURE -> {
                val p = event.values[0]
                lastPressureHpa = if (lastPressureHpa == null) p else (lastPressureHpa!! * 0.8f + p * 0.2f)
            }
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                SensorManager.getOrientation(rotMatrix, orientAngles)
                // Roll angle in degrees (clamped -65..65)
                val rollDeg = Math.toDegrees(orientAngles[2].toDouble()).coerceIn(-65.0, 65.0)
                liveLeanDeg = liveLeanDeg * 0.65 + rollDeg * 0.35
                if (abs(liveLeanDeg) > maxLeanDeg) maxLeanDeg = abs(liveLeanDeg)

                val now = System.currentTimeMillis()
                if (now - lastTelemetryPushMs >= 250L) {
                    lastTelemetryPushMs = now
                    RideEventBus.publishTelemetry(
                        JSONObject()
                            .put("leanDeg", liveLeanDeg)
                            .put("maxLeanDeg", maxLeanDeg)
                            .put("potholeCount", potholeCount)
                    )
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val mag = hypot(
                    hypot(event.values[0].toDouble(), event.values[1].toDouble()),
                    event.values[2].toDouble()
                )
                val now = System.currentTimeMillis()
                if (mag >= 28.0) {
                    // High-G impact detected even when phone is locked in pocket!
                    if (now - lastImpactMs > 30_000L) {
                        lastImpactMs = now
                        val gForce = mag / 9.81
                        wakeMainActivityForCrash(gForce)
                        RideEventBus.publishCrashImpact(gForce)
                    }
                } else if (mag >= 11.0 && lastSpeedMs > 2.0f) {
                    if (now - lastBumpMs > 1500L) {
                        lastBumpMs = now
                        potholeCount += 1
                    }
                }
            }
            Sensor.TYPE_PROXIMITY -> {
                val maxR = proximitySensor?.maximumRange ?: 5f
                val isNear = event.values[0] < minOf(maxR, 3f)
                if (isNear && RideEventBus.autoPocketProximityEnabled && RideEventBus.isWebViewForeground) {
                    RideEventBus.publishAction("AUTO_POCKET_LOCK")
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun wakeMainActivityForCrash(accelG: Double) {
        try {
            val launch = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra(MainActivity.EXTRA_CRASH_G, accelG)
            }
            startActivity(launch)
        } catch (_: Exception) {}
        // Android 10+ usually blocks starting an activity from the background WITHOUT throwing, so the
        // alert is always posted too (shows as a heads-up alarm; tapping it opens the SOS countdown).
        try {
            val pi = PendingIntent.getActivity(
                this, 991,
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_CRASH_G, accelG)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val sosNotif = NotificationCompat.Builder(this, DriftersApp.CHANNEL_SOS)
                .setSmallIcon(R.drawable.ic_notification_moto)
                .setContentTitle("Possible Crash Detected (${String.format(java.util.Locale.US, "%.1f", accelG)}G)")
                .setContentText("Tap immediately if you are OK to cancel Emergency SOS")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setFullScreenIntent(pi, true)
                .setAutoCancel(true)
                .build()
            getSystemService(NotificationManager::class.java)?.notify(9901, sosNotif)
        } catch (_: Exception) {}
    }

    private fun parseAndRefreshNotification(rawJson: String) {
        try {
            val o = JSONObject(rawJson)
            val veh = o.optString("vehicle", "Drifters")
            val state = o.optString("state", "MOVING")
            val spd = o.optString("speedText", "0 km/h")
            val dist = o.optString("distText", "0.00 km")
            val mov = o.optString("movingText", "00:00")
            lastState = state
            val stateLabel = when (state) {
                "ON_BREAK" -> "☕ On Break"
                "STOPPED_PENDING" -> "⏸ Idle"
                "WAITING_FOR_MOVE" -> "◎ Armed"
                else -> "▶ Riding"
            }
            lastTitle = "$veh • $stateLabel ($spd)"
            lastBody = "$dist  •  Moving $mov"
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildRideNotification())
        } catch (_: Exception) {}
    }

    private fun buildRideNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 100,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleBreakIntent = PendingIntent.getService(
            this, 101,
            Intent(this, DriftersRideService::class.java).apply { action = ACTION_TOGGLE_BREAK },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val breakBtnLabel = if (lastState == "ON_BREAK") "▶ Resume" else "☕ Break"

        return NotificationCompat.Builder(this, DriftersApp.CHANNEL_RIDE_LIVE)
            .setSmallIcon(R.drawable.ic_notification_moto)
            .setContentTitle(lastTitle)
            .setContentText(lastBody)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openIntent)
            .addAction(0, breakBtnLabel, toggleBreakIntent)
            .addAction(0, "Open Cockpit", openIntent)
            .build()
    }

    private fun stopTrackingAndShutdown() {
        RideEventBus.isRideRunning = false
        try { fusedClient.removeLocationUpdates(locationCallback) } catch (_: Exception) {}
        try { sensorManager.unregisterListener(this) } catch (_: Exception) {}
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopTrackingAndShutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
