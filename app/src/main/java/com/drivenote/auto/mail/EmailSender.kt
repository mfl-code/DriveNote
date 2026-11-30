package com.drivenote.auto.mail

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.drivenote.auto.model.AppSettings
import com.drivenote.auto.model.DeliveryMode
import com.drivenote.auto.model.SmtpSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.UnknownHostException
import java.util.Date
import java.util.Properties
import javax.activation.CommandMap
import javax.activation.MailcapCommandMap
import javax.mail.AuthenticationFailedException
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

object EmailSender {
    private const val TAG = "DriveNoteEmailSender"

    private fun ensureAndroidMailcap() {
        try {
            val mc = CommandMap.getDefaultCommandMap() as? MailcapCommandMap
            if (mc != null) {
                mc.addMailcap("text/html;; x-java-content-handler=com.sun.mail.handlers.text_html")
                mc.addMailcap("text/xml;; x-java-content-handler=com.sun.mail.handlers.text_xml")
                mc.addMailcap("text/plain;; x-java-content-handler=com.sun.mail.handlers.text_plain")
                mc.addMailcap("multipart/*;; x-java-content-handler=com.sun.mail.handlers.multipart_mixed")
                mc.addMailcap("message/rfc822;; x-java-content-handler=com.sun.mail.handlers.message_rfc822")
                CommandMap.setDefaultCommandMap(mc)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Mailcap setup warning: ${e.message}")
        }
    }

    private fun buildSmtpProperties(smtp: SmtpSettings): Properties {
        val host = smtp.host.trim().ifBlank { "smtp.gmail.com" }
        val port = smtp.port
        return Properties().apply {
            put("mail.transport.protocol", "smtp")
            put("mail.smtp.host", host)
            put("mail.smtp.port", port.toString())
            put("mail.smtp.auth", "true")
            put("mail.smtp.connectiontimeout", "12000")
            put("mail.smtp.timeout", "12000")
            put("mail.smtp.writetimeout", "12000")

            if (port == 465) {
                put("mail.smtp.ssl.enable", "true")
                put("mail.smtp.ssl.checkserveridentity", "true")
                put("mail.smtp.socketFactory.port", "465")
                put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory")
                put("mail.smtp.socketFactory.fallback", "false")
            } else {
                put("mail.smtp.starttls.enable", "true")
                put("mail.smtp.starttls.required", "true")
                put("mail.smtp.ssl.trust", host)
            }
        }
    }

    private fun createAuthenticatedSession(smtp: SmtpSettings): Session {
        val cleanUser = smtp.user.trim()
        // Google App Passwords are displayed as 4 groups of 4 chars with spaces; strip spaces cleanly
        val cleanPass = smtp.pass.replace("\\s+".toRegex(), "")
        val props = buildSmtpProperties(smtp)

        return Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication {
                return PasswordAuthentication(cleanUser, cleanPass)
            }
        })
    }

    private fun formatDetailedSmtpError(e: Throwable): String {
        var root: Throwable = e
        while (root.cause != null && root.cause !== root) {
            root = root.cause!!
        }

        return when {
            e is AuthenticationFailedException || root is AuthenticationFailedException -> {
                "SMTP Authentication Failed: Check your Gmail address and 16-char Google App Password (ensure 2-Step Verification is enabled and you generated an App Password, not your regular Gmail password). Details: ${e.message ?: root.message}"
            }
            root is UnknownHostException -> {
                "Network/DNS Error: Cannot reach SMTP server (${root.message}). Check phone internet connection and SMTP host."
            }
            e is MessagingException -> {
                "SMTP Error (${root.javaClass.simpleName}): ${e.message ?: root.message ?: "Connection failed"}"
            }
            else -> {
                "Email Error (${e.javaClass.simpleName}): ${e.message ?: root.message ?: "Unknown error"}"
            }
        }
    }

    suspend fun testSmtpAndSendSample(settings: AppSettings): Result<String> = withContext(Dispatchers.IO) {
        val recipient = settings.recipientEmail.trim()
        if (recipient.isBlank()) {
            return@withContext Result.failure(Exception("Recipient email address is empty."))
        }
        val smtpUser = settings.smtp.user.trim().ifBlank { recipient }
        val cleanPass = settings.smtp.pass.replace("\\s+".toRegex(), "")

        if (settings.smtp.host.isBlank()) {
            return@withContext Result.failure(Exception("SMTP Host is empty (e.g., smtp.gmail.com)."))
        }
        if (cleanPass.isBlank()) {
            return@withContext Result.failure(Exception("16-char Google App Password is empty."))
        }

        val effectiveSmtp = settings.smtp.copy(user = smtpUser, pass = cleanPass)

        val prevClassLoader = Thread.currentThread().contextClassLoader
        try {
            Thread.currentThread().contextClassLoader = EmailSender::class.java.classLoader
            ensureAndroidMailcap()

            val session = createAuthenticatedSession(effectiveSmtp)
            val message = MimeMessage(session).apply {
                setFrom(InternetAddress(smtpUser, "DriveNote Auto"))
                setRecipients(Message.RecipientType.TO, InternetAddress.parse(recipient))
                setSubject("${settings.subjectPrefix} SMTP Test Connection Successful".trim(), "UTF-8")
                sentDate = Date()
                setText("Your DriveNote Auto app successfully connected to ${effectiveSmtp.host}:${effectiveSmtp.port} and delivered this test email.", "UTF-8")
            }

            Transport.send(message)
            Result.success("Connected & sent test email to $recipient via ${effectiveSmtp.host}:${effectiveSmtp.port}")
        } catch (e: Exception) {
            Log.e(TAG, "SMTP Test Error", e)
            Result.failure(Exception(formatDetailedSmtpError(e), e))
        } finally {
            Thread.currentThread().contextClassLoader = prevClassLoader
        }
    }

    suspend fun dispatchNoteEmail(
        context: Context,
        settings: AppSettings,
        subject: String,
        body: String
    ): Result<String> = withContext(Dispatchers.IO) {
        // Option 3: None (Local history only, do not send any email)
        if (settings.deliveryMode == DeliveryMode.NONE) {
            return@withContext Result.success("Saved locally (email delivery set to None)")
        }

        val recipient = settings.recipientEmail.trim()
        if (recipient.isBlank()) {
            return@withContext Result.failure(Exception("No destination email configured in Settings."))
        }

        // Option 1: Direct SMTP Hands-free Outbound Transmission
        if (settings.deliveryMode == DeliveryMode.SMTP) {
            val smtpUser = settings.smtp.user.trim().ifBlank { recipient }
            val cleanPass = settings.smtp.pass.replace("\\s+".toRegex(), "")

            if (smtpUser.isBlank() || cleanPass.isBlank()) {
                return@withContext Result.failure(
                    Exception("SMTP is selected, but Gmail Address or 16-char App Password is missing in Settings.")
                )
            }

            val prevClassLoader = Thread.currentThread().contextClassLoader
            try {
                Thread.currentThread().contextClassLoader = EmailSender::class.java.classLoader
                ensureAndroidMailcap()

                val effectiveSmtp = settings.smtp.copy(user = smtpUser, pass = cleanPass)
                val session = createAuthenticatedSession(effectiveSmtp)

                val message = MimeMessage(session).apply {
                    setFrom(InternetAddress(smtpUser, "DriveNote Auto"))
                    setRecipients(Message.RecipientType.TO, InternetAddress.parse(recipient))
                    setSubject(subject, "UTF-8")
                    sentDate = Date()
                    setText(body, "UTF-8")
                }

                Transport.send(message)
                Log.d(TAG, "Email successfully delivered via SMTP to $recipient")
                return@withContext Result.success("Delivered to $recipient")
            } catch (e: Exception) {
                Log.e(TAG, "SMTP Delivery Error: ${e.message}", e)
                val detailedMsg = formatDetailedSmtpError(e)
                return@withContext Result.failure(Exception(detailedMsg, e))
            } finally {
                Thread.currentThread().contextClassLoader = prevClassLoader
            }
        }

        // Option 2: Native Mail Client Intent (mailto:)
        return@withContext withContext(Dispatchers.Main) {
            try {
                val intent = Intent(Intent.ACTION_SENDTO).apply {
                    data = Uri.parse("mailto:${Uri.encode(recipient)}?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                Result.success("Opened in native mail app")
            } catch (e: Exception) {
                Log.e(TAG, "Mailto Intent failed: ${e.message}")
                Result.failure(Exception("Could not open native email app: ${e.message}"))
            }
        }
    }
}
