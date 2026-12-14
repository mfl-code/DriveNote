package com.drivenote.auto.car

import android.Manifest
import android.content.pm.PackageManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.annotations.ExperimentalCarApi
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.messaging.model.CarMessage
import androidx.car.app.messaging.model.ConversationCallback
import androidx.car.app.messaging.model.ConversationItem
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarText
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.Template
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.drivenote.auto.DriveNoteApp
import com.drivenote.auto.R
import com.drivenote.auto.mail.EmailSender
import com.drivenote.auto.model.DeliveryMode
import com.drivenote.auto.model.NoteItem
import com.drivenote.auto.speech.AudioChimePlayer
import com.drivenote.auto.speech.VoiceSpeechManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Root car dashboard screen.
 * Uses a ListTemplate with:
 * 1) A ConversationItem ("DriveNote: Note to Self") for WhatsApp-style inline Play/Reply directly on the main screen.
 * 2) Constant action rows ("Dictate Voice Note" and "Type Note") plus "History" in the ActionStrip.
 * Keeping template title, section structure, ActionStrip, and Row strings constant ensures updates count
 * as free refreshes (Step 1 of 5), preventing driving-task quota lockouts.
 */
class DriveNoteCarScreen(carContext: CarContext) : Screen(carContext) {

    private val app: DriveNoteApp
        get() = carContext.applicationContext as DriveNoteApp

    private var isSending: Boolean = false
    private var statusMessage: String = ""
    private var errorMessage: String? = null
    private var resetJob: Job? = null
    private var isScreenDestroyed: Boolean = false

    private var hasUnreadPrompt: Boolean = true
    private var promptTimestamp: Long = System.currentTimeMillis()

