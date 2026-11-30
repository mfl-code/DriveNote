package com.drivenote.auto

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.car.app.connection.CarConnection
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Observer
import com.drivenote.auto.messaging.AndroidAutoMessagingService
import com.drivenote.auto.model.AppSettings
import com.drivenote.auto.model.DeliveryMode
import com.drivenote.auto.model.NoteItem
import com.drivenote.auto.model.SmtpSettings

class DriveNoteApp : Application() {
    lateinit var prefs: SharedPreferences
    val notesHistory = mutableStateListOf<NoteItem>()
    var settings by mutableStateOf(AppSettings())
        private set
    var isConnectedToCar by mutableStateOf(false)
        private set

    private val carConnectionObserver = Observer<Int> { connectionType ->
        val connected = connectionType == CarConnection.CONNECTION_TYPE_PROJECTION ||
            connectionType == CarConnection.CONNECTION_TYPE_NATIVE
        isConnectedToCar = connected
        Log.d("DriveNoteApp", "CarConnection state changed: $connectionType (connected=$connected)")
        if (connected) {
            AndroidAutoMessagingService.postDrivingPromptNotification(this, notesHistory)
        } else {
            AndroidAutoMessagingService.cancelNotification(this)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = getSharedPreferences("drivenote_settings", Context.MODE_PRIVATE)
        loadSettings()

        // Create notification channel (silent, only shown while connected to Android Auto)
        AndroidAutoMessagingService.createNotificationChannel(this)

        try {
            CarConnection(this).type.observeForever(carConnectionObserver)
        } catch (e: Exception) {
            Log.w("DriveNoteApp", "CarConnection observer setup warning: ${e.message}")
        }
    }

    fun addNote(note: NoteItem) {
        notesHistory.add(0, note)
    }

    fun clearNotes() {
        notesHistory.clear()
    }

    fun updateNoteStatus(noteId: String, status: String, errorMessage: String? = null) {
        val index = notesHistory.indexOfFirst { it.id == noteId }
        if (index != -1) {
            notesHistory[index] = notesHistory[index].copy(
                status = status,
                errorMessage = errorMessage
            )
        }
    }

    fun updateSettings(newSettings: AppSettings) {
        settings = newSettings
        saveSettings()
    }

    private fun loadSettings() {
        val recipient = prefs.getString("recipient_email", "") ?: ""
        val prefix = prefs.getString("subject_prefix", "[Note to Self]") ?: "[Note to Self]"
        val countdown = prefs.getInt("countdown_seconds", 4)
        val audio = prefs.getBoolean("audio_feedback", true)
        val voice = prefs.getBoolean("voice_feedback", true)
        val mailto = prefs.getBoolean("use_native_mailto", false)

        val smtpHost = prefs.getString("smtp_host", "smtp.gmail.com") ?: "smtp.gmail.com"
        val smtpPort = prefs.getInt("smtp_port", 465)
        val smtpUser = prefs.getString("smtp_user", "") ?: ""
        val rawSmtpPass = prefs.getString("smtp_pass", "") ?: ""
        val smtpPass = if (
            smtpHost.contains("gmail", ignoreCase = true) &&
            rawSmtpPass.matches(Regex("^[a-z]{16}$"))
        ) {
            rawSmtpPass.chunked(4).joinToString(" ")
        } else {
            rawSmtpPass
        }
        val smtpEnabled = prefs.getBoolean("smtp_enabled", true)

        val savedMode = prefs.getString("delivery_mode", null)
        val deliveryMode = when (savedMode) {
            DeliveryMode.SMTP.name -> DeliveryMode.SMTP
            DeliveryMode.MAILTO.name -> DeliveryMode.MAILTO
            DeliveryMode.NONE.name -> DeliveryMode.NONE
            else -> when {
                mailto -> DeliveryMode.MAILTO
                smtpEnabled -> DeliveryMode.SMTP
                else -> DeliveryMode.NONE
            }
        }

        settings = AppSettings(
            recipientEmail = recipient,
            subjectPrefix = prefix,
            countdownSeconds = countdown,
            audioFeedbackEnabled = audio,
            voiceFeedbackEnabled = voice,
            deliveryMode = deliveryMode,
            useNativeMailto = deliveryMode == DeliveryMode.MAILTO,
            smtp = SmtpSettings(
                host = smtpHost,
                port = smtpPort,
                user = smtpUser,
                pass = smtpPass,
                enabled = deliveryMode == DeliveryMode.SMTP
            )
        )
    }

    private fun saveSettings() {
        prefs.edit().apply {
            putString("recipient_email", settings.recipientEmail)
            putString("subject_prefix", settings.subjectPrefix)
            putInt("countdown_seconds", settings.countdownSeconds)
            putBoolean("audio_feedback", settings.audioFeedbackEnabled)
            putBoolean("voice_feedback", settings.voiceFeedbackEnabled)
            putString("delivery_mode", settings.deliveryMode.name)
            putBoolean("use_native_mailto", settings.deliveryMode == DeliveryMode.MAILTO)

            putString("smtp_host", settings.smtp.host)
            putInt("smtp_port", settings.smtp.port)
            putString("smtp_user", settings.smtp.user)
            putString("smtp_pass", settings.smtp.pass)
            putBoolean("smtp_enabled", settings.deliveryMode == DeliveryMode.SMTP)
            apply()
        }
    }

    companion object {
        lateinit var instance: DriveNoteApp
            private set
    }
}
