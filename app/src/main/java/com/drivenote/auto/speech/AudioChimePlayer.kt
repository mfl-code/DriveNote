package com.drivenote.auto.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Generates a single clean confirmation chime using AudioTrack PCM synthesis.
 * Requests transient ducking audio focus on USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
 * so the chime plays once cleanly through Android Auto car speakers.
 */
object AudioChimePlayer {
    private const val TAG = "AudioChimePlayer"
    private const val SAMPLE_RATE = 48000
    private const val CHIME_COOLDOWN_MS = 3000L

    private val chimeLock = Any()
    private var isChimePlaying = false
    private var lastChimeAtMs = 0L

    /**
     * Plays a single crisp two-note rising confirmation chime (G5 -> C6) once when sent.
     */
    fun playSentChime(context: Context? = null, enabled: Boolean = true) {
        if (!enabled || !tryAcquireChimeSlot()) return
        val notes = listOf(
            783.99 to 90,   // G5
            1046.50 to 210  // C6
        )
        playMelodyAsync(context, notes, volume = 0.85)
    }

    /**
     * Plays a single low alert tone if email delivery fails.
     */
    fun playErrorTone(context: Context? = null, enabled: Boolean = true) {
        if (!enabled || !tryAcquireChimeSlot()) return
        val notes = listOf(
            330.0 to 140,
            246.94 to 240
        )
        playMelodyAsync(context, notes, volume = 0.80)
    }

    private fun tryAcquireChimeSlot(): Boolean {
        val now = System.currentTimeMillis()
        synchronized(chimeLock) {
            if (isChimePlaying || (now - lastChimeAtMs) < CHIME_COOLDOWN_MS) {
                return false
            }
            isChimePlaying = true
            lastChimeAtMs = now
            return true
        }
    }

    private fun playMelodyAsync(
        context: Context?,
        notes: List<Pair<Double, Int>>,
        volume: Double
    ) {
        CoroutineScope(Dispatchers.IO).launch {
            val audioManager = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(audioAttrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { }
                .build()

            var focusGranted = false
            var track: AudioTrack? = null

            try {
                if (audioManager != null) {
                    val res = audioManager.requestAudioFocus(focusRequest)
                    focusGranted = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                    delay(180L)
                }

                // 100ms lead-in silence avoids cold-start clipping; 220ms tail ensures clean flush
                val preRollSamples = (SAMPLE_RATE * 100) / 1000
                val tailSamples = (SAMPLE_RATE * 220) / 1000
                val melodySamples = notes.sumOf { (_, ms) -> (SAMPLE_RATE * ms) / 1000 }
                val totalSamples = preRollSamples + melodySamples + tailSamples
                val pcm = ShortArray(totalSamples)
                var offset = preRollSamples

                for ((freq, durationMs) in notes) {
                    val count = (SAMPLE_RATE * durationMs) / 1000
                    for (i in 0 until count) {
                        val t = i.toDouble() / SAMPLE_RATE
                        val attack = (i.toDouble() / (SAMPLE_RATE * 0.008)).coerceIn(0.0, 1.0)
                        val decay = exp(-2.5 * (i.toDouble() / count))
                        val sample = sin(2.0 * PI * freq * t) * attack * decay * volume
                        pcm[offset + i] = (sample * Short.MAX_VALUE)
                            .toInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            .toShort()
                    }
                    offset += count
                }

                track = AudioTrack.Builder()
                    .setAudioAttributes(audioAttrs)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()

                val totalMs = 100 + notes.sumOf { it.second } + 220
                delay(totalMs + 220L)
            } catch (e: Exception) {
                Log.w(TAG, "Could not play chime: ${e.message}")
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Exception) {}
                if (focusGranted && audioManager != null) {
                    try {
                        audioManager.abandonAudioFocusRequest(focusRequest)
                    } catch (_: Exception) {}
                }
                synchronized(chimeLock) {
                    isChimePlaying = false
                }
            }
        }
    }
}
