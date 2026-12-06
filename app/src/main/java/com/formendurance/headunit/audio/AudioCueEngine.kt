package com.formendurance.headunit.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Zero-latency hardware tone & haptic cue engine (uses Android ToneGenerator —
 * zero audio files to decode, <5ms latency, negligible battery).
 */
class AudioCueEngine(context: Context) {
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    private var toneGen: ToneGenerator? = null
    private var released = false
    private val bellPlaying = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    // A held ToneGenerator keeps an audio track open for the life of the service. Cues are rare,
    // so drop it a few seconds after the last one and make a fresh one on the next cue.
    private val idleRelease = Runnable { releaseIdle() }

    var muted: Boolean = false

    /**
     * Plays one tone and contains every failure. The audio system can refuse to make a
     * generator (out of tracks) or to play on one, and either used to throw into the ride loop or
     * leave a dead generator that silenced every later cue. A failed generator is released and
     * dropped, so the next cue makes a fresh one. Nothing is created after release().
     */
    @Synchronized
    private fun tone(type: Int, durationMs: Int) {
        if (muted || released) return
        val gen = toneGen ?: runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 85) }.getOrNull()
            ?: return
        toneGen = gen
        val played = runCatching { gen.startTone(type, durationMs) }.getOrDefault(false)
        if (!played) {
            runCatching { gen.release() }
            toneGen = null
        } else {
            handler.removeCallbacks(idleRelease)
            handler.postDelayed(idleRelease, IDLE_RELEASE_MS)
        }
    }

    /** Frees the tone generator if one is held; the next cue makes a new one. Cues still work. */
    @Synchronized
    fun releaseIdle() {
        handler.removeCallbacks(idleRelease)
        runCatching { toneGen?.release() }
        toneGen = null
    }

    /** 3-2-1 countdown chirp before an interval change. */
    fun intervalCountdown() {
        tone(ToneGenerator.TONE_PROP_BEEP, 90)
        vibrate(25)
    }

    /** Crisp high chirp when a new work interval starts. */
    fun intervalStartWork() {
        tone(ToneGenerator.TONE_PROP_ACK, 220)
        vibrate(70)
    }

    /** Soft double-beep for recovery / cooldown step. */
    fun intervalStartRecovery() {
        tone(ToneGenerator.TONE_PROP_BEEP2, 160)
        vibrate(40)
    }

    /** Manual or auto-lap confirmation. */
    fun lapMarked() {
        tone(ToneGenerator.TONE_PROP_PROMPT, 140)
        vibrate(50)
    }

    /** Rear radar alert: car approaching behind you. */
    fun radarAlert(highThreat: Boolean) {
        tone(
            if (highThreat) ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD else ToneGenerator.TONE_PROP_BEEP2,
            if (highThreat) 260 else 140
        )
        vibrate(if (highThreat) 120 else 45)
    }

    /** Road clear chime after radar threat passes. */
    fun radarClear() {
        tone(ToneGenerator.TONE_PROP_ACK, 80)
    }

    /** DJI Action 4 shutter toggle feedback (so you know it triggered without looking down). */
    fun cameraToggle(started: Boolean) {
        tone(if (started) ToneGenerator.TONE_DTMF_D else ToneGenerator.TONE_DTMF_0, 110)
        vibrate(if (started) 60 else 30)
    }

    /** Crisp Edge 1050 / Wahoo ACE style synthesized Digital Bike Bell ("ring-ring!"). */
    fun bikeBell() {
        if (muted || released) return
        // One bell at a time: each one holds an AudioTrack, and a flurry of rings used to
        // use them all up.
        if (!bellPlaying.compareAndSet(false, true)) return
        Thread {
            var track: AudioTrack? = null
            try {
                val sampleRate = 22050
                val durSamples = (sampleRate * 0.55).toInt()
                val pcm = ShortArray(durSamples)
                for (i in 0 until durSamples) {
                    val t = i.toDouble() / sampleRate
                    // Double-strike metallic bell harmonic (2350 Hz + 4720 Hz + 7080 Hz)
                    val env1 = exp(-t * 14.0)
                    val env2 = if (t >= 0.16) exp(-(t - 0.16) * 10.0) else 0.0
                    val env = (env1 + env2).coerceAtMost(1.0)
                    val wave = 0.65 * sin(2.0 * PI * 2350.0 * t) +
                        0.25 * sin(2.0 * PI * 4720.0 * t) +
                        0.10 * sin(2.0 * PI * 7080.0 * t)
                    pcm[i] = (wave * env * 28000.0).toInt().toShort()
                }
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    track.write(pcm, 0, pcm.size)
                    track.play()
                    Thread.sleep(600)
                }
            } catch (_: Exception) {
                // No track available, or the thread was interrupted: skip this ring.
            } finally {
                runCatching { track?.release() }
                bellPlaying.set(false)
            }
        }.start()
        vibrate(35)
    }

    /** Fueling / hydration gentle double chirp. */
    fun fuelReminder() {
        tone(ToneGenerator.TONE_PROP_BEEP2, 160)
        vibrate(50)
    }

    /** Turn-by-turn navigation cue chirp. */
    fun turnAlert() {
        tone(ToneGenerator.TONE_PROP_PROMPT, 150)
        vibrate(45)
    }

    private fun vibrate(ms: Long) {
        val v = vibrator ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(ms)
            }
        }
    }

    /** Frees the tone generator. Call when the owner is destroyed; later cues do nothing. */
    @Synchronized
    fun release() {
        released = true
        handler.removeCallbacks(idleRelease)
        runCatching { toneGen?.release() }
        toneGen = null
    }

    private companion object {
        const val IDLE_RELEASE_MS = 5_000L
    }
}
