package com.drifters.app.update

import org.json.JSONObject
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Self-updating page, without new APKs.
 *
 * The APK carries a built-in copy of the page (assets/drifters/index.html). On launch the app may
 * instead use a newer page downloaded from the public "drifters-web" repository. A downloaded page
 * is only accepted when:
 *   1. update.json carries a valid ECDSA P-256 signature made with YOUR private key (the matching
 *      public key is compiled into the APK) — a hacked GitHub account alone can't push code;
 *   2. index.html matches the SHA-256 and size inside that signed manifest;
 *   3. its build number is newer than what the phone already has (old pages can't be replayed);
 *   4. it doesn't need a newer APK (minNative <= this APK's versionCode).
 *
 * Safety net: a new page starts as a "trial". It must call DriftersNative.confirmPageHealthy()
 * after starting. If it doesn't (blank page, script error, app closed before it got there), the
 * next launch — or a 25 s watchdog — throws it away, remembers its build as rejected, and goes
 * back to the last good page (or the built-in one).
 *
 * Folders under baseDir:  next/ (downloaded, waiting for the next launch)  trial/ (being tried)
 *                         good/ (confirmed working). Each holds index.html + manifest.json.
 *
 * Pure JVM code (no Android classes) so it can be unit-tested; PageUpdater.kt adapts it to Android.
 */
