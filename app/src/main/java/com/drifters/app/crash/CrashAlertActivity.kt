package com.drifters.app.crash

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.drifters.app.ride.RideSettings

/**
 * Full-screen crash countdown, shown over the lock screen. Plain Android views, no web page.
 * "I'm OK" needs a press-and-hold, so a phone lit up inside a pocket can't cancel it by itself.
 */
class CrashAlertActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var count: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!CrashAlarm.active) {
            finish()
            return
        }

        val names = RideSettings.get(this).contacts.joinToString(", ") { it.label }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#7A0012"))
            setPadding(dp(24), dp(40), dp(24), dp(32))
        }
        root.addView(label(if (CrashAlarm.isTest) "TEST - CRASH ALARM" else "POSSIBLE CRASH", 26f, true))
        count = label(CrashAlarm.secondsLeft.toString(), 110f, true)
        root.addView(count)
        root.addView(label(
            when {
                CrashAlarm.isTest -> "This is only a test. No SMS will be sent."
                names.isEmpty() -> "No emergency contact is set in Drifters."
                else -> "SOS with your location goes to $names"
            }, 17f, false
        ))
        val ok = button("HOLD: I'M OK", Color.WHITE, Color.parseColor("#7A0012"), 110) {
            Toast.makeText(this, "Press and hold to cancel", Toast.LENGTH_SHORT).show()
        }
        ok.setOnLongClickListener {
            CrashAlarm.cancel()
            finish()
            true
        }
        root.addView(ok)
        root.addView(button("SEND SOS NOW", Color.BLACK, Color.WHITE, 72) {
            CrashAlarm.sendNow()
            finish()
        })
        setContentView(root)
        handler.post(refresh)
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!CrashAlarm.active) {
                finish()
                return
            }
            count.text = CrashAlarm.secondsLeft.toString()
            handler.postDelayed(this, 250L)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun label(t: String, size: Float, bold: Boolean) = TextView(this).apply {
        text = t
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun button(t: String, bg: Int, fg: Int, heightDp: Int, onTap: () -> Unit) = Button(this).apply {
        text = t
        textSize = 22f
        setTextColor(fg)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(22).toFloat() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp)).apply { topMargin = dp(20) }
        setOnClickListener { onTap() }
    }
}