    private var lastDispatchedText: String = ""
    private var lastDispatchedAtMs: Long = 0L

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                hasUnreadPrompt = true
                promptTimestamp = maxOf(promptTimestamp + 1L, System.currentTimeMillis())
                safeInvalidate()
            }

            override fun onDestroy(owner: LifecycleOwner) {
                isScreenDestroyed = true
                resetJob?.cancel()
            }
        })
    }

    private fun safeInvalidate() {
        if (!isScreenDestroyed) {
            invalidate()
        }
    }

    private fun bumpPromptTimestamp() {
        hasUnreadPrompt = true
        promptTimestamp = maxOf(promptTimestamp + 1L, System.currentTimeMillis())
    }

    private fun dispatchNote(text: String, source: String) {
        val cleanText = text.trim()
        if (cleanText.isBlank()) return

        val now = System.currentTimeMillis()
        if (isSending) return
        if (cleanText == lastDispatchedText && (now - lastDispatchedAtMs) < 4000L) return

        lastDispatchedText = cleanText
        lastDispatchedAtMs = now

        val settings = app.settings
        val subject = if (settings.subjectPrefix.isNotBlank()) {
            "${settings.subjectPrefix} $cleanText"
        } else {
            cleanText
        }

        val noteId = now.toString()
        val note = NoteItem(
            id = noteId,
            text = cleanText,
            subject = subject,
            recipient = settings.recipientEmail,
            timestamp = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()),
            status = "sending",
            source = source
        )
        resetJob?.cancel()
        app.addNote(note)
        isSending = true
        errorMessage = null
        statusMessage = if (settings.deliveryMode == DeliveryMode.NONE) {
            "Saving \"$cleanText\" locally..."
        } else {
            "Sending \"$cleanText\"..."
        }
        bumpPromptTimestamp()
        safeInvalidate()

        CoroutineScope(Dispatchers.IO).launch {
            val result = EmailSender.dispatchNoteEmail(
                context = carContext,
                settings = settings,
                subject = subject,
                body = "Captured via DriveNote Auto:\n\n$cleanText\n\nDestination: ${settings.recipientEmail}"
            )

            CoroutineScope(Dispatchers.Main).launch {
                isSending = false
                result.onSuccess {
                    errorMessage = null
                    statusMessage = "SENT ✓ $subject"
                    val finalStatus = if (settings.deliveryMode == DeliveryMode.NONE) "saved" else "sent"
                    app.updateNoteStatus(noteId, finalStatus, null)
                    AudioChimePlayer.playSentChime(carContext, settings.audioFeedbackEnabled)
                    val toastText = if (settings.deliveryMode == DeliveryMode.NONE) "Saved: $subject" else "Sent: $subject"
                    CarToast.makeText(carContext, toastText, CarToast.LENGTH_SHORT).show()
                    bumpPromptTimestamp()
                    safeInvalidate()

                    resetJob?.cancel()
                    resetJob = CoroutineScope(Dispatchers.Main).launch {
                        delay(2500L)
                        if (!isScreenDestroyed && !isSending) {
                            statusMessage = ""
                            bumpPromptTimestamp()
                            safeInvalidate()
                        }
                    }
                }.onFailure { err ->
                    val errText = err.message ?: "Email delivery failed"
                    statusMessage = ""
                    errorMessage = errText
                    app.updateNoteStatus(noteId, "failed", errText)
                    AudioChimePlayer.playErrorTone(carContext, settings.audioFeedbackEnabled)
                    CarToast.makeText(carContext, "Failed: $errText", CarToast.LENGTH_LONG).show()
                    bumpPromptTimestamp()
                    safeInvalidate()
                }
            }
        }
    }

    private fun openVoiceDictation() {
        val hasMicPermission = ContextCompat.checkSelfPermission(
            carContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPermission) {
            errorMessage = "Microphone permission needed. Open DriveNote on your phone once and grant Mic permission."
            CarToast.makeText(carContext, "Open DriveNote on phone to grant Microphone permission", CarToast.LENGTH_LONG).show()
            bumpPromptTimestamp()
            safeInvalidate()
            return
        }

        resetJob?.cancel()
        errorMessage = null
        statusMessage = ""

        screenManager.push(
            VoiceDictationCarScreen(
                carContext = carContext,
                onNoteReady = { text -> dispatchNote(text, "voice_car") }
            )
        )
    }

    @OptIn(ExperimentalCarApi::class)
    override fun onGetTemplate(): Template {
        val settings = app.settings
        val notes = app.notesHistory

        val selfPerson = Person.Builder()
            .setName("Me")
            .setKey("user_me")
            .build()

        val botPerson = Person.Builder()
            .setName("DriveNote")
            .setKey("drivenote_bot")
            .setBot(true)
            .build()

        val recentNotesOldestFirst = notes.take(3).reversed()
        val carMessages = mutableListOf<CarMessage>()
        var lastMsgTime = 0L

        recentNotesOldestFirst.forEachIndexed { index, note ->
            val fallbackTime = (promptTimestamp - (recentNotesOldestFirst.size - index) * 1000L).coerceAtLeast(1L)
            val parsedTime = note.id.toLongOrNull()
            val candidateTime = if (parsedTime != null && parsedTime < promptTimestamp) parsedTime else fallbackTime
            val msgTime = maxOf(lastMsgTime + 1L, candidateTime)
            lastMsgTime = msgTime
            carMessages.add(
                CarMessage.Builder()
                    .setSender(selfPerson)
                    .setBody(CarText.create(note.subject))
                    .setReceivedTimeEpochMillis(msgTime)
                    .setRead(true)
                    .build()
            )
        }

        val promptMsgTime = maxOf(lastMsgTime + 1L, promptTimestamp)

        val promptBody = when {
            !errorMessage.isNullOrBlank() -> "Error: $errorMessage • Tap Reply to try again"
            statusMessage.isNotBlank() -> "$statusMessage • Tap Reply for next note"
            settings.deliveryMode == DeliveryMode.NONE -> "Tap Reply to save a voice note locally"
            settings.recipientEmail.isBlank() -> "Set recipient email on phone, or tap Reply to capture note"
            else -> "Tap Reply to dictate a voice note to ${settings.recipientEmail}"
        }

        carMessages.add(
            CarMessage.Builder()
                .setSender(botPerson)
                .setBody(CarText.create(promptBody))
                .setReceivedTimeEpochMillis(promptMsgTime)
                .setRead(!hasUnreadPrompt)
                .build()
        )

        val conversationItem = ConversationItem.Builder()
            .setId("drivenote_self_thread")
            .setTitle(CarText.create("DriveNote: Note to Self"))
            .setIcon(
                CarIcon.Builder(
                    IconCompat.createWithResource(carContext, R.drawable.ic_notification)
                ).build()
            )
            .setSelf(selfPerson)
            .setGroupConversation(false)
            .setMessages(carMessages)
            .setConversationCallback(object : ConversationCallback {
                override fun onMarkAsRead() {
                    hasUnreadPrompt = false
                    safeInvalidate()
                }

                override fun onTextReply(replyText: String) {
                    bumpPromptTimestamp()
                    dispatchNote(replyText, "car_reply")
                }
            })
            .build()

        val conversationSection = SectionedItemList.create(
            ItemList.Builder()
                .addItem(conversationItem)
                .build(),
            "Voice Reply Notification"
        )

        val actionsListBuilder = ItemList.Builder()
            .addItem(
                Row.Builder()
                    .setTitle("Dictate Voice Note")
                    .addText("Record hands-free & auto-send")
                    .setImage(
                        CarIcon.Builder(
                            IconCompat.createWithResource(carContext, R.drawable.ic_mic)
                        ).build()
                    )
                    .setOnClickListener {
                        if (!isSending) {
                            openVoiceDictation()
                        }
                    }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle("Type Note")
                    .addText("Enter note using keyboard")
                    .setOnClickListener {
                        if (!isSending) {
                            screenManager.push(ParkedNoteInputScreen(carContext) { typedText ->
                                dispatchNote(typedText, "typed_car")
                            })
                        }
                    }
                    .build()
            )

        val actionsSection = SectionedItemList.create(
            actionsListBuilder.build(),
            "Capture Note"
        )

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("History")
                    .setOnClickListener {
                        screenManager.push(HistoryCarScreen(carContext) {
                            safeInvalidate()
                        })
                    }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setIcon(
                        CarIcon.Builder(
                            IconCompat.createWithResource(carContext, R.drawable.ic_utilities)
                        ).build()
                    )
                    .setOnClickListener {
                        screenManager.push(UtilitiesCarScreen(carContext) {
                            safeInvalidate()
                        })
                    }
                    .build()
            )
            .build()

        return ListTemplate.Builder()
            .setTitle("DriveNote Auto")
            .setHeaderAction(Action.APP_ICON)
            .setActionStrip(actionStrip)
            .addSectionedList(conversationSection)
            .addSectionedList(actionsSection)
            .build()
    }
}