class PageUpdateCore(
    private val baseDir: File,
    private val store: KeyValueStore,
    publicKeySpkiBase64: String,
    private val updateJsonUrl: String,
    private val pageUrl: String,
    private val apkVersionCode: Long,
    private val bundledBuild: Long,
    private val fetch: (url: String, maxBytes: Int) -> ByteArray,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    interface KeyValueStore {
        fun getLong(key: String, def: Long): Long
        fun putLong(key: String, value: Long)
        fun getString(key: String, def: String): String
        fun putString(key: String, value: String)
    }

    enum class Source { BUNDLED, GOOD, TRIAL }

    data class Selection(val source: Source, val build: Long, val file: File?)

    private val publicKey: PublicKey = KeyFactory.getInstance("EC")
        .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(publicKeySpkiBase64)))

    private val nextDir get() = File(baseDir, "next")
    private val trialDir get() = File(baseDir, "trial")
    private val goodDir get() = File(baseDir, "good")

    @Volatile
    var current: Selection = Selection(Source.BUNDLED, bundledBuild, null)
        private set

    // ---------------------------------------------------------------- launch

    /** Decide which page this launch shows. Call once, before the WebView loads. */
    @Synchronized
    fun selectForLaunch(): Selection {
        baseDir.mkdirs()
        // Same process, activity re-created while a trial is still starting: keep it (the watchdog decides)
        if (current.source == Source.TRIAL && File(trialDir, "index.html").exists()) return current
        // A trial that never confirmed on its last launch failed: reject it for good
        if (File(trialDir, "index.html").exists() && store.getLong(K_TRIAL_CONFIRMED, 1L) == 0L) {
            reject(readBuild(trialDir), "did not start")
            trialDir.deleteRecursively()
        }
        trialDir.deleteRecursively()

        // An APK update may carry a newer built-in page than the downloaded ones
        val goodBuild = readBuild(goodDir)
        if (goodBuild <= bundledBuild) goodDir.deleteRecursively()
        val bestKnown = maxOf(bundledBuild, readBuild(goodDir))

        val nextBuild = readBuild(nextDir)
        if (nextBuild > bestKnown && !isRejected(nextBuild) && File(nextDir, "index.html").exists()) {
            if (nextDir.renameTo(trialDir)) {
                store.putLong(K_TRIAL_CONFIRMED, 0L)
                current = Selection(Source.TRIAL, nextBuild, File(trialDir, "index.html"))
                return current
            }
        }
        nextDir.deleteRecursively()

        val g = readBuild(goodDir)
        current = if (g > bundledBuild && File(goodDir, "index.html").exists())
            Selection(Source.GOOD, g, File(goodDir, "index.html"))
        else
            Selection(Source.BUNDLED, bundledBuild, null)
        return current
    }

    /** The page started fine: a trial becomes the new "good" page. */
    @Synchronized
    fun confirmHealthy(): Boolean {
        val c = current
        if (c.source != Source.TRIAL) return false
        goodDir.deleteRecursively()
        val ok = trialDir.renameTo(goodDir)
        store.putLong(K_TRIAL_CONFIRMED, 1L)
        current = if (ok) Selection(Source.GOOD, c.build, File(goodDir, "index.html"))
                  else Selection(Source.BUNDLED, bundledBuild, null)
        return ok
    }

    /** Watchdog: the trial page didn't confirm in time. Switch back right away. Returns the fallback. */
    @Synchronized
    fun rejectTrialNow(reason: String): Selection {
        val c = current
        if (c.source != Source.TRIAL) return c
        reject(c.build, reason)
        trialDir.deleteRecursively()
        store.putLong(K_TRIAL_CONFIRMED, 1L)
        val g = readBuild(goodDir)
        current = if (g > bundledBuild && File(goodDir, "index.html").exists())
            Selection(Source.GOOD, g, File(goodDir, "index.html"))
        else Selection(Source.BUNDLED, bundledBuild, null)
        return current
    }

    // ---------------------------------------------------------------- update check

    data class CheckResult(val status: String, val build: Long = 0L, val message: String = "")

    /** Network check; run on a background thread. Downloads + verifies into next/ when newer. */
    fun checkForUpdate(): CheckResult {
        val result = try {
            doCheck()
        } catch (e: Exception) {
            CheckResult("ERROR", message = (e.message ?: e.javaClass.simpleName).take(160))
        }
        store.putLong(K_LAST_CHECK, now())
        store.putString(K_LAST_RESULT, result.status + (if (result.build > 0) " ${result.build}" else "") +
            (if (result.message.isNotEmpty()) " — ${result.message}" else ""))
        return result
    }

    private fun doCheck(): CheckResult {
        val raw = String(fetch(updateJsonUrl, 64 * 1024), Charsets.UTF_8)
        val outer = JSONObject(raw)
        val manifestText = outer.getString("manifest")
        val sig = Base64.getDecoder().decode(outer.getString("signature").trim())
        if (!verify(manifestText.toByteArray(Charsets.UTF_8), sig)) {
            return CheckResult("BAD_SIGNATURE", message = "update.json is not signed with your key")
        }
        val m = JSONObject(manifestText)
        val build = m.getLong("build")
        val expectedSha = m.getString("sha256").lowercase()
        val size = m.getLong("size")
        val minNative = m.optLong("minNative", 1L)

        val have = maxOf(current.build, bundledBuild, readBuild(goodDir), readBuild(nextDir))
        if (build <= have) return CheckResult("UP_TO_DATE", build)
        if (isRejected(build)) return CheckResult("REJECTED", build, "this build failed to start before")
        if (minNative > apkVersionCode) return CheckResult("NEEDS_NEW_APK", build, "needs app version $minNative (you have $apkVersionCode)")
        if (size <= 0 || size > MAX_PAGE_BYTES) return CheckResult("ERROR", build, "bad size $size")

        // Every version has its own file name, so GitHub's 5-minute cache can't mix an old page with new version info
        val name = m.optString("file", "").takeIf { Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.html").matches(it) }
        val page = fetch(if (name == null) pageUrl else pageUrl.substringBeforeLast('/') + "/" + name, MAX_PAGE_BYTES)
        if (page.size.toLong() != size) return CheckResult("ERROR", build, "download incomplete (${page.size} of $size bytes) — try again in a few minutes")
        val sha = sha256Hex(page)
        if (sha != expectedSha) return CheckResult("ERROR", build, "the page doesn't match its signed version info — try again in 5 minutes")

        // write atomically: tmp/ then rename to next/
        val tmp = File(baseDir, "tmp")
        tmp.deleteRecursively(); tmp.mkdirs()
        File(tmp, "index.html").writeBytes(page)
        File(tmp, "manifest.json").writeText(manifestText)
        synchronized(this) {
            nextDir.deleteRecursively()
            if (!tmp.renameTo(nextDir)) return CheckResult("ERROR", build, "could not save the update")
        }
        return CheckResult("READY", build)
    }

    fun lastCheckMs(): Long = store.getLong(K_LAST_CHECK, 0L)

    // ---------------------------------------------------------------- info for the page

    fun infoJson(): String = JSONObject()
        .put("build", current.build)
        .put("source", current.source.name.lowercase())
        .put("bundledBuild", bundledBuild)
        .put("pendingBuild", readBuild(nextDir))
        .put("apkVersionCode", apkVersionCode)
        .put("lastCheckMs", store.getLong(K_LAST_CHECK, 0L))
        .put("lastResult", store.getString(K_LAST_RESULT, ""))
        .put("rejected", store.getString(K_REJECTED, ""))
        .toString()

    // ---------------------------------------------------------------- helpers

    fun verify(data: ByteArray, sig: ByteArray): Boolean = try {
        // WebCrypto signs in IEEE P1363 form (r||s, 64 bytes); Java wants DER. Accept both.
        val der = if (sig.size == 64) p1363ToDer(sig) else sig
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey); update(data); verify(der)
        }
    } catch (_: Exception) { false }

    private fun readBuild(dir: File): Long = try {
        val f = File(dir, "manifest.json")
        if (f.exists()) JSONObject(f.readText()).getLong("build") else 0L
    } catch (_: Exception) { 0L }

    private fun isRejected(build: Long) = store.getString(K_REJECTED, "").split(',').contains(build.toString())

    private fun reject(build: Long, reason: String) {
        if (build <= 0) return
        val list = store.getString(K_REJECTED, "").split(',').filter { it.isNotBlank() }.toMutableList()
        if (!list.contains(build.toString())) list.add(build.toString())
        store.putString(K_REJECTED, list.takeLast(20).joinToString(","))
        store.putString(K_LAST_RESULT, "ROLLED_BACK $build — $reason")
    }

    companion object {
        const val MAX_PAGE_BYTES = 20 * 1024 * 1024
        private const val K_TRIAL_CONFIRMED = "trial_confirmed"
        private const val K_LAST_CHECK = "last_check_ms"
        private const val K_LAST_RESULT = "last_result"
        private const val K_REJECTED = "rejected_builds"

        fun sha256Hex(b: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        /** r||s (32+32 bytes) -> ASN.1 DER SEQUENCE { INTEGER r, INTEGER s } */
        fun p1363ToDer(sig: ByteArray): ByteArray {
            fun derInt(x: ByteArray): ByteArray {
                var i = 0
                while (i < x.size - 1 && x[i] == 0.toByte()) i++
                var v = x.copyOfRange(i, x.size)
                if (v[0].toInt() and 0x80 != 0) v = byteArrayOf(0) + v
                return byteArrayOf(0x02, v.size.toByte()) + v
            }
            val r = derInt(sig.copyOfRange(0, 32))
            val s = derInt(sig.copyOfRange(32, 64))
            val body = r + s
            return byteArrayOf(0x30, body.size.toByte()) + body
        }
    }
}
