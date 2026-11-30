package com.drivenote.auto.model

enum class DeliveryMode {
    SMTP,
    MAILTO,
    NONE
}

data class NoteItem(
    val id: String = System.currentTimeMillis().toString(),
    val text: String,
    val subject: String,
    val recipient: String,
    val timestamp: String,
    val status: String = "sent", // "sent", "saved", "sending", or "failed"
    val source: String = "voice",
    val errorMessage: String? = null
)

data class SmtpSettings(
    val host: String = "smtp.gmail.com",
    val port: Int = 465,
    val user: String = "",
    val pass: String = "",
    val enabled: Boolean = true
)

data class AppSettings(
    val recipientEmail: String = "",
    val subjectPrefix: String = "[Note to Self]",
    val countdownSeconds: Int = 4,
    val audioFeedbackEnabled: Boolean = true,
    val voiceFeedbackEnabled: Boolean = true,
    val deliveryMode: DeliveryMode = DeliveryMode.SMTP,
    val useNativeMailto: Boolean = false,
    val smtp: SmtpSettings = SmtpSettings()
)
