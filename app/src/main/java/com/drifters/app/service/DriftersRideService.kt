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
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.drifters.app.DriftersApp
import com.drifters.app.MainActivity
import com.drifters.app.R
import com.drifters.app.bridge.RideEventBus
import com.drifters.app.crash.CrashAlarm
import com.drifters.app.crash.CrashGuard
import com.drifters.app.ride.RideMeter
import com.drifters.app.ride.RideSettings
import com.drifters.app.ride.RideVoice
import com.drifters.app.ride.RideWatchdog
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
 * - Crash detection that works with the screen off (crash/CrashGuard decides, crash/CrashAlarm acts)
 * - Live notification and spoken alerts while the page isn't listening (ride/RideMeter)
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
        private const val KEY_METER = "ride_meter_json"
        private const val TICK_MS = 15_000L
    }

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var sensorManager: SensorManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var gpsThread: HandlerThread? = null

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
    private var lastTelemetryPushMs: Long = 0L
    private var lastSpeedMs: Float = 0f

    private var proximitySensor: Sensor? = null
    private var usingRawAccelerometer = false

    // Live figures and crash detection that don't depend on the page
    private val meter = RideMeter()
    private val crashGuard = CrashGuard()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tickHandler: Handler? = null
    private var voice: RideVoice? = null
    private var vehicleName = "Drifters"
    private var lastNotifMs = 0L
    private var restartedByAndroid = false
    private var beganMs = 0L
    @Volatile private var lastFixTs = 0L
    @Volatile private var lastFixElapsed = 0L

    // Runs every 15 s on the GPS thread
    private val tick = object : Runnable {
        override fun run() {
            if (!RideEventBus.isRideRunning) return
            holdWakeLock()
            val now = SystemClock.elapsedRealtime()
            applySettings()
            meter.checkGps(now)?.let { announce(listOf(it)) }
            if (!RideEventBus.isWebViewForeground) refreshFromMeter()
            saveMeter()
            // Restarted in the background, but Android doesn't hand out locations: tracking is really off
            if (restartedByAndroid && lastFixElapsed == 0L && now - beganMs > 90_000L) {
                restartedByAndroid = false
                RideWatchdog.notifyStopped(this@DriftersRideService)
            }
            tickHandler?.postDelayed(this, TICK_MS)
        }
    }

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
                RideWatchdog.rideEnded(this) // ended on purpose, so no "tracking stopped" warning
                stopTrackingAndShutdown()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_BREAK -> {
                if (!RideEventBus.isRideRunning) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (RideEventBus.isWebViewForeground) {
                    RideEventBus.publishAction("TOGGLE_BREAK")
                } else {
                    // Page is away: record the tap next to the GPS points; the page applies it when it returns
                    meter.toggleBreak()?.let { ev ->
                        val ts = if (lastFixTs > 0L) lastFixTs + (SystemClock.elapsedRealtime() - lastFixElapsed) else System.currentTimeMillis()
                        RideEventBus.spoolEvent(ev, ts)
                        announce(listOf(RideMeter.Alert(ev, if (ev == "MANUAL_BREAK") "Break started" else "Ride resumed")))
                    }
                    refreshFromMeter()
                }
                return START_STICKY
            }
            ACTION_UPDATE_NOTIF -> {
                if (!RideEventBus.isRideRunning) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val raw = intent.getStringExtra(EXTRA_NOTIF_JSON)
                if (!raw.isNullOrBlank()) {
                    parseAndRefreshNotification(raw)
                }
                return START_STICKY
            }
            ACTION_START, null -> {
                if (!startForegroundSafe()) {
                    // Android refuses to restart GPS from the background: tell the rider instead of staying silent
                    if (intent == null && RideWatchdog.isRideMarked(this)) RideWatchdog.notifyStopped(this)
                    return START_NOT_STICKY
                }
                // null intent = Android restarted us after killing the app: keep the spooled points
                if (intent != null) restartedByAndroid = false // the app is on screen again
                beginTracking(freshRide = intent != null)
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
        if (!hasFine) {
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

        crashGuard.reset()
        lastFixTs = 0L
        lastFixElapsed = 0L
        beganMs = SystemClock.elapsedRealtime()
        restartedByAndroid = !freshRide
        meter.reset(beganMs)
        if (!freshRide) restoreMeter()
        applySettings()
        RideWatchdog.rideStarted(this)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Drifters::RideGpsWakeLock").apply {
            setReferenceCounted(false)
        }
        holdWakeLock()

        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(800L)
            .setWaitForAccurateLocation(false)
            .build()
        gpsThread?.quitSafely()
        val ht = HandlerThread("DriftersGpsLoop").apply { start() }
        gpsThread = ht
        fusedClient.requestLocationUpdates(req, locationCallback, ht.looper)
        tickHandler = Handler(ht.looper).also { it.postDelayed(tick, TICK_MS) }

        registerHardwareSensors()
    }

    /** Renewed every 15 s while riding, so it lasts as long as the ride and never outlives it by much. */
    private fun holdWakeLock() {
        try { wakeLock?.acquire(10 * 60 * 1000L) } catch (_: Exception) {}
    }

    private fun applySettings() {
        val s = RideSettings.get(this)
        meter.config = s.meter
        if (s.vehicle.isNotBlank()) vehicleName = s.vehicle
    }

    /** Spoken only while the page is away; on screen the page speaks for itself. */
    private fun announce(alerts: List<RideMeter.Alert>) {
        if (alerts.isEmpty() || RideEventBus.isWebViewForeground) return
        if (!RideSettings.get(this).tts) return
        mainHandler.post {
            if (!RideEventBus.isRideRunning) return@post
            val v = voice ?: RideVoice(this).also { voice = it }
            for (a in alerts) v.say(a.text)
        }
    }

    private fun refreshFromMeter() {
        lastNotifMs = SystemClock.elapsedRealtime()
        if (meter.gpsLost) {
            lastState = meter.state.name
            lastTitle = "$vehicleName • No GPS signal"
        } else {
            setNotificationTexts(vehicleName, meter.state.name, meter.speedText())
        }
        lastBody = "${meter.distanceText()}  •  Moving ${meter.movingText()}"
        try { getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildRideNotification()) } catch (_: Exception) {}
    }

    private fun saveMeter() {
        val o = JSONObject().put("state", meter.state.name).put("distanceM", meter.distanceM)
            .put("movingMs", meter.movingMs).put("stintMs", meter.stintMs)
        getSharedPreferences(DriftersApp.PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_METER, o.toString()).apply()
    }

    /** After Android restarted the service by itself: go on from the last saved figures. */
    private fun restoreMeter() {
        try {
            val raw = getSharedPreferences(DriftersApp.PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_METER, null) ?: return
            val o = JSONObject(raw)
            val dist = o.optDouble("distanceM", 0.0)
            val unit = if (RideSettings.get(this).meter.imperial) 1609.344 else 1000.0
            meter.rebase(o.optString("state"), dist, o.optLong("movingMs"), o.optLong("stintMs"), (dist / unit / 10.0).toInt(), false)
        } catch (_: Exception) {}
    }

    private fun onCrashConfirmed(g: Double) {
        mainHandler.post { CrashAlarm.start(this, g, test = false) }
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
        val linear = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        usingRawAccelerometer = linear == null
        (linear ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        proximitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    private fun emitLocationFix(loc: Location) {
        lastSpeedMs = if (loc.hasSpeed()) loc.speed else 0f
        val nowElapsed = SystemClock.elapsedRealtime()
        val ts = if (loc.time > 0) loc.time else System.currentTimeMillis()
        val acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else 12.0
        lastFixTs = ts
        lastFixElapsed = nowElapsed
        CrashAlarm.lastLocation = loc
        if (loc.hasSpeed() && RideSettings.get(this).crashDetect) {
            crashGuard.onSpeed(nowElapsed, loc.speed * 3.6)?.let { onCrashConfirmed(it) }
        }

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
            put("ts", ts)
            put("lat", loc.latitude)
            put("lon", loc.longitude)
            if (loc.hasAltitude()) put("alt", loc.altitude) else put("alt", JSONObject.NULL)
            if (baroAltM != null) put("baroAlt", baroAltM) else put("baroAlt", JSONObject.NULL)
            if (loc.hasSpeed()) put("dopplerSpeedMs", loc.speed.toDouble()) else put("dopplerSpeedMs", JSONObject.NULL)
            put("acc", acc)
        }
        RideEventBus.publishFix(json)

        announce(meter.onFix(ts, loc.latitude, loc.longitude, if (loc.hasSpeed()) loc.speed.toDouble() else null, acc, nowElapsed))
        if (!RideEventBus.isWebViewForeground && nowElapsed - lastNotifMs >= 3_000L) refreshFromMeter()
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
            Sensor.TYPE_LINEAR_ACCELERATION, Sensor.TYPE_ACCELEROMETER -> {
                var mag = hypot(
                    hypot(event.values[0].toDouble(), event.values[1].toDouble()),
                    event.values[2].toDouble()
                )
                if (usingRawAccelerometer) mag = abs(mag - 9.81) // this sensor includes gravity
                if (RideSettings.get(this).crashDetect) {
                    crashGuard.onAccel(SystemClock.elapsedRealtime(), mag)?.let { onCrashConfirmed(it) }
                }
                val now = System.currentTimeMillis()
                if (mag >= 11.0 && mag < CrashGuard.IMPACT_MS2 && lastSpeedMs > 2.0f && now - lastBumpMs > 1500L) {
                    lastBumpMs = now
                    potholeCount += 1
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

    private fun parseAndRefreshNotification(rawJson: String) {
        try {
            val o = JSONObject(rawJson)
            vehicleName = o.optString("vehicle", "Drifters")
            val state = o.optString("state", "MOVING")
            val dist = o.optString("distText", "0.00 km")
            val mov = o.optString("movingText", "00:00")
            setNotificationTexts(vehicleName, state, o.optString("speedText", "0 km/h"))
            lastBody = "$dist  •  Moving $mov"
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(NOTIF_ID, buildRideNotification())
            if (o.has("distanceM")) {
                meter.rebase(state, o.optDouble("distanceM", 0.0), o.optLong("movingMs"), o.optLong("stintMs"), o.optInt("milestone"), o.optBoolean("fatigueDone"))
            }
        } catch (_: Exception) {}
    }

    private fun setNotificationTexts(vehicle: String, state: String, speed: String) {
        lastState = state
        val stateLabel = when (state) {
            "ON_BREAK" -> "☕ On Break"
            "STOPPED_PENDING" -> "⏸ Idle"
            "WAITING_FOR_MOVE" -> "◎ Armed"
            else -> "▶ Riding"
        }
        lastTitle = "$vehicle • $stateLabel ($speed)"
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
        tickHandler?.removeCallbacks(tick)
        tickHandler = null
        voice?.shutdown()
        voice = null
        try { fusedClient.removeLocationUpdates(locationCallback) } catch (_: Exception) {}
        try { gpsThread?.quitSafely() } catch (_: Exception) {}
        gpsThread = null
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
