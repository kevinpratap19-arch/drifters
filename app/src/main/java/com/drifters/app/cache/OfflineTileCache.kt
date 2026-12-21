package com.drifters.app.cache

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Transparent on-device disk cache for OpenFreeMap vector tiles, styles, glyphs, sprites,
 * and MapLibre JS/CSS assets so previously ridden corridors render full maps offline.
 */
class OfflineTileCache(context: Context) {

    private val cacheDir = File(context.filesDir, "map_tile_cache").apply { mkdirs() }
    private val maxCacheBytes = 150L * 1024L * 1024L // 150 MB cap

    fun shouldCacheUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("https://tiles.openfreemap.org/") ||
            lower.startsWith("https://unpkg.com/maplibre-gl@")
    }

    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (request.method != "GET") return null
        val urlStr = request.url.toString()
        if (!shouldCacheUrl(urlStr)) return null

        val key = sha256(urlStr)
        val dataFile = File(cacheDir, "$key.bin")
        val mimeFile = File(cacheDir, "$key.mime")

        // Try fresh network fetch with short timeout; fall back instantly to disk cache when offline
        val networkRes = fetchAndStore(urlStr, dataFile, mimeFile)
        if (networkRes != null) return networkRes

        if (dataFile.exists() && dataFile.length() > 0) {
            val mime = if (mimeFile.exists()) mimeFile.readText().trim() else guessMime(urlStr)
            dataFile.setLastModified(System.currentTimeMillis())
            return buildCorsResponse(mime, dataFile.readBytes())
        }
        return null
    }

    private fun fetchAndStore(urlStr: String, dataFile: File, mimeFile: File): WebResourceResponse? {
        var conn: HttpURLConnection? = null
        return try {
            // Serve static immutable tiles/glyphs/scripts directly from cache if < 30 days old!
            if (dataFile.exists() && dataFile.length() > 0 && isImmutableAsset(urlStr)) {
                val ageMs = System.currentTimeMillis() - dataFile.lastModified()
                if (ageMs < 30L * 86400L * 1000L) {
                    val mime = if (mimeFile.exists()) mimeFile.readText().trim() else guessMime(urlStr)
                    return buildCorsResponse(mime, dataFile.readBytes())
                }
            }

            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500
                readTimeout = 6000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "DriftersAndroid/2.0")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null

            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return null

            val rawMime = (conn.contentType ?: guessMime(urlStr)).substringBefore(";").trim()
            dataFile.writeBytes(bytes)
            mimeFile.writeText(rawMime)
            trimIfOversized()
            buildCorsResponse(rawMime, bytes)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun isImmutableAsset(url: String): Boolean {
        val l = url.lowercase()
        return l.endsWith(".pbf") || l.endsWith(".mvt") || l.endsWith(".png") ||
            l.contains("/fonts/") || l.contains("unpkg.com/maplibre-gl@")
    }

    private fun guessMime(url: String): String {
        val l = url.lowercase()
        return when {
            l.endsWith(".js") -> "application/javascript"
            l.endsWith(".css") -> "text/css"
            l.endsWith(".json") || l.contains("/styles/") -> "application/json"
            l.endsWith(".png") -> "image/png"
            l.endsWith(".pbf") || l.endsWith(".mvt") -> "application/x-protobuf"
            else -> "application/octet-stream"
        }
    }

    private fun buildCorsResponse(mime: String, bytes: ByteArray): WebResourceResponse {
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "public, max-age=2592000"
        )
        return WebResourceResponse(mime, "UTF-8", 200, "OK", headers, ByteArrayInputStream(bytes))
    }

    private fun trimIfOversized() {
        val files = cacheDir.listFiles { f -> f.name.endsWith(".bin") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxCacheBytes) return
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= maxCacheBytes * 8 / 10) break
            total -= f.length()
            val mime = File(cacheDir, f.name.removeSuffix(".bin") + ".mime")
            f.delete()
            mime.delete()
        }
    }

    fun getStatsJson(): String {
        val files = cacheDir.listFiles { f -> f.name.endsWith(".bin") } ?: emptyArray()
        val bytes = files.sumOf { it.length() }
        val mb = String.format(java.util.Locale.US, "%.1f", bytes / (1024.0 * 1024.0))
        return JSONObject()
            .put("sizeMb", mb)
            .put("tileCount", files.size)
            .toString()
    }

    fun clearAll(): Boolean {
        return try {
            cacheDir.listFiles()?.forEach { it.delete() }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }
}
