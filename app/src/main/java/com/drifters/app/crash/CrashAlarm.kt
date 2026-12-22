package com.drifters.app.crash

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import com.drifters.app.DriftersApp
import com.drifters.app.R
import com.drifters.app.bridge.RideEventBus
import com.drifters.app.ride.RideSettings
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The crash alarm: 30 seconds of loud alarm sound over the lock screen, then the SOS SMS.
 * Runs completely in Android, so it works with the screen off and when the page is closed.
 * All methods are called on the main thread.
 */
object CrashAlarm {
    const val SECONDS = 30
    private const val NOTIF_ID = 9901
    private const val NOTIF_RESULT_ID = 9902

    private val handler = Handler(Looper.getMainLooper())
    private var ringtone: Ringtone? = null
    private var oldVolume = -1
    private var app: Context? = null
    private var impactG = 0.0

    var active = false; private set
    var isTest = false; private set
    var secondsLeft = 0; private set

    /** Newest location the ride service has seen */
    @Volatile
    var lastLocation: Location? = null

    fun start(context: Context, g: Double, test: Boolean) {
        if (active) return
        val c = context.applicationContext
        app = c
        active = true
        isTest = test
        impactG = g
        secondsLeft = SECONDS
        startSound(c)
        showNotification(c)
        // Works when the app is on screen or Android allows it; otherwise the full-screen notification does it
        try {
            c.startActivity(Intent(c, CrashAlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } catch (_: Exception) {}
        handler.postDelayed(tick, 1000L)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            secondsLeft -= 1
            if (secondsLeft <= 0) {
                sendNow()
                return
            }
            ringtone?.let { if (!it.isPlaying) try { it.play() } catch (_: Exception) {} }
            vibrate()
            handler.postDelayed(this, 1000L)
        }
    }

    fun cancel() {
        if (!active) return
        stop()
        tellPage("CANCELLED", "")
    }

    fun sendNow() {
        if (!active) return
        val c = app ?: return
        val s = RideSettings.get(c)
        val names = s.contacts.joinToString(", ") { it.label }
        stop()
        if (isTest) {
            showResult(c, "Crash alarm test finished", if (names.isEmpty()) "Add an emergency contact in Drifters" else "In a real crash the SMS goes to $names", null)
            tellPage("TEST_DONE", names)
            return
        }
        val text = { message(s.vehicle) }
        if (!send(c, s.contacts, text)) {
            showResult(c, "Tap to send your SOS", if (s.contacts.isEmpty()) "No emergency contact is set" else "SMS permission is missing", composer(c, s.contacts, text()))
            tellPage("FAILED", if (s.contacts.isEmpty()) "no contact" else "no SMS permission")
        }
    }

    /** The SOS button in the page: same sending, retrying and result messages, without a countdown. */
    fun sendFromPage(context: Context, contacts: List<SosContact>, text: String): Boolean =
        send(context.applicationContext, contacts) { text }

    private fun send(c: Context, contacts: List<SosContact>, text: () -> String): Boolean =
        SosSender.send(c, contacts, text) { status, who ->
            when (status) {
                "SENT" -> showResult(c, "SOS sent", "Your message was texted to $who", null)
                "RETRYING" -> showResult(c, "No signal - retrying SOS", "Drifters keeps trying to text $who every 30 seconds", null)
                else -> showResult(c, "SOS could not be sent", "Tap to open the message and send it yourself", composer(c, contacts, text()))
            }
            tellPage(status, who)
        }

    private fun stop() {
        active = false
        handler.removeCallbacks(tick)
        app?.let { c ->
            stopSound(c)
            c.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        }
    }

    /** Plain letters only, so it stays one ordinary SMS */
    fun message(vehicle: String): String {
        val v = vehicle.filter { it.code in 32..126 }.trim().take(20)
        val l = lastLocation
        val where = if (l == null) "Location not known." else String.format(
            Locale.US, "Location: https://maps.google.com/?q=%.5f,%.5f (%s)", l.latitude, l.longitude,
            SimpleDateFormat("d MMM HH:mm", Locale.US).format(Date(l.time))
        )
        return "SOS from Drifters! Possible crash${if (v.isEmpty()) "" else " on $v"}. $where Please call me now."
    }

    private fun composer(c: Context, to: List<SosContact>, text: String): PendingIntent = PendingIntent.getActivity(
        c, 993,
        Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + to.joinToString(";") { it.phone }))
            .putExtra("sms_body", text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun action(c: Context, name: String, code: Int): PendingIntent = PendingIntent.getBroadcast(
        c, code, Intent(c, CrashActionReceiver::class.java).setAction(name),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun showNotification(c: Context) {
        val open = PendingIntent.getActivity(
            c, 991, Intent(c, CrashAlertActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(c, DriftersApp.CHANNEL_SOS)
            .setSmallIcon(R.drawable.ic_notification_moto)
            .setContentTitle(if (isTest) "TEST: crash alarm" else String.format(Locale.US, "Possible crash (%.1fG)", impactG))
            .setContentText(if (isTest) "No SMS will be sent" else "SOS goes out in $SECONDS seconds unless you tap I'm OK")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .addAction(0, "I'm OK", action(c, CrashActionReceiver.ACTION_OK, 994))
            .addAction(0, "Send now", action(c, CrashActionReceiver.ACTION_SEND, 995))
            .build()
        try { c.getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, n) } catch (_: Exception) {}
    }

    private fun showResult(c: Context, title: String, text: String, tap: PendingIntent?) {
        val b = NotificationCompat.Builder(c, DriftersApp.CHANNEL_SOS)
            .setSmallIcon(R.drawable.ic_notification_moto)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
        if (tap != null) b.setContentIntent(tap)
        try { c.getSystemService(NotificationManager::class.java)?.notify(NOTIF_RESULT_ID, b.build()) } catch (_: Exception) {}
    }

    private fun tellPage(status: String, names: String) {
        RideEventBus.publishAction("SOS_RESULT", JSONObject().put("status", status).put("names", names).put("message", names).toString())
    }

    private fun startSound(c: Context) {
        try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            oldVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        } catch (_: Exception) { oldVolume = -1 }
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(c, uri)?.apply {
                audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isLooping = true
                play()
            }
        } catch (_: Exception) {}
        vibrate()
    }

    private fun stopSound(c: Context) {
        try { ringtone?.stop() } catch (_: Exception) {}
        ringtone = null
        if (oldVolume >= 0) {
            try { (c.getSystemService(Context.AUDIO_SERVICE) as AudioManager).setStreamVolume(AudioManager.STREAM_ALARM, oldVolume, 0) } catch (_: Exception) {}
            oldVolume = -1
        }
    }

    private fun vibrate() {
        try {
            @Suppress("DEPRECATION")
            val v = app?.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            v?.vibrate(VibrationEffect.createOneShot(500L, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }
}

/** "I'm OK" / "Send now" on the notification */
class CrashActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_OK -> CrashAlarm.cancel()
            ACTION_SEND -> CrashAlarm.sendNow()
        }
    }

    companion object {
        const val ACTION_OK = "com.drifters.app.CRASH_OK"
        const val ACTION_SEND = "com.drifters.app.CRASH_SEND"
    }
}
