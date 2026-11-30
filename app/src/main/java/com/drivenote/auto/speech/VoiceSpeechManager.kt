package com.drivenote.auto.speech

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class VoiceSpeechManager(
    private val context: Context,
    private val getCountdownSeconds: () -> Int = { 4 },
    private val playSpeechTones: Boolean = true,
    private val onStateChange: (VoiceState) -> Unit,
    private val onTranscriptUpdate: (String) -> Unit,
    private val onCountdownTick: (Int) -> Unit,
    private val onFinalSend: (String) -> Unit
) {
    enum class VoiceState { IDLE, LISTENING, COUNTDOWN, SENDING, SUCCESS, ERROR }

    private var speechRecognizer: SpeechRecognizer? = null
    private var toneGenerator: ToneGenerator? = null
    private var countdownJob: Job? = null
    private var currentTranscript: String = ""
    private var isListeningActive: Boolean = false
    private var isCountdownActive: Boolean = false
    private val handler = Handler(Looper.getMainLooper())
    private var silenceRunnable: Runnable? = null

    init {
        try {
            toneGenerator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
        } catch (e: Exception) {
            Log.w("VoiceSpeechManager", "Could not initialize ToneGenerator: ${e.message}")
        }
    }

    fun startListening() {
        cancelTimersOnly()
        isCountdownActive = false
        isListeningActive = true
        currentTranscript = ""
        onTranscriptUpdate("")
        playBeep(ToneGenerator.TONE_PROP_BEEP)

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            isListeningActive = false
            onStateChange(VoiceState.ERROR)
            return
        }

        try {
            speechRecognizer?.setRecognitionListener(null)
            speechRecognizer?.destroy()
        } catch (_: Exception) {}

        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (isListeningActive) {
                        onStateChange(VoiceState.LISTENING)
                    }
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onError(error: Int) {
                    Log.w("VoiceSpeechManager", "Speech recognition error: $error")
                    if (!isListeningActive || isCountdownActive) return
                    isListeningActive = false
                    if (currentTranscript.isNotBlank()) {
                        startCountdown(currentTranscript, getCountdownSeconds())
                    } else {
                        onStateChange(VoiceState.IDLE)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (!isListeningActive || isCountdownActive) return
                    isListeningActive = false
                    silenceRunnable?.let { handler.removeCallbacks(it) }

                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull()?.takeIf { it.isNotBlank() } ?: currentTranscript
                    if (text.isNotBlank()) {
                        currentTranscript = text
                        onTranscriptUpdate(text)
                        startCountdown(text, getCountdownSeconds())
                    } else {
                        onStateChange(VoiceState.IDLE)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!isListeningActive || isCountdownActive) return
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val partial = matches?.firstOrNull() ?: ""
                    if (partial.isNotBlank()) {
                        currentTranscript = partial
                        onTranscriptUpdate(partial)

                        // Reset silence timer on new spoken words
                        silenceRunnable?.let { handler.removeCallbacks(it) }
                        silenceRunnable = Runnable {
                            if (isListeningActive && !isCountdownActive) {
                                stopListening()
                            }
                        }
                        handler.postDelayed(silenceRunnable!!, 1800)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

        speechRecognizer?.startListening(intent)
        onStateChange(VoiceState.LISTENING)
    }

    fun stopListening() {
        silenceRunnable?.let { handler.removeCallbacks(it) }
        try {
            speechRecognizer?.stopListening()
        } catch (_: Exception) {}
    }

    fun startCountdown(text: String, seconds: Int = 4) {
        if (isCountdownActive) return
        isListeningActive = false
        isCountdownActive = true
        silenceRunnable?.let { handler.removeCallbacks(it) }

        try {
            speechRecognizer?.setRecognitionListener(null)
            speechRecognizer?.cancel()
        } catch (_: Exception) {}

        currentTranscript = text
        onTranscriptUpdate(text)
        val totalSeconds = seconds.coerceAtLeast(1)
        onCountdownTick(totalSeconds)
        onStateChange(VoiceState.COUNTDOWN)

        countdownJob?.cancel()
        countdownJob = CoroutineScope(Dispatchers.Main).launch {
            for (remaining in totalSeconds downTo 1) {
                onCountdownTick(remaining)
                playBeep(ToneGenerator.TONE_PROP_PROMPT)
                delay(1000L)
            }
            if (isCountdownActive) {
                isCountdownActive = false
                onStateChange(VoiceState.SENDING)
                onFinalSend(currentTranscript)
            }
        }
    }

    fun sendImmediately() {
        val textToSend = currentTranscript.trim()
        cancelTimersOnly()
        isListeningActive = false
        isCountdownActive = false
        try {
            speechRecognizer?.setRecognitionListener(null)
            speechRecognizer?.cancel()
        } catch (_: Exception) {}

        if (textToSend.isBlank()) {
            onStateChange(VoiceState.IDLE)
            return
        }
        onStateChange(VoiceState.SENDING)
        onFinalSend(textToSend)
    }

    fun cancelCountdown() {
        cancelTimersOnly()
        isListeningActive = false
        isCountdownActive = false
        try {
            speechRecognizer?.setRecognitionListener(null)
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
        currentTranscript = ""
        playBeep(ToneGenerator.TONE_PROP_NACK)
        onStateChange(VoiceState.IDLE)
        onTranscriptUpdate("")
    }

    private fun cancelTimersOnly() {
        countdownJob?.cancel()
        countdownJob = null
        silenceRunnable?.let { handler.removeCallbacks(it) }
        silenceRunnable = null
    }

    fun destroy() {
        cancelTimersOnly()
        isListeningActive = false
        isCountdownActive = false
        try {
            speechRecognizer?.setRecognitionListener(null)
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        speechRecognizer = null
        toneGenerator?.release()
        toneGenerator = null
    }

    private fun playBeep(tone: Int) {
        if (!playSpeechTones) return
        try {
            toneGenerator?.startTone(tone, 150)
        } catch (_: Exception) {}
    }
}
