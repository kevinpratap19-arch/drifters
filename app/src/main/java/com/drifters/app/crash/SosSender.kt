package com.drifters.app.crash

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import org.json.JSONArray

data class SosContact(val name: String, val phone: String) {
    val label: String get() = name.ifBlank { phone }

    companion object {
        fun listFrom(arr: JSONArray?): List<SosContact> {
            val out = ArrayList<SosContact>()
            if (arr == null) return out
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val phone = o.optString("phone", "").filter { it.isDigit() || it == '+' }
                if (phone.count { it.isDigit() } >= 7) out.add(SosContact(o.optString("name", "").trim(), phone))
            }
            return out
        }
    }
}

/**
 * Sends the SOS text to every contact. "Sent" means the mobile network accepted it. Without signal it
 * tries again every 30 s for up to 30 minutes, each time with the newest location.
 */
object SosSender {
    private const val RETRY_MS = 30_000L
    private const val MAX_TRIES = 60
    private const val ACTION_SENT = "com.drifters.app.SOS_SENT"
    private const val EXTRA_RUN = "run"
    private const val EXTRA_INDEX = "index"

    private val handler = Handler(Looper.getMainLooper())
    private var run = 0
    private var contacts: List<SosContact> = emptyList()
    private var done = HashSet<Int>()
    private var tries = 0
    private var message: () -> String = { "" }
    private var onStatus: (String, String) -> Unit = { _, _ -> }

    fun hasPermission(c: Context): Boolean =
        ContextCompat.checkSelfPermission(c, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    /** status: SENT | RETRYING | FAILED, with the contact names. Call on the main thread. */
    fun send(c: Context, to: List<SosContact>, text: () -> String, status: (String, String) -> Unit): Boolean {
        if (to.isEmpty() || !hasPermission(c)) return false
        handler.removeCallbacksAndMessages(null)
        run += 1
        contacts = to
        done = HashSet()
        tries = 0
        message = text
        onStatus = status
        attempt(c.applicationContext, run)
        return true
    }

    private fun attempt(c: Context, r: Int) {
        if (r != run) return
        tries += 1
        val text = message()
        contacts.forEachIndexed { i, who ->
            if (i in done) return@forEachIndexed
            val pi = PendingIntent.getBroadcast(
                c, 7000 + i,
                Intent(c, SosSentReceiver::class.java).setAction(ACTION_SENT).putExtra(EXTRA_RUN, r).putExtra(EXTRA_INDEX, i),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            try {
                val sms = smsManager(c)
                val parts = sms.divideMessage(text)
                if (parts.size > 1) {
                    val sent = ArrayList<PendingIntent>()
                    for (p in parts) sent.add(pi)
                    sms.sendMultipartTextMessage(who.phone, null, parts, sent, null)
                } else {
                    sms.sendTextMessage(who.phone, null, text, pi, null)
                }
            } catch (_: Exception) {}
        }
        handler.postDelayed({
            if (r != run || done.size >= contacts.size) return@postDelayed
            if (tries >= MAX_TRIES) onStatus("FAILED", names()) else attempt(c, r)
        }, RETRY_MS)
    }

    internal fun onSent(intent: Intent, ok: Boolean) {
        if (intent.getIntExtra(EXTRA_RUN, -1) != run) return
        val i = intent.getIntExtra(EXTRA_INDEX, -1)
        if (i !in contacts.indices) return
        if (ok) {
            if (done.add(i) && done.size >= contacts.size) {
                handler.removeCallbacksAndMessages(null)
                onStatus("SENT", names())
            }
        } else if (tries == 1) {
            onStatus("RETRYING", names())
        }
    }

    private fun names() = contacts.joinToString(", ") { it.label }

    private fun smsManager(c: Context): SmsManager {
        // Two-SIM phones set to "ask every time" have no default SMS SIM: use the phone's main SIM then
        var sub = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (sub == SubscriptionManager.INVALID_SUBSCRIPTION_ID) sub = SubscriptionManager.getDefaultSubscriptionId()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val m = c.getSystemService(SmsManager::class.java)
            return if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) m.createForSubscriptionId(sub) else m
        }
        @Suppress("DEPRECATION")
        return if (sub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) SmsManager.getSmsManagerForSubscriptionId(sub) else SmsManager.getDefault()
    }
}

class SosSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SosSender.onSent(intent, resultCode == Activity.RESULT_OK)
    }
}
