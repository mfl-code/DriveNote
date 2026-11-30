package com.drivenote.auto.messaging

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.RemoteInput
import com.drivenote.auto.DriveNoteApp
import com.drivenote.auto.mail.EmailSender
import com.drivenote.auto.model.DeliveryMode
import com.drivenote.auto.model.NoteItem
import com.drivenote.auto.speech.AudioChimePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VoiceReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AndroidAutoMessagingService.ACTION_VOICE_REPLY) return

        val bundle = RemoteInput.getResultsFromIntent(intent) ?: return
        val spokenText = bundle.getCharSequence(AndroidAutoMessagingService.KEY_TEXT_REPLY)
            ?.toString()
            ?.trim()
            ?: return

        if (spokenText.isBlank()) return

        val promptId = intent.getStringExtra(AndroidAutoMessagingService.EXTRA_PROMPT_ID)
        val now = System.currentTimeMillis()

        // Thread-safe deduplication so rapid system re-delivery or double-reply cannot send twice
        synchronized(dedupLock) {
            if (promptId != null && !processedPromptIds.add(promptId)) {
                Log.d("VoiceReplyReceiver", "Ignoring duplicate reply for promptId=$promptId")
                return
            }
            if (processedPromptIds.size > 50) {
                processedPromptIds.clear()
                if (promptId != null) processedPromptIds.add(promptId)
            }
            if (spokenText == lastReplyText && (now - lastReplyTimeMs) < 5000L) {
                Log.d("VoiceReplyReceiver", "Ignoring duplicate reply text within 5s window")
                return
            }
            lastReplyText = spokenText
            lastReplyTimeMs = now
        }

        Log.d("VoiceReplyReceiver", "Received voice note from Android Auto: $spokenText")

        val app = context.applicationContext as DriveNoteApp
        val settings = app.settings
        val subject = if (settings.subjectPrefix.isNotBlank()) {
            "${settings.subjectPrefix} $spokenText"
        } else {
            spokenText
        }

        val noteId = now.toString()
        val note = NoteItem(
            id = noteId,
            text = spokenText,
            subject = subject,
            recipient = settings.recipientEmail,
            timestamp = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()),
            status = "sending",
            source = "voice_android_auto"
        )

        app.addNote(note)

        // Immediately clear notification so Android Auto dismisses the reply UI once
        AndroidAutoMessagingService.cancelNotification(context)

        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val result = EmailSender.dispatchNoteEmail(
                    context = context,
                    settings = settings,
                    subject = subject,
                    body = "Captured via Android Auto voice messaging:\n\n$spokenText\n\nDestination: ${settings.recipientEmail}"
                )

                CoroutineScope(Dispatchers.Main).launch {
                    result.onSuccess {
                        val finalStatus = if (settings.deliveryMode == DeliveryMode.NONE) "saved" else "sent"
                        app.updateNoteStatus(noteId, finalStatus, null)
                        AudioChimePlayer.playSentChime(context, settings.audioFeedbackEnabled)
                    }.onFailure { err ->
                        Log.e("VoiceReplyReceiver", "Email dispatch failed: ${err.message}", err)
                        app.updateNoteStatus(noteId, "failed", err.message)
                        AudioChimePlayer.playErrorTone(context, settings.audioFeedbackEnabled)
                    }
                }

                // Refresh a silent drawer prompt only after dispatch settles cleanly
                if (app.isConnectedToCar && result.isSuccess) {
                    delay(1500L)
                    AndroidAutoMessagingService.postDrivingPromptNotification(context, app.notesHistory)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val dedupLock = Any()
        private val processedPromptIds = mutableSetOf<String>()
        private var lastReplyText: String = ""
        private var lastReplyTimeMs: Long = 0L
    }
}

class MarkAsReadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AndroidAutoMessagingService.cancelNotification(context)
        Log.d("MarkAsReadReceiver", "Android Auto conversation marked as read")
    }
}
