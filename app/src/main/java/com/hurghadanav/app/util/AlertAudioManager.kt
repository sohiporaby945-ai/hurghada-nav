package com.hurghadanav.app.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.SoundPool
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.hurghadanav.app.R
import java.io.File

class AlertAudioManager(private val context: Context) {

    enum class AlertKind(val fileKey: String) {
        BUMP("bump"),
        RIGHT("right"),
        LEFT("left"),
        ARRIVED("arrived"),
        LOGGED("logged")
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val navAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(navAudioAttributes)
        .setAcceptsDelayedFocusGain(false)
        .setWillPauseWhenDucked(false)
        .build()

    private val voiceDir = File(context.filesDir, "voices").apply { mkdirs() }
    private val soundPool: SoundPool
    private val toneIds = HashMap<AlertKind, Int>()

    @Volatile
    private var activePlayer: MediaPlayer? = null

    @Volatile
    private var released = false

    init {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        soundPool = SoundPool.Builder()
            .setMaxStreams(3)
            .setAudioAttributes(attrs)
            .build()

        toneIds[AlertKind.BUMP] = soundPool.load(context, R.raw.tone_bump, 1)
        toneIds[AlertKind.RIGHT] = soundPool.load(context, R.raw.tone_right, 1)
        toneIds[AlertKind.LEFT] = soundPool.load(context, R.raw.tone_left, 1)
        toneIds[AlertKind.ARRIVED] = soundPool.load(context, R.raw.tone_arrived, 1)
        toneIds[AlertKind.LOGGED] = soundPool.load(context, R.raw.tone_logged, 1)
    }

    fun voiceFileFor(kind: AlertKind): File = File(voiceDir, "${kind.fileKey}.m4a")

    fun hasCustomVoice(kind: AlertKind): Boolean {
        val f = voiceFileFor(kind)
        return f.exists() && f.length() > 500L
    }

    fun deleteAllCustomVoices() {
        AlertKind.values().forEach { voiceFileFor(it).delete() }
    }

    fun play(kind: AlertKind, vibrate: Boolean = true) {
        if (released) return
        if (vibrate) {
            when (kind) {
                AlertKind.BUMP -> vibrateMs(longArrayOf(0, 140, 80, 180))
                AlertKind.LOGGED -> vibrateMs(longArrayOf(0, 70))
                else -> vibrateMs(longArrayOf(0, 90))
            }
        }

        val customFile = voiceFileFor(kind)
        if (customFile.exists() && customFile.length() > 500L) {
            try {
                stopActivePlayer()
                requestDuckFocus()
                val mp = MediaPlayer().apply {
                    setAudioAttributes(navAudioAttributes)
                    setDataSource(customFile.absolutePath)
                    setOnPreparedListener { player ->
                        if (released || activePlayer !== player) {
                            safeReleasePlayer(player)
                        } else {
                            try { player.start() } catch (_: Exception) { cleanupPlayer(player) }
                        }
                    }
                    setOnCompletionListener { player ->
                        cleanupPlayer(player)
                    }
                    setOnErrorListener { player, _, _ ->
                        cleanupPlayer(player)
                        playBuiltInTone(kind)
                        true
                    }
                    prepareAsync()
                }
                activePlayer = mp
                return
            } catch (_: Exception) {
                abandonDuckFocus()
            }
        }

        playBuiltInTone(kind)
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val abandonFocusRunnable = Runnable { abandonDuckFocus() }

    private fun playBuiltInTone(kind: AlertKind) {
        if (released) return
        toneIds[kind]?.let { sid ->
            requestDuckFocus()
            soundPool.play(sid, 1.0f, 1.0f, 1, 0, 1.0f)
            mainHandler.removeCallbacks(abandonFocusRunnable)
            mainHandler.postDelayed(abandonFocusRunnable, 1200L)
        }
    }

    private fun requestDuckFocus() {
        try {
            audioManager.requestAudioFocus(focusRequest)
        } catch (_: Exception) { }
    }

    private fun abandonDuckFocus() {
        try {
            audioManager.abandonAudioFocusRequest(focusRequest)
        } catch (_: Exception) { }
    }

    private fun stopActivePlayer() {
        val prev = activePlayer
        activePlayer = null
        if (prev != null) safeReleasePlayer(prev)
    }

    private fun cleanupPlayer(player: MediaPlayer) {
        if (activePlayer === player) {
            activePlayer = null
        }
        safeReleasePlayer(player)
        abandonDuckFocus()
    }

    private fun safeReleasePlayer(player: MediaPlayer) {
        try { player.release() } catch (_: Exception) { }
    }

    private fun vibrateMs(pattern: LongArray) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (_: Exception) { }
    }

    fun release() {
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        stopActivePlayer()
        abandonDuckFocus()
        soundPool.release()
    }
}
