package com.drivenote.auto.messaging

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.drivenote.auto.R
import com.drivenote.auto.model.NoteItem
import java.util.UUID

object AndroidAutoMessagingService {
    const val CHANNEL_ID = "drivenote_auto_messaging_v2"
    const val NOTIFICATION_ID = 1001
    const val KEY_TEXT_REPLY = "key_voice_reply"
    const val EXTRA_PROMPT_ID = "extra_prompt_id"
    const val ACTION_VOICE_REPLY = "com.drivenote.auto.ACTION_VOICE_REPLY"
    const val ACTION_MARK_READ = "com.drivenote.auto.ACTION_MARK_READ"

    private var requestCodeSeq = 1000

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            // Silent channel for background drawer presence while connected to Android Auto
            val silentChannel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notification_channel_desc)
                enableVibration(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(silentChannel)
        }
    }

    fun cancelNotification(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(NOTIFICATION_ID)
    }

    /**
     * Publishes a silent Android Auto voice-input prompt notification so the driver
     * can trigger RemoteInput voice dictation from Android Auto's notifications/messages drawer.
     */
    fun postDrivingPromptNotification(
        context: Context,
        allNotes: List<NoteItem>
    ): Boolean {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val now = System.currentTimeMillis()
        val promptId = UUID.randomUUID().toString()
        val replyReqCode = synchronized(this) { ++requestCodeSeq }
        val readReqCode = synchronized(this) { ++requestCodeSeq }

        val userPerson = Person.Builder()
            .setName("Me")
            .setKey("user_me")
            .build()

        val assistantPerson = Person.Builder()
            .setName("DriveNote")
            .setKey("drivenote_bot")
            .setBot(true)
            .build()

        val messageBody = "Ready to capture note. Reply by voice to email yourself."

        val messagingStyle = NotificationCompat.MessagingStyle(userPerson)
            .setConversationTitle("Driving Notes to Self")
            .setGroupConversation(false)

        messagingStyle.addMessage(
            NotificationCompat.MessagingStyle.Message(
                messageBody,
                now,
                assistantPerson
            )
        )

        val remoteInput = RemoteInput.Builder(KEY_TEXT_REPLY)
            .setLabel("Speak note to email yourself...")
            .build()

        val replyIntent = Intent(context, VoiceReplyReceiver::class.java).apply {
            action = ACTION_VOICE_REPLY
            `package` = context.packageName
            putExtra(EXTRA_PROMPT_ID, promptId)
        }
        val replyPendingIntent = PendingIntent.getBroadcast(
            context,
            replyReqCode,
            replyIntent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_MUTABLE
        )

        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notification,
            context.getString(R.string.reply_by_voice),
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()

        val markReadIntent = Intent(context, MarkAsReadReceiver::class.java).apply {
            action = ACTION_MARK_READ
            `package` = context.packageName
        }
        val markReadPendingIntent = PendingIntent.getBroadcast(
            context,
            readReqCode,
            markReadIntent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val markReadAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notification,
            context.getString(R.string.mark_as_read),
            markReadPendingIntent
        )
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()

        val emeraldColor = ContextCompat.getColor(context, R.color.emerald_500)

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("DriveNote: Note to Self")
            .setContentText(messageBody)
            .setStyle(messagingStyle)
            .addAction(replyAction)
            .addAction(markReadAction)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setWhen(now)
            .setAutoCancel(false)
            .setColor(emeraldColor)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setOnlyAlertOnce(true)

        return try {
            manager.notify(NOTIFICATION_ID, builder.build())
            true
        } catch (_: SecurityException) {
            false
        }
    }
}
