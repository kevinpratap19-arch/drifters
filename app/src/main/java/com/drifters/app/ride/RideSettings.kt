package com.drifters.app.ride

import android.content.Context
import com.drifters.app.DriftersApp
import com.drifters.app.crash.SosContact
import org.json.JSONObject

/** Settings the ride service needs without the page. The page sends them; they're kept across restarts. */
data class RideSettings(
    val crashDetect: Boolean = true,
    val contacts: List<SosContact> = emptyList(),
    val vehicle: String = "",
    val tts: Boolean = false,
    val meter: RideMeter.Config = RideMeter.Config()
) {
    companion object {
        private const val KEY = "ride_settings_json"

        @Volatile
        private var cached: RideSettings? = null

        fun save(context: Context, json: String) {
            context.getSharedPreferences(DriftersApp.PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY, json).apply()
            cached = parse(json)
        }

        fun get(context: Context): RideSettings {
            cached?.let { return it }
            val raw = context.getSharedPreferences(DriftersApp.PREFS_NAME, Context.MODE_PRIVATE).getString(KEY, null)
            return parse(raw ?: "{}").also { cached = it }
        }

        fun parse(raw: String): RideSettings = try {
            val o = JSONObject(raw)
            RideSettings(
                crashDetect = o.optBoolean("crashDetect", true),
                contacts = SosContact.listFrom(o.optJSONArray("contacts")),
                vehicle = o.optString("vehicle", ""),
                tts = o.optBoolean("tts", false),
                meter = RideMeter.Config(
                    breakMs = o.optLong("breakSec", 180L).coerceIn(30L, 3600L) * 1000L,
                    resumeKmh = o.optDouble("resumeKmh", 10.0),
                    accGateM = o.optDouble("accGateM", 25.0),
                    imperial = o.optBoolean("imperial", false),
                    overspeed = o.optDouble("overspeed", 0.0),
                    fatigueMins = o.optInt("fatigueMins", 0)
                )
            )
        } catch (_: Exception) {
            RideSettings()
        }
    }
}
