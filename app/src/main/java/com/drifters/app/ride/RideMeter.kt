package com.drifters.app.ride

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Live ride figures for the time the page isn't listening (screen off, app in background, page closed).
 * Pure Kotlin, unit-tested without a phone.
 *
 * The page stays the source of truth: while it is on screen it calls [rebase] every few seconds, and when
 * it comes back it recalculates the ride from the recorded GPS points. This class only keeps the
 * notification moving and decides which alerts to speak in between.
 */
class RideMeter {
    enum class State { WAITING_FOR_MOVE, MOVING, STOPPED_PENDING, ON_BREAK }

    data class Config(
        val breakMs: Long = 180_000L,
        val resumeKmh: Double = 10.0,
        val accGateM: Double = 25.0,
        val imperial: Boolean = false,
        /** In display units (km/h or mph); 0 = off */
        val overspeed: Double = 0.0,
        val fatigueMins: Int = 0
    )

    data class Alert(val kind: String, val text: String)

    var config = Config()
    var state = State.WAITING_FOR_MOVE; private set
    var distanceM = 0.0; private set
    var movingMs = 0L; private set
    var stintMs = 0L; private set
    var speedKmh = 0.0; private set

    private var milestone = 0
    private var fatigueDone = false
    private var lastOverspeedTs = 0L
    private var last: Pos? = null
    private var pin: Pos? = null
    private var stopSince = 0L
    private var fastCount = 0
    private var gpsLostSaid = false
    private var lastFixArrivedMs = 0L

    private class Pos(val ts: Long, val lat: Double, val lon: Double)

    @Synchronized
    fun reset(nowMs: Long) {
        state = State.WAITING_FOR_MOVE
        distanceM = 0.0; movingMs = 0L; stintMs = 0L; speedKmh = 0.0
        milestone = 0; fatigueDone = false; lastOverspeedTs = 0L
        last = null; pin = null; stopSince = 0L; fastCount = 0
        gpsLostSaid = false; lastFixArrivedMs = nowMs
    }

    /** The page's own figures. Positions are kept, so counting continues without a gap. */
    @Synchronized
    fun rebase(stateName: String, distanceM: Double, movingMs: Long, stintMs: Long, milestone: Int, fatigueDone: Boolean) {
        val next = State.entries.firstOrNull { it.name == stateName } ?: return
        if (next != state) {
            pin = last
            stopSince = last?.ts ?: 0L
            fastCount = 0
        }
        state = next
        this.distanceM = distanceM
        this.movingMs = movingMs
        this.stintMs = stintMs
        this.milestone = max(milestone, 0)
        this.fatigueDone = fatigueDone
    }

    /** Break / Resume tapped while the page is away. Returns the event to record, or null while waiting to start. */
    @Synchronized
    fun toggleBreak(): String? = when (state) {
        State.WAITING_FOR_MOVE -> null
        State.ON_BREAK -> { state = State.MOVING; stintMs = 0L; fatigueDone = false; fastCount = 0; "MANUAL_RESUME" }
        else -> { state = State.ON_BREAK; pin = last; speedKmh = 0.0; fastCount = 0; "MANUAL_BREAK" }
    }

