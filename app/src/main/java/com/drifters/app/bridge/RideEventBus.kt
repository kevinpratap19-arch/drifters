package com.drifters.app.bridge

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Thread-safe event bus & background fix buffer connecting DriftersRideService,
 * BroadcastReceivers, Widget, and MainActivity's WebView.
 *
 * GPS fixes recorded while the page isn't listening (screen off, app in background, activity or
 * whole process killed) are appended to [spoolFile] on disk, one JSON object per line. A file append
 * survives Android killing the app; memory doesn't. The page drains the spool when it comes back
 * (or when you Resume / Save the interrupted ride after a restart) and the file is then deleted.
 */
object RideEventBus {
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

    // Fixes arrive on the main thread; the page drains them from the JavaBridge thread -> one lock for both
    private val lock = Any()
    // Only used when the spool file can't be written (disk full, no file set)
    private val memoryFixes = ArrayList<JSONObject>()

    interface Listener {
        fun onFix(fixJson: String)
        fun onTelemetry(telemetryJson: String)
        fun onCrashImpact(accelG: Double)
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
        synchronized(lock) {
            if (!appendToSpool(fix.toString())) {
                memoryFixes.add(fix)
                if (memoryFixes.size > MAX_MEMORY_FIXES) {
                    memoryFixes.subList(0, memoryFixes.size - MAX_MEMORY_FIXES).clear()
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

    /** Everything buffered so far as a JSON array string (oldest first); the buffer is emptied. */
    fun drainBufferedFixesJson(): String {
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
        if (lines.isEmpty() && fromMemory.isEmpty()) return "[]"
        val arr = JSONArray()
        for (line in lines) {
            // a line cut short by a crash mid-write is skipped, the rest still loads
            try { arr.put(JSONObject(line)) } catch (_: Exception) {}
        }
        for (item in fromMemory) arr.put(item)
        return arr.toString()
    }

    fun clearBuffer() {
        synchronized(lock) {
            memoryFixes.clear()
            try { spoolFile?.delete() } catch (_: Exception) {}
        }
    }

    fun publishTelemetry(telemetry: JSONObject) {
        if (isWebViewForeground) {
            listener?.onTelemetry(telemetry.toString())
        }
    }

    fun publishCrashImpact(accelG: Double) {
        listener?.onCrashImpact(accelG)
    }

    fun publishAction(actionName: String, payload: String = "") {
        listener?.onNativeAction(actionName, payload)
    }
}
