package com.drifters.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.drifters.app.DriftersApp
import com.drifters.app.MainActivity
import com.drifters.app.R
import org.json.JSONObject

/**
 * AMOLED Dark Home-Screen Widget showing Lifetime Real KM, Selected Vehicle,
 * Fuel Range estimate, and a 1-tap ▶ RIDE launcher.
 */
class DriftersWidgetProvider : AppWidgetProvider() {

    companion object {
        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, DriftersWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) updateWidget(context, mgr, id)
        }

        private fun updateWidget(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val prefs = context.getSharedPreferences(DriftersApp.PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString("synced_state_json", null)
            var vehName = "My Motorcycle"
            var kmText = "0.0 km"
            var fuelText = "⛽ Tap to track"

            if (!raw.isNullOrBlank()) {
                try {
                    val o = JSONObject(raw)
                    vehName = o.optString("selectedVehicleName", vehName)
                    val km = o.optDouble("lifetimeKm", 0.0)
                    kmText = String.format(java.util.Locale.US, "%.1f km", km)
                    val rangeKm = o.optInt("fuelRangeKm", 0)
                    val litLeft = o.optDouble("fuelLitersLeft", 0.0)
                    if (rangeKm > 0) {
                        fuelText = "⛽ ~${String.format(java.util.Locale.US, "%.1f", litLeft)} L • ~${rangeKm} km range"
                    }
                } catch (_: Exception) {}
            }

            val openPi = PendingIntent.getActivity(
                context, 601,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val startRidePi = PendingIntent.getActivity(
                context, 602,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_WIDGET_START_RIDE, true)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val views = RemoteViews(context.packageName, R.layout.widget_drifters).apply {
                setTextViewText(R.id.widget_vehicle, vehName)
                setTextViewText(R.id.widget_km, kmText)
                setTextViewText(R.id.widget_fuel, fuelText)
                setOnClickPendingIntent(R.id.widget_root, openPi)
                setOnClickPendingIntent(R.id.widget_btn_start, startRidePi)
            }
            mgr.updateAppWidget(widgetId, views)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) updateWidget(context, appWidgetManager, id)
    }
}