    @Synchronized
    fun onFix(ts: Long, lat: Double, lon: Double, speedMs: Double?, accM: Double, nowMs: Long): List<Alert> {
        val alerts = ArrayList<Alert>()
        if (accM > config.accGateM) return alerts
        lastFixArrivedMs = nowMs
        if (gpsLostSaid) {
            gpsLostSaid = false
            alerts.add(Alert("GPS_BACK", "GPS signal is back"))
        }
        val here = Pos(ts, lat, lon)
        val prev = last
        if (prev == null) {
            last = here
            if (pin == null) pin = here
            return alerts
        }
        val dt = ts - prev.ts
        if (dt <= 0L) return alerts
        val step = meters(prev, here)
        val implied = step / (dt / 1000.0) * 3.6
        if (implied > 240.0) return alerts // GPS jump
        val kmh = if (speedMs != null) max(0.0, speedMs * 3.6) else implied
        val moving = kmh >= 3.5 && !(speedMs == null && step < max(accM * 0.85, 5.0))
        val before = state

        when (state) {
            State.WAITING_FOR_MOVE -> {
                val from = pin ?: here.also { pin = it }
                val away = meters(from, here)
                if ((moving && kmh >= min(config.resumeKmh, 8.0) && away >= 10.0) || away >= max(22.0, accM * 1.4)) {
                    state = State.MOVING
                    distanceM += away
                }
            }
            State.MOVING ->
                if (moving || step >= 22.0) {
                    distanceM += step
                    // a tunnel: count the distance, but no more time than it takes at 20 km/h
                    val t = if (dt > 15_000L) min(dt, (step / (20.0 / 3.6) * 1000).toLong()) else dt
                    movingMs += t
                    stintMs += dt
                } else {
                    state = State.STOPPED_PENDING
                    stopSince = prev.ts
                    pin = prev
                    fastCount = 0
                    stintMs += dt
                }
            State.STOPPED_PENDING -> {
                val away = meters(pin ?: prev, here)
                fastCount = if (moving && kmh >= min(config.resumeKmh, 8.0)) fastCount + 1 else 0
                stintMs += dt
                if ((fastCount >= 2 && away >= 10.0) || away >= max(22.0, accM * 1.5)) {
                    state = State.MOVING
                    distanceM += away
                } else if (ts - stopSince >= config.breakMs) {
                    state = State.ON_BREAK
                    stintMs = 0L
                    fatigueDone = false
                    fastCount = 0
                    alerts.add(Alert("BREAK", "Break started"))
                }
            }
            State.ON_BREAK -> {
                val away = meters(pin ?: prev, here)
                fastCount = if (kmh >= config.resumeKmh && away > 50.0) fastCount + 1 else 0
                if (fastCount >= 3) {
                    state = State.MOVING
                    distanceM += away
                    stintMs = 0L
                    fastCount = 0
                    alerts.add(Alert("RESUME", "Ride resumed"))
                }
            }
        }
        last = here
        speedKmh = if (state == State.MOVING) kmh else 0.0
        if (state != State.MOVING && before == State.MOVING) return alerts
        if (state == State.MOVING) liveAlerts(ts, alerts)
        return alerts
    }

    private fun liveAlerts(ts: Long, out: MutableList<Alert>) {
        val shown = speedKmh * (if (config.imperial) MI else 1.0)
        if (config.overspeed > 0 && shown > config.overspeed && ts - lastOverspeedTs > 20_000L) {
            lastOverspeedTs = ts
            out.add(Alert("OVERSPEED", "Speed alert. ${shown.roundToInt()} ${if (config.imperial) "miles" else "kilometers"} per hour"))
        }
        val idx = floor(distanceM / 1000.0 * (if (config.imperial) MI else 1.0) / 10.0).toInt()
        if (idx > milestone) {
            milestone = idx
            out.add(Alert("MILESTONE", "${idx * 10} ${if (config.imperial) "miles" else "kilometers"} completed"))
        }
        if (config.fatigueMins > 0 && !fatigueDone && stintMs >= config.fatigueMins * 60_000L) {
            fatigueDone = true
            out.add(Alert("FATIGUE", "You have been riding for ${config.fatigueMins} minutes without a break. Consider a short stop"))
        }
    }

    /** Call every ~15 s: says once that GPS is gone for a minute during a ride. */
    @Synchronized
    fun checkGps(nowMs: Long): Alert? {
        if (gpsLostSaid || lastFixArrivedMs == 0L || state == State.ON_BREAK || state == State.WAITING_FOR_MOVE) return null
        if (nowMs - lastFixArrivedMs < 60_000L) return null
        gpsLostSaid = true
        speedKmh = 0.0
        return Alert("GPS_LOST", "GPS signal lost. Tracking continues when it returns")
    }

    val gpsLost: Boolean @Synchronized get() = gpsLostSaid

    @Synchronized
    fun distanceText(): String {
        val v = distanceM / 1000.0 * (if (config.imperial) MI else 1.0)
        return String.format(java.util.Locale.US, "%.2f %s", v, if (config.imperial) "mi" else "km")
    }

    @Synchronized
    fun speedText(): String = "${(speedKmh * (if (config.imperial) MI else 1.0)).roundToInt()} ${if (config.imperial) "mph" else "km/h"}"

    @Synchronized
    fun movingText(): String {
        val s = movingMs / 1000
        return if (s >= 3600) String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(java.util.Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    companion object {
        const val MI = 0.621371

        private fun meters(a: Pos, b: Pos): Double {
            val r = Math.PI / 180
            val h = sin((b.lat - a.lat) * r / 2).pow(2) + cos(a.lat * r) * cos(b.lat * r) * sin((b.lon - a.lon) * r / 2).pow(2)
            return 2 * 6_371_000.0 * asin(sqrt(min(1.0, h)))
        }
    }
}