/**
 * Dedicated Step-2 sub-screen for hands-free voice capture & countdown.
 * Automatically pops back to DriveNoteCarScreen (Step 1) when sending or cancelled,
 * preventing step quota exhaustion across unlimited messages while driving.
 */
class VoiceDictationCarScreen(
    carContext: CarContext,
    private val onNoteReady: (String) -> Unit
) : Screen(carContext) {

    private val app: DriveNoteApp
        get() = carContext.applicationContext as DriveNoteApp

    private var voiceState: VoiceSpeechManager.VoiceState = VoiceSpeechManager.VoiceState.LISTENING
    private var transcript: String = ""
    private var countdownValue: Int = app.settings.countdownSeconds
    private var lastTranscriptInvalidateMs: Long = 0L
    private var isDestroyed: Boolean = false
    private var hasFinished: Boolean = false

    private val speechManager = VoiceSpeechManager(
        context = carContext,
        getCountdownSeconds = { app.settings.countdownSeconds },
        playSpeechTones = false,
        onStateChange = { state ->
            voiceState = state
            when (state) {
                VoiceSpeechManager.VoiceState.IDLE,
                VoiceSpeechManager.VoiceState.ERROR -> {
                    // Nothing captured or user cancelled -> return cleanly to Step 1
                    finishAndPop(null)
                }
                else -> safeInvalidate()
            }
        },
        onTranscriptUpdate = { text ->
            transcript = text
            val now = System.currentTimeMillis()
            if (now - lastTranscriptInvalidateMs >= 800L || voiceState != VoiceSpeechManager.VoiceState.LISTENING) {
                lastTranscriptInvalidateMs = now
                safeInvalidate()
            }
        },
        onCountdownTick = { tick ->
            countdownValue = tick
            safeInvalidate()
        },
        onFinalSend = { text ->
            finishAndPop(text)
        }
    )

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                speechManager.startListening()
            }

            override fun onDestroy(owner: LifecycleOwner) {
                isDestroyed = true
                speechManager.destroy()
            }
        })
    }

    private fun safeInvalidate() {
        if (!isDestroyed && !hasFinished) {
            invalidate()
        }
    }

    private fun finishAndPop(textToSend: String?) {
        if (hasFinished) return
        hasFinished = true
        if (!isDestroyed) {
            screenManager.pop()
        }
        val clean = textToSend?.trim()
        if (!clean.isNullOrBlank()) {
            onNoteReady(clean)
        }
    }

    override fun onGetTemplate(): Template {
        val paneBuilder = Pane.Builder()

        val statusText = when (voiceState) {
            VoiceSpeechManager.VoiceState.COUNTDOWN -> "Auto-sending in ${countdownValue}s..."
            else -> "Listening... Speak your note"
        }

        val transcriptText = if (transcript.isNotBlank()) {
            "\"$transcript\""
        } else {
            "Spoken words become the email subject"
        }

        paneBuilder.addRow(
            Row.Builder()
                .setTitle("Voice Note")
                .addText(statusText)
                .build()
        )
        paneBuilder.addRow(
            Row.Builder()
                .setTitle("Transcript")
                .addText(transcriptText)
                .build()
        )

        // Keep Action buttons constant across listening and countdown
        paneBuilder.addAction(
            Action.Builder()
                .setTitle("Send Now")
                .setBackgroundColor(CarColor.GREEN)
                .setOnClickListener {
                    if (voiceState == VoiceSpeechManager.VoiceState.COUNTDOWN || transcript.isNotBlank()) {
                        speechManager.sendImmediately()
                    } else {
                        speechManager.stopListening()
                    }
                }
                .build()
        )
        paneBuilder.addAction(
            Action.Builder()
                .setTitle("Cancel")
                .setOnClickListener {
                    speechManager.cancelCountdown()
                }
                .build()
        )

        return PaneTemplate.Builder(paneBuilder.build())
            .setTitle("Record Voice Note")
            .setHeaderAction(Action.BACK)
            .build()
    }
}

