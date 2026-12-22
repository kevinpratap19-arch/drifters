package com.drifters.app.ride

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** Spoken alerts from the ride service (screen off). Music gets quieter while it speaks. */
class RideVoice(context: Context) : TextToSpeech.OnInitListener {
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs)
        .build()
    private var ready = false
    private var waiting: String? = null
    private val tts = TextToSpeech(context.applicationContext, this)

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts.setLanguage(Locale.US)
        tts.setAudioAttributes(attrs)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) { release() }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { release() }
        })
        ready = true
        waiting?.let {
            waiting = null
            say(it)
        }
    }

    /** flush = drop what is still being spoken (used for answers to a tap or key) */
    fun say(text: String, flush: Boolean = false) {
        if (!ready) {
            waiting = text
            return
        }
        try {
            audio.requestAudioFocus(focus)
            tts.speak(text, if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, Bundle(), "ride_${System.nanoTime()}")
        } catch (_: Exception) {}
    }

    private fun release() {
        try { if (!tts.isSpeaking) audio.abandonAudioFocusRequest(focus) } catch (_: Exception) {}
    }

    fun shutdown() {
        try { tts.stop(); tts.shutdown() } catch (_: Exception) {}
        try { audio.abandonAudioFocusRequest(focus) } catch (_: Exception) {}
    }
}
