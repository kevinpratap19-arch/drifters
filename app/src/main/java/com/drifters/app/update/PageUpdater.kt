package com.drifters.app.update

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Android side of the self-updating page (see PageUpdateCore for the rules).
 *
 * Where updates come from: the PUBLIC repository below. Change UPDATE_REPO_RAW if you rename the
 * GitHub account or the repository. The "live" branch holds only pages that passed every test and were
 * signed by the publish workflow. The page there is public; your rides never leave the phone.
 */
object PageUpdater {
    const val UPDATE_REPO_RAW = "https://raw.githubusercontent.com/kevinpratap19-arch/drifters-web/live/"

    /** Public half of your page-signing key (drifters-page-signing-key.json holds the private half). */
    private const val PUBLIC_KEY_SPKI =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE1ArkH7HJlW4G7jDTiIT2/coFc7xsVSGLcjGxNEh28uDGlhLlrGJYatDxPkgx0nGft7pfR0ZIkiufL47lhJVEsw=="

    @Volatile
    private var core: PageUpdateCore? = null

    fun get(context: Context): PageUpdateCore {
        core?.let { return it }
        synchronized(this) {
            core?.let { return it }
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("page_update", Context.MODE_PRIVATE)
            val store = object : PageUpdateCore.KeyValueStore {
                override fun getLong(key: String, def: Long) = prefs.getLong(key, def)
                override fun putLong(key: String, value: Long) { prefs.edit().putLong(key, value).commit() }
                override fun getString(key: String, def: String) = prefs.getString(key, def) ?: def
                override fun putString(key: String, value: String) { prefs.edit().putString(key, value).commit() }
            }
            val c = PageUpdateCore(
                baseDir = File(app.filesDir, "web"),
                store = store,
                publicKeySpkiBase64 = PUBLIC_KEY_SPKI,
                updateJsonUrl = UPDATE_REPO_RAW + "update.json",
                pageUrl = UPDATE_REPO_RAW + "index.html",
                apkVersionCode = apkVersionCode(app),
                bundledBuild = bundledBuild(app),
                fetch = ::httpGet
            )
            core = c
            return c
        }
    }

    private fun apkVersionCode(context: Context): Long = try {
        PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))
    } catch (_: Exception) { 1L }

    /** Build number of the page inside the APK: assets/drifters/manifest.json */
    private fun bundledBuild(context: Context): Long = try {
        context.assets.open("drifters/manifest.json").use { JSONObject(it.readBytes().toString(Charsets.UTF_8)).getLong("build") }
    } catch (_: Exception) { 0L }

    private fun httpGet(url: String, maxBytes: Int): ByteArray {
        // cache-buster so a just-uploaded file isn't served stale by an intermediate cache
        val conn = URL(url + "?t=" + System.currentTimeMillis()).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            conn.useCaches = false
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Cache-Control", "no-cache")
            val code = conn.responseCode
            if (code != 200) throw IllegalStateException("HTTP $code for ${url.substringAfterLast('/')}")
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) throw IllegalStateException("file too large")
                }
                return out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }
}