/**
 * Sent Messages list screen on Android Auto with Clear List action.
 */
class HistoryCarScreen(
    carContext: CarContext,
    private val onUpdated: () -> Unit
) : Screen(carContext) {

    override fun onGetTemplate(): Template {
        val app = carContext.applicationContext as DriveNoteApp
        val notes = app.notesHistory

        val listBuilder = ItemList.Builder()
        if (notes.isEmpty()) {
            listBuilder.setNoItemsMessage("No notes sent yet")
        } else {
            val listLimit = try {
                carContext.getCarService(ConstraintManager::class.java)
                    .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
                    .coerceAtLeast(1)
            } catch (_: Exception) {
                6
            }
            notes.take(listLimit).forEach { note ->
                val statusLabel = when (note.status) {
                    "failed" -> "FAILED: ${note.errorMessage ?: "Error"}"
                    "sending" -> "Sending..."
                    "saved" -> "Saved Locally • ${note.timestamp}"
                    else -> "Delivered • ${note.timestamp}"
                }
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle(note.subject)
                        .addText(statusLabel)
                        .build()
                )
            }
        }

        val builder = ListTemplate.Builder()
            .setTitle("Sent Messages (${notes.size})")
            .setHeaderAction(Action.BACK)
            .setSingleList(listBuilder.build())

        if (notes.isNotEmpty()) {
            builder.setActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setTitle("Clear List")
                            .setOnClickListener {
                                app.clearNotes()
                                CarToast.makeText(carContext, "Messages list cleared", CarToast.LENGTH_SHORT).show()
                                onUpdated()
                                invalidate()
                            }
                            .build()
                    )
                    .build()
            )
        }

        return builder.build()
    }
}

/**
 * On-screen keyboard text note screen using SearchTemplate.
 * Pops back to DriveNoteCarScreen immediately upon submit to prevent duplicate sends.
 */
class ParkedNoteInputScreen(
    carContext: CarContext,
    private val onSubmitNote: (String) -> Unit
) : Screen(carContext) {

    private var currentText: String = ""
    @Volatile
    private var hasSubmitted: Boolean = false
    private val submitLock = Any()

    override fun onGetTemplate(): Template {
        val app = carContext.applicationContext as DriveNoteApp
        val settings = app.settings
        val listBuilder = ItemList.Builder()

        if (currentText.isNotBlank()) {
            val previewSubject = if (settings.subjectPrefix.isNotBlank()) {
                "${settings.subjectPrefix} $currentText"
            } else {
                currentText
            }
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("Send to ${settings.recipientEmail.ifBlank { "History" }}")
                    .addText("Subject: $previewSubject")
                    .setOnClickListener {
                        submitOnce(currentText)
                    }
                    .build()
            )
        } else {
            listBuilder.setNoItemsMessage("Type your note above")
        }

        val searchCallback = object : SearchTemplate.SearchCallback {
            override fun onSearchTextChanged(searchText: String) {
                currentText = searchText
                invalidate()
            }

            override fun onSearchSubmitted(searchText: String) {
                if (searchText.isNotBlank()) {
                    submitOnce(searchText)
                }
            }
        }

        return SearchTemplate.Builder(searchCallback)
            .setHeaderAction(Action.BACK)
            .setSearchHint("Type your note...")
            .setShowKeyboardByDefault(true)
            .setItemList(listBuilder.build())
            .build()
    }

    private fun submitOnce(text: String) {
        val cleanText = text.trim()
        if (cleanText.isBlank()) return

        synchronized(submitLock) {
            if (hasSubmitted) return
            hasSubmitted = true
        }

        // Pop SearchTemplate immediately so double-taps, duplicate keyboard submit callbacks,
        // and driving-lockout screens cannot occur while the email is sending.
        screenManager.pop()
        onSubmitNote(cleanText)
    }
}
