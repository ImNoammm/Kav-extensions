package kav.kavapp.examples.songs

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

// Whether music is heard on this phone, which Android tells any app, at once and with no permission: not whose it is, nor what.
// And the buttons a headset has, which go to the app that played last.
class Ear(c: Context, private val sounds: Sounds, private val turned: () -> Unit) {
    private val audio = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())
    private val told = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) = hear(configs)
    }
    // Still awake: silence nobody listened to says nothing.
    private val tick = object : Runnable { override fun run() { hear(audio.activePlaybackConfigurations); main.postDelayed(this, 3000) } }

    private var on = false

    /** Listens from now on, while Kav is in front. */
    fun listen(yes: Boolean) { if (yes != on) { on = yes; if (yes) start() else stop() } }
    private fun start() { audio.registerAudioPlaybackCallback(told, main); tick.run() }
    private fun stop() { audio.unregisterAudioPlaybackCallback(told); main.removeCallbacks(tick) }

    private fun hear(all: List<AudioPlaybackConfiguration>) { if (sounds.hear(all.any { music(it.audioAttributes) }, System.currentTimeMillis())) turned() }

    // Not the voice of a navigation app, a ring or a tap. Players name music as music, as a film or not at all.
    private fun music(a: AudioAttributes) = a.usage == AudioAttributes.USAGE_MEDIA &&
        a.contentType in setOf(AudioAttributes.CONTENT_TYPE_MUSIC, AudioAttributes.CONTENT_TYPE_MOVIE, AudioAttributes.CONTENT_TYPE_UNKNOWN)

    fun press(p: Press) {
        val key = when (p) { Press.BACK -> KeyEvent.KEYCODE_MEDIA_PREVIOUS; Press.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE; Press.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY; Press.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT }
        for (a in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) audio.dispatchMediaKeyEvent(KeyEvent(a, key))
    }
}
