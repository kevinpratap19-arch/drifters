package com.drifters.app.crash

/**
 * Crash judge (pure Kotlin, unit-tested without a phone). Same rules as createCrashGuard() in the page.
 *
 * One hard knock is not a crash: phones get dropped and roads have potholes. An alarm needs ALL of:
 *   1. an impact of >= 28 m/s2 while riding (>= 20 km/h in the 10 s before it),
 *   2. a sudden stop: under 8 km/h within 8 s of the impact,
 *   3. no movement of the phone for 8 s afterwards.
 * Riding on, or moving about for 2 minutes, cancels it.
 *
 * Times are SystemClock.elapsedRealtime() so a clock change can't confuse it. Thread-safe: speeds come
 * from the GPS thread, impacts from the sensor thread.
 */
class CrashGuard {
    private class Speed(val ts: Long, val kmh: Double)
    private class Hit(val t0: Long, var g: Double, var stopTs: Long?, var lastMove: Long)

    private val speeds = ArrayDeque<Speed>()
    private var hit: Hit? = null

    val watching: Boolean @Synchronized get() = hit != null

    @Synchronized
    fun reset() {
        speeds.clear()
        hit = null
    }

    /** Returns the impact in G when a crash is confirmed, else null. */
    @Synchronized
    fun onSpeed(ts: Long, kmh: Double): Double? {
        if (kmh.isNaN() || kmh.isInfinite()) return null
        speeds.addLast(Speed(ts, kmh))
        while (speeds.isNotEmpty() && ts - speeds.first().ts > 180_000L) speeds.removeFirst()
        val h = hit
        if (h != null && ts > h.t0) {
            if (kmh < STOP_KMH && h.stopTs == null && ts - h.t0 <= STOP_WITHIN_MS) h.stopTs = ts
            if (h.stopTs != null && kmh >= 15.0) {
                hit = null
                return null
            }
        }
        return verdict(ts)
    }

    @Synchronized
    fun onAccel(ts: Long, magnitude: Double): Double? {
        val h = hit
        if (magnitude >= IMPACT_MS2) {
            if (h == null) {
                val recent = speeds.filter { ts - it.ts <= 10_000L && it.ts <= ts }
                val last = speeds.lastOrNull()
                val before = if (recent.isNotEmpty()) recent.maxOf { it.kmh }
                else if (last != null && ts - last.ts <= 60_000L) last.kmh else 0.0
                if (before >= RIDING_KMH) hit = Hit(ts, magnitude / G, null, ts)
            } else {
                h.lastMove = ts
                h.g = maxOf(h.g, magnitude / G)
            }
        } else if (h != null && magnitude > MOVING_MS2) {
            h.lastMove = ts
        }
        return verdict(ts)
    }

    private fun verdict(ts: Long): Double? {
        val h = hit ?: return null
        val since = ts - h.t0
        val gpsSince = speeds.any { it.ts > h.t0 }
        if (h.stopTs == null && ((since > STOP_WITHIN_MS && gpsSince) || since > GIVE_UP_MS)) {
            hit = null
            return null
        }
        val stopped = h.stopTs != null || (!gpsSince && since > 20_000L) // GPS lost after the impact
        if (stopped && since >= 10_000L && ts - h.lastMove >= STILL_MS) {
            hit = null
            return h.g
        }
        if (since > GIVE_UP_MS) hit = null
        return null
    }

    companion object {
        const val G = 9.81
        const val IMPACT_MS2 = 28.0
        const val RIDING_KMH = 20.0
        const val STOP_KMH = 8.0
        const val STOP_WITHIN_MS = 8_000L
        const val MOVING_MS2 = 3.0
        const val STILL_MS = 8_000L
        const val GIVE_UP_MS = 120_000L
    }
}
