package com.drifters.app.bridge

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Thread-safe event bus & background fix buffer connecting DriftersRideService,
 * BroadcastReceivers, Widget, and MainActivity's WebView.
 *
 * GPS fixes recorded while the page isn't listening (screen off, app in background, activity or
 * whole process killed) are appended off the main thread via [spoolExecutor] to [spoolFile] on disk,
 * one JSON object per line. A file append survives Android killing the app; memory doesn't.
 */
object RideEventBus {
    /** True only while the screen is open AND the page has finished starting: it can take live points. */
    @Volatile
    var isWebViewForeground: Boolean = false

    @Volatile
    var isRideRunning: Boolean = false

    @Volatile
    var autoPocketProximityEnabled: Boolean = false

    /** Set once in DriftersApp.onCreate (filesDir/pending_fixes.jsonl), before any service or activity runs. */
    @Volatile
    var spoolFile: File? = null

    // ~50 MB is ~90 hours of 1 Hz fixes; past that, stop growing the file (memory fallback still applies)
    private const val MAX_SPOOL_BYTES = 50L * 1024L * 1024L
    private const val MAX_MEMORY_FIXES = 18000

    // Single background thread serializes all disk spool appends, drains, and clears off the UI thread
    private val spoolExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DriftersSpoolIO").apply { isDaemon = true }
    }
    private val lock = Any()
    private val memoryFixes = ArrayList<JSONObject>()

    interface Listener {
        fun onFix(fixJson: String)
        fun onTelemetry(telemetryJson: String)
        fun onNativeAction(actionName: String, payload: String)
    }

    @Volatile
    var listener: Listener? = null

    fun publishFix(fix: JSONObject) {
        val l = listener
        if (isWebViewForeground && l != null) {
            l.onFix(fix.toString())
            return
        }
        spool(fix)
    }

    /** Break / Resume tapped on the notification while the page is away; stored in line with the GPS points. */
    fun spoolEvent(type: String, ts: Long) {
        spool(JSONObject().put("event", type).put("ts", ts).put("tag", "Break"))
    }

    private fun spool(entry: JSONObject) {
        val line = entry.toString()
        spoolExecutor.execute {
            synchronized(lock) {
                if (!appendToSpool(line)) {
                    memoryFixes.add(entry)
                    if (memoryFixes.size > MAX_MEMORY_FIXES) {
                        memoryFixes.subList(0, memoryFixes.size - MAX_MEMORY_FIXES).clear()
                    }
                }
            }
        }
    }

    private fun appendToSpool(line: String): Boolean {
        val f = spoolFile ?: return false
        return try {
            if (f.exists() && f.length() > MAX_SPOOL_BYTES) return false
            f.appendText(line + "\n")
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Everything buffered so far as a JSON array string (oldest first); flushes pending background writes first. */
    fun drainBufferedFixesJson(): String {
        return try {
            spoolExecutor.submit<String> {
                val lines = ArrayList<String>()
                val fromMemory = synchronized(lock) {
                    val f = spoolFile
                    if (f != null && f.exists()) {
                        try {
                            f.forEachLine { if (it.isNotBlank()) lines.add(it) }
                        } catch (_: Exception) {}
                        try { f.delete() } catch (_: Exception) {}
                    }
                    val copy = ArrayList(memoryFixes)
                    memoryFixes.clear()
                    copy
                }
                if (lines.isEmpty() && fromMemory.isEmpty()) return@submit "[]"
                val arr = JSONArray()
                for (line in lines) {
                    try { arr.put(JSONObject(line)) } catch (_: Exception) {}
                }
                for (item in fromMemory) arr.put(item)
                arr.toString()
            }.get()
        } catch (_: Exception) {
            "[]"
        }
    }

    fun clearBuffer() {
        spoolExecutor.execute {
            synchronized(lock) {
                memoryFixes.clear()
                try { spoolFile?.delete() } catch (_: Exception) {}
            }
        }
    }

    fun publishTelemetry(telemetry: JSONObject) {
        if (isWebViewForeground) {
            listener?.onTelemetry(telemetry.toString())
        }
    }

    fun publishAction(actionName: String, payload: String = "") {
        listener?.onNativeAction(actionName, payload)
    }
}
