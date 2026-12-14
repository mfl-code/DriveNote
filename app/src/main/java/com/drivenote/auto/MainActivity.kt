package com.drivenote.auto

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.drivenote.auto.mail.EmailSender
import com.drivenote.auto.model.AppSettings
import com.drivenote.auto.model.DeliveryMode
import com.drivenote.auto.model.NoteItem
import com.drivenote.auto.speech.AudioChimePlayer
import com.drivenote.auto.speech.VoiceSpeechManager
import com.drivenote.auto.ui.theme.*
import com.drivenote.auto.utilities.CurrentLocationHelper
import com.drivenote.auto.utilities.GpsEnableResult
import com.drivenote.auto.utilities.PhoneGpsController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private lateinit var app: DriveNoteApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = applicationContext as DriveNoteApp

        setContent {
            DriveNoteTheme {
                MainAppScreen(app = app)
            }
        }
    }
}

@Composable
fun MainAppScreen(app: DriveNoteApp) {
    val context = LocalContext.current
    var selectedTab by remember { mutableStateOf(0) } // 0 = Voice/Type, 1 = History, 2 = Settings
    var voiceState by remember { mutableStateOf(VoiceSpeechManager.VoiceState.IDLE) }
    var transcript by remember { mutableStateOf("") }
    var countdownValue by remember { mutableStateOf(app.settings.countdownSeconds) }
    var statusMessage by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var resetJob by remember { mutableStateOf<Job?>(null) }
    var lastDispatchedText by remember { mutableStateOf("") }
    var lastDispatchedAtMs by remember { mutableStateOf(0L) }

    // Audio Permission Request
    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        hasAudioPermission = perms[Manifest.permission.RECORD_AUDIO] == true
    }

    LaunchedEffect(Unit) {
        if (!hasAudioPermission) {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.POST_NOTIFICATIONS
                )
            )
        }
    }

    fun dispatchNote(text: String, source: String) {
        val cleanText = text.trim()
        if (cleanText.isBlank()) return

        val now = System.currentTimeMillis()
        if (voiceState == VoiceSpeechManager.VoiceState.SENDING) return
        if (cleanText == lastDispatchedText && (now - lastDispatchedAtMs) < 4000L) return
        lastDispatchedText = cleanText
        lastDispatchedAtMs = now

        val currentSettings = app.settings
        val subject = if (currentSettings.subjectPrefix.isNotBlank()) {
            "${currentSettings.subjectPrefix} $cleanText"
        } else {
            cleanText
        }

        val noteId = now.toString()
        val note = NoteItem(
            id = noteId,
            text = cleanText,
            subject = subject,
            recipient = currentSettings.recipientEmail,
            timestamp = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()),
            status = "sending",
            source = source
        )
        resetJob?.cancel()
        app.addNote(note)
        voiceState = VoiceSpeechManager.VoiceState.SENDING
        errorMessage = null
        statusMessage = if (currentSettings.deliveryMode == DeliveryMode.NONE) {
            "Saving note locally..."
        } else {
            "Sending note to ${currentSettings.recipientEmail}..."
        }

        CoroutineScope(Dispatchers.IO).launch {
            val result = EmailSender.dispatchNoteEmail(
                context = context,
                settings = currentSettings,
                subject = subject,
                body = "Driving note:\n\n$cleanText\n\nSent to: ${currentSettings.recipientEmail}"
            )
            CoroutineScope(Dispatchers.Main).launch {
                result.onSuccess { msg ->
                    voiceState = VoiceSpeechManager.VoiceState.SUCCESS
                    errorMessage = null
                    statusMessage = msg
                    val finalStatus = if (currentSettings.deliveryMode == DeliveryMode.NONE) "saved" else "sent"
                    app.updateNoteStatus(noteId, finalStatus, null)
                    AudioChimePlayer.playSentChime(context, currentSettings.audioFeedbackEnabled)

                    // Briefly show SENT confirmation, then clear screen for the next message
                    resetJob?.cancel()
                    resetJob = CoroutineScope(Dispatchers.Main).launch {
                        delay(2200L)
                        if (voiceState == VoiceSpeechManager.VoiceState.SUCCESS) {
                            voiceState = VoiceSpeechManager.VoiceState.IDLE
                            transcript = ""
                            statusMessage = ""
                        }
                    }
                }.onFailure { err ->
                    val errText = err.message ?: "Unknown email delivery error"
                    voiceState = VoiceSpeechManager.VoiceState.ERROR
                    statusMessage = ""
                    errorMessage = errText
                    app.updateNoteStatus(noteId, "failed", errText)
                    AudioChimePlayer.playErrorTone(context, currentSettings.audioFeedbackEnabled)
                }
            }
        }
    }

    val speechManager = remember {
        VoiceSpeechManager(
            context = context,
            getCountdownSeconds = { app.settings.countdownSeconds },
            onStateChange = { state -> voiceState = state },
            onTranscriptUpdate = { text -> transcript = text },
            onCountdownTick = { tick -> countdownValue = tick },
            onFinalSend = { text -> dispatchNote(text, "voice_phone") }
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            speechManager.destroy()
        }
    }

    Scaffold(
        containerColor = DarkBackground,
        topBar = {
            TopAppBarAutomotive(
                recipientEmail = app.settings.recipientEmail,
                deliveryMode = app.settings.deliveryMode,
                onSettingsClick = { selectedTab = 2 }
            )
        },
        bottomBar = {
            BottomDockAutomotive(
                selectedTab = selectedTab,
                onSelectTab = { selectedTab = it },
                notesCount = app.notesHistory.size
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> VoiceMemoScreen(
                    voiceState = voiceState,
                    transcript = transcript,
                    countdown = countdownValue,
                    recipientEmail = app.settings.recipientEmail,
                    subjectPrefix = app.settings.subjectPrefix,
                    deliveryMode = app.settings.deliveryMode,
                    statusMessage = statusMessage,
                    errorMessage = errorMessage,
                    onMicClick = {
                        if (!hasAudioPermission) {
                            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                            return@VoiceMemoScreen
                        }
                        resetJob?.cancel()
                        errorMessage = null
                        statusMessage = ""
                        when (voiceState) {
                            VoiceSpeechManager.VoiceState.IDLE,
                            VoiceSpeechManager.VoiceState.SUCCESS,
                            VoiceSpeechManager.VoiceState.ERROR -> {
                                transcript = ""
                                speechManager.startListening()
                            }
                            VoiceSpeechManager.VoiceState.LISTENING -> speechManager.stopListening()
                            VoiceSpeechManager.VoiceState.COUNTDOWN -> speechManager.sendImmediately()
                            else -> {}
                        }
                    },
                    onCancelClick = { speechManager.cancelCountdown() },
                    onSendNowClick = { speechManager.sendImmediately() },
                    onSendTypedNote = { typedText ->
                        dispatchNote(typedText, "typed_phone")
                    },
                    onOpenSettings = { selectedTab = 2 }
                )
                1 -> HistoryNotesScreen(
                    notes = app.notesHistory,
                    onClearHistory = {
                        app.clearNotes()
                        Toast.makeText(context, "Messages list cleared", Toast.LENGTH_SHORT).show()
                    },
                    onResend = { note ->
                        app.updateNoteStatus(note.id, "sending", null)
                        CoroutineScope(Dispatchers.IO).launch {
                            val result = EmailSender.dispatchNoteEmail(
                                context = context,
                                settings = app.settings,
                                subject = note.subject,
                                body = note.text
                            )
                            CoroutineScope(Dispatchers.Main).launch {
                                result.onSuccess { msg ->
                                    val finalStatus = if (app.settings.deliveryMode == DeliveryMode.NONE) "saved" else "sent"
                                    app.updateNoteStatus(note.id, finalStatus, null)
                                    AudioChimePlayer.playSentChime(context, app.settings.audioFeedbackEnabled)
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    val errText = err.message ?: "Failed to resend"
                                    app.updateNoteStatus(note.id, "failed", errText)
                                    AudioChimePlayer.playErrorTone(context, app.settings.audioFeedbackEnabled)
                                    Toast.makeText(context, errText, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                )
                2 -> SettingsAutomotiveScreen(
                    settings = app.settings,
                    onSaveSettings = { newSettings ->
                        app.updateSettings(newSettings)
                        Toast.makeText(context, "Settings saved", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }
}

@Composable
fun TopAppBarAutomotive(
    recipientEmail: String,
    deliveryMode: DeliveryMode,
    onSettingsClick: () -> Unit
) {
    Surface(color = DarkBackground) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.DirectionsCar,
                    contentDescription = null,
                    tint = EmeraldPrimary,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "DriveNote Auto",
                    fontWeight = FontWeight.Bold,
                    fontSize = 17.sp,
                    color = TextPrimary
                )
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = CardBackground,
                modifier = Modifier.clickable { onSettingsClick() }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = when {
                            deliveryMode == DeliveryMode.NONE -> "Local Only (No Email)"
                            recipientEmail.isNotBlank() -> "→ $recipientEmail"
                            else -> "⚠️ Set Email"
                        },
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (deliveryMode == DeliveryMode.NONE || recipientEmail.isNotBlank()) EmeraldPrimary else AmberAccent
                    )
                }
            }
        }
    }
}

@Composable
fun BottomDockAutomotive(selectedTab: Int, onSelectTab: (Int) -> Unit, notesCount: Int) {
    Surface(
        color = CardBackground,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { onSelectTab(0) }) {
                Icon(
                    imageVector = Icons.Default.Mic,
                    contentDescription = "Voice Note",
                    tint = if (selectedTab == 0) EmeraldPrimary else TextSecondary,
                    modifier = Modifier.size(28.dp)
                )
            }
            IconButton(onClick = { onSelectTab(1) }) {
                BadgedBox(badge = {
                    if (notesCount > 0) {
                        Badge(containerColor = EmeraldPrimary) {
                            Text("$notesCount", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }
                }) {
                    Icon(
                        imageVector = Icons.Default.Inbox,
                        contentDescription = "Sent Notes",
                        tint = if (selectedTab == 1) EmeraldPrimary else TextSecondary,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
            IconButton(onClick = { onSelectTab(2) }) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Settings",
                    tint = if (selectedTab == 2) EmeraldPrimary else TextSecondary,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}

@Composable
fun VoiceMemoScreen(
    voiceState: VoiceSpeechManager.VoiceState,
    transcript: String,
    countdown: Int,
    recipientEmail: String,
    subjectPrefix: String,
    deliveryMode: DeliveryMode,
    statusMessage: String,
    errorMessage: String?,
    onMicClick: () -> Unit,
    onCancelClick: () -> Unit,
    onSendNowClick: () -> Unit,
    onSendTypedNote: (String) -> Unit,
    onOpenSettings: () -> Unit
) {
    var isTypingMode by remember { mutableStateOf(false) }
    var manualNoteText by remember { mutableStateOf("") }

    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(800),
            repeatMode = RepeatMode.Reverse
        ),
        label = "scale"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Top Mode Bar: Switch freely between Voice & Keyboard note entry anytime
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (isTypingMode) "TYPING MODE" else "VOICE MODE",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = EmeraldPrimary
            )

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = CardBackground,
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                modifier = Modifier.clickable { isTypingMode = !isTypingMode }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isTypingMode) Icons.Default.Mic else Icons.Default.Keyboard,
                        contentDescription = null,
                        tint = EmeraldPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isTypingMode) "Voice Mode" else "Type Note",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        if (isTypingMode) {
            // UNRESTRICTED KEYBOARD TYPING CARD
            Surface(
                color = CardBackground,
                shape = RoundedCornerShape(24.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Keyboard,
                            contentDescription = null,
                            tint = EmeraldPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Type Note",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (deliveryMode == DeliveryMode.NONE) {
                            "Type a note anytime (saved locally, email delivery set to None)."
                        } else {
                            "Type a note anytime. Your text becomes the email subject sent to ${recipientEmail.ifBlank { "your configured email" }}."
                        },
                        fontSize = 12.sp,
                        color = TextSecondary
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    OutlinedTextField(
                        value = manualNoteText,
                        onValueChange = { manualNoteText = it },
                        placeholder = { Text("e.g. Call accountant tomorrow morning...", color = TextMuted) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp),
                        maxLines = 4,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = EmeraldPrimary,
                            unfocusedBorderColor = CardBorder,
                            focusedContainerColor = DarkBackground,
                            unfocusedContainerColor = DarkBackground
                        )
                    )

                    if (manualNoteText.isNotBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Surface(
                            color = DarkBackground,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val previewSub = if (subjectPrefix.isNotBlank()) "$subjectPrefix ${manualNoteText.trim()}" else manualNoteText.trim()
                            Text(
                                text = "Subject: $previewSub",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = EmeraldPrimary,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                manualNoteText = ""
                                isTypingMode = false
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text("Cancel", color = TextSecondary)
                        }

                        Button(
                            onClick = {
                                if (manualNoteText.isNotBlank()) {
                                    onSendTypedNote(manualNoteText)
                                    manualNoteText = ""
                                    isTypingMode = false
                                }
                            },
                            enabled = manualNoteText.isNotBlank() && voiceState != VoiceSpeechManager.VoiceState.SENDING,
                            colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary),
                            modifier = Modifier.weight(1.4f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Default.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Send Note to Me", fontWeight = FontWeight.Bold, color = Color.White)
                        }
                    }
                }
            }
        } else {
            // GIANT CENTRAL MICROPHONE TOUCH TARGET
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(160.dp)
                    .scale(if (voiceState == VoiceSpeechManager.VoiceState.LISTENING) pulseScale else 1f)
                    .background(
                        color = when (voiceState) {
                            VoiceSpeechManager.VoiceState.LISTENING -> EmeraldPrimary
                            VoiceSpeechManager.VoiceState.COUNTDOWN -> AmberAccent
                            VoiceSpeechManager.VoiceState.SUCCESS -> EmeraldDark
                            VoiceSpeechManager.VoiceState.ERROR -> RedCancel
                            else -> CardBackground
                        },
                        shape = CircleShape
                    )
                    .border(
                        width = 3.dp,
                        color = when (voiceState) {
                            VoiceSpeechManager.VoiceState.LISTENING -> EmeraldDark
                            VoiceSpeechManager.VoiceState.COUNTDOWN -> Color.White
                            VoiceSpeechManager.VoiceState.ERROR -> Color.White
                            else -> CardBorder
                        },
                        shape = CircleShape
                    )
                    .clickable { onMicClick() }
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    when (voiceState) {
                        VoiceSpeechManager.VoiceState.COUNTDOWN -> {
                            Text(
                                text = "${countdown}s",
                                fontSize = 44.sp,
                                fontWeight = FontWeight.Black,
                                color = Color.White
                            )
                            Text(
                                text = "SEND NOW",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                        VoiceSpeechManager.VoiceState.SENDING -> {
                            CircularProgressIndicator(
                                color = EmeraldPrimary,
                                modifier = Modifier.size(44.dp)
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "SENDING",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Black,
                                color = Color.White
                            )
                        }
                        VoiceSpeechManager.VoiceState.ERROR -> {
                            Icon(
                                imageVector = Icons.Default.ErrorOutline,
                                contentDescription = "Error",
                                tint = Color.White,
                                modifier = Modifier.size(54.dp)
                            )
                            Text(
                                text = "FAILED",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Black,
                                color = Color.White
                            )
                        }
                        else -> {
                            Icon(
                                imageVector = if (voiceState == VoiceSpeechManager.VoiceState.SUCCESS) Icons.Default.Check else Icons.Default.Mic,
                                contentDescription = "Microphone",
                                tint = if (voiceState == VoiceSpeechManager.VoiceState.IDLE) EmeraldPrimary else Color.White,
                                modifier = Modifier.size(54.dp)
                            )
                            Text(
                                text = when (voiceState) {
                                    VoiceSpeechManager.VoiceState.LISTENING -> "LISTENING"
                                    VoiceSpeechManager.VoiceState.SUCCESS -> "SENT!"
                                    else -> "TAP TO SPEAK"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Black,
                                color = Color.White
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Card displaying transcribed text & subject preview
            Surface(
                color = CardBackground,
                shape = RoundedCornerShape(24.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "EMAIL SUBJECT PREVIEW",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextSecondary
                        )
                        Text(
                            text = when {
                                deliveryMode == DeliveryMode.NONE -> "Local Only (No Email)"
                                recipientEmail.isNotBlank() -> "To: $recipientEmail"
                                else -> "To: Set Email in Settings"
                            },
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = if (deliveryMode == DeliveryMode.NONE || recipientEmail.isNotBlank()) EmeraldPrimary else AmberAccent
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = if (transcript.isNotBlank()) "\"$transcript\"" else if (voiceState == VoiceSpeechManager.VoiceState.LISTENING) "Speak your note now..." else "Tap the mic and speak. Words become the email subject.",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (transcript.isNotBlank()) TextPrimary else TextMuted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (transcript.isNotBlank()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Surface(
                            color = DarkBackground,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Subject: ${if (subjectPrefix.isNotBlank()) "$subjectPrefix " else ""}$transcript",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = EmeraldPrimary,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }
            }

            // Cancel / Send Now Buttons during countdown
            AnimatedVisibility(visible = voiceState == VoiceSpeechManager.VoiceState.COUNTDOWN) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = onCancelClick,
                        colors = ButtonDefaults.buttonColors(containerColor = RedCancel),
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(Icons.Default.Close, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("CANCEL", fontWeight = FontWeight.Bold)
                    }

                    Button(
                        onClick = onSendNowClick,
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary),
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Icon(Icons.Default.Send, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("SEND NOW", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Visible Error Banner whenever email sending fails
        if (!errorMessage.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(14.dp))
            Surface(
                color = Color(0xFF450A0A),
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, RedCancel),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.ErrorOutline,
                            contentDescription = null,
                            tint = RedCancel,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Email Delivery Error",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFFCA5A5)
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = errorMessage,
                        fontSize = 12.sp,
                        color = Color(0xFFFECACA)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(
                        onClick = onOpenSettings,
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text("Check SMTP Settings →", color = EmeraldPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        } else if (statusMessage.isNotBlank()) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = statusMessage,
                fontSize = 12.sp,
                color = if (voiceState == VoiceSpeechManager.VoiceState.SUCCESS) EmeraldPrimary else TextSecondary,
                textAlign = TextAlign.Center
            )
        }

        Spacer(modifier = Modifier.weight(1f))
    }
}

@Composable
fun HistoryNotesScreen(
    notes: List<NoteItem>,
    onClearHistory: () -> Unit,
    onResend: (NoteItem) -> Unit
) {
    if (notes.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = "No driving notes sent yet.\nTap mic to dictate your first note.",
                textAlign = TextAlign.Center,
                color = TextSecondary
            )
        }
    } else {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header bar with Clear List button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Sent Messages (${notes.size})",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )

                OutlinedButton(
                    onClick = onClearHistory,
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "Clear list",
                        tint = RedCancel,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Clear List",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = RedCancel
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(notes, key = { it.id }) { note ->
                Surface(
                    color = CardBackground,
                    shape = RoundedCornerShape(18.dp),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        if (note.status == "failed") RedCancel else CardBorder
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${note.timestamp} → ${note.recipient}",
                                fontSize = 11.sp,
                                color = TextSecondary,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = when (note.status) {
                                    "failed" -> "Failed"
                                    "sending" -> "Sending..."
                                    "saved" -> "Saved Locally"
                                    else -> "Delivered"
                                },
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = when (note.status) {
                                    "failed" -> RedCancel
                                    "sending" -> AmberAccent
                                    else -> EmeraldPrimary
                                }
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = note.subject,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary
                        )

                        if (!note.errorMessage.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Error: ${note.errorMessage}",
                                fontSize = 12.sp,
                                color = Color(0xFFFCA5A5)
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = { onResend(note) }) {
                                Icon(Icons.Default.Refresh, contentDescription = null, tint = EmeraldPrimary)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Resend", color = EmeraldPrimary)
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
fun SettingsAutomotiveScreen(settings: AppSettings, onSaveSettings: (AppSettings) -> Unit) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    var recipient by remember { mutableStateOf(settings.recipientEmail) }
    var prefix by remember { mutableStateOf(settings.subjectPrefix) }
    var countdown by remember { mutableStateOf(settings.countdownSeconds) }
    var audioFeedback by remember { mutableStateOf(settings.audioFeedbackEnabled) }
    var deliveryMode by remember { mutableStateOf(settings.deliveryMode) }

    var smtpHost by remember { mutableStateOf(settings.smtp.host.ifBlank { "smtp.gmail.com" }) }
    var smtpPort by remember { mutableStateOf(settings.smtp.port.toString()) }
    var smtpUser by remember { mutableStateOf(settings.smtp.user.ifBlank { settings.recipientEmail }) }
    var smtpPass by remember { mutableStateOf(settings.smtp.pass) }
    var showPassword by remember { mutableStateOf(false) }

    var isTestingSmtp by remember { mutableStateOf(false) }
    var smtpTestSuccess by remember { mutableStateOf<String?>(null) }
    var smtpTestError by remember { mutableStateOf<String?>(null) }

    var hasLocationPermission by remember {
        mutableStateOf(CurrentLocationHelper.hasLocationPermission(context))
    }
    var isShizukuRunning by remember {
        mutableStateOf(PhoneGpsController.isShizukuAvailable())
    }
    var hasShizukuPerm by remember {
        mutableStateOf(PhoneGpsController.hasShizukuPermission())
    }
    var hasWriteSecure by remember {
        mutableStateOf(PhoneGpsController.hasWriteSecureSettings(context))
    }
    var isGpsOn by remember {
        mutableStateOf(PhoneGpsController.isGpsEnabled(context))
    }
    var isEnablingGps by remember { mutableStateOf(false) }
    var gpsActionMessage by remember { mutableStateOf<String?>(null) }

    fun refreshUtilityStates() {
        hasLocationPermission = CurrentLocationHelper.hasLocationPermission(context)
        isShizukuRunning = PhoneGpsController.isShizukuAvailable()
        hasShizukuPerm = PhoneGpsController.hasShizukuPermission()
        hasWriteSecure = PhoneGpsController.hasWriteSecureSettings(context)
        isGpsOn = PhoneGpsController.isGpsEnabled(context)
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshUtilityStates()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshUtilityStates()
            }
        }
        val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == 1001) {
                refreshUtilityStates()
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(context, "Shizuku authorized for GPS control", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val shizukuBinderListener = Shizuku.OnBinderReceivedListener {
            refreshUtilityStates()
        }
        val shizukuDeadListener = Shizuku.OnBinderDeadListener {
            refreshUtilityStates()
        }

        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermListener)
            Shizuku.addBinderReceivedListener(shizukuBinderListener)
            Shizuku.addBinderDeadListener(shizukuDeadListener)
        } catch (_: Throwable) {
        }

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            try {
                Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
                Shizuku.removeBinderReceivedListener(shizukuBinderListener)
                Shizuku.removeBinderDeadListener(shizukuDeadListener)
            } catch (_: Throwable) {
            }
        }
    }

    fun buildCurrentSettings(): AppSettings {
        return settings.copy(
            recipientEmail = recipient.trim(),
            subjectPrefix = prefix.trim(),
            countdownSeconds = countdown,
            audioFeedbackEnabled = audioFeedback,
            deliveryMode = deliveryMode,
            useNativeMailto = deliveryMode == DeliveryMode.MAILTO,
            smtp = settings.smtp.copy(
                host = smtpHost.trim().ifBlank { "smtp.gmail.com" },
                port = smtpPort.trim().toIntOrNull() ?: 465,
                user = smtpUser.trim().ifBlank { recipient.trim() },
                pass = smtpPass.trim(),
                enabled = deliveryMode == DeliveryMode.SMTP
            )
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Text("Android Auto Settings", fontWeight = FontWeight.Bold, fontSize = 22.sp, color = Color.White)
        }

        // Recipient Email Card
        item {
            Surface(
                color = CardBackground,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Recipient Email Destination", fontWeight = FontWeight.Bold, color = EmeraldPrimary)
                    Text("Notes can only be sent to you. Configured once here.", fontSize = 12.sp, color = TextSecondary)
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = recipient,
                        onValueChange = { recipient = it },
                        placeholder = { Text("your.email@gmail.com", color = TextMuted) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = EmeraldPrimary,
                            unfocusedBorderColor = CardBorder
                        )
                    )
                }
            }
        }

        // Email Delivery Method Radio Group (SMTP / mailto: / None)
        item {
            Surface(
                color = CardBackground,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Email Delivery Method", fontWeight = FontWeight.Bold, color = EmeraldPrimary)
                    Text("Choose how captured driving notes are delivered.", fontSize = 12.sp, color = TextSecondary)
                    Spacer(modifier = Modifier.height(10.dp))

                    // Option 1: Direct SMTP
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { deliveryMode = DeliveryMode.SMTP }
                            .padding(vertical = 6.dp)
                    ) {
                        RadioButton(
                            selected = deliveryMode == DeliveryMode.SMTP,
                            onClick = { deliveryMode = DeliveryMode.SMTP },
                            colors = RadioButtonDefaults.colors(selectedColor = EmeraldPrimary)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("SMTP (Automatic Gmail Dispatch)", fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = 14.sp)
                            Text("Sends emails silently in the background via Gmail SMTP.", fontSize = 11.sp, color = TextSecondary)
                        }
                    }

                    // Option 2: Native Mailto
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { deliveryMode = DeliveryMode.MAILTO }
                            .padding(vertical = 6.dp)
                    ) {
                        RadioButton(
                            selected = deliveryMode == DeliveryMode.MAILTO,
                            onClick = { deliveryMode = DeliveryMode.MAILTO },
                            colors = RadioButtonDefaults.colors(selectedColor = EmeraldPrimary)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("mailto: (Native Mail App)", fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = 14.sp)
                            Text("Opens your phone's email app with note pre-filled.", fontSize = 11.sp, color = TextSecondary)
                        }
                    }

                    // Option 3: None (Do Not Send Email)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { deliveryMode = DeliveryMode.NONE }
                            .padding(vertical = 6.dp)
                    ) {
                        RadioButton(
                            selected = deliveryMode == DeliveryMode.NONE,
                            onClick = { deliveryMode = DeliveryMode.NONE },
                            colors = RadioButtonDefaults.colors(selectedColor = EmeraldPrimary)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("None (Do Not Send Email)", fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = 14.sp)
                            Text("Saves notes in history with chime only; no email sent.", fontSize = 11.sp, color = TextSecondary)
                        }
                    }

                    // SMTP Configuration Panel (shown when SMTP radio option is selected)
                    AnimatedVisibility(visible = deliveryMode == DeliveryMode.SMTP) {
                        Column(modifier = Modifier.padding(top = 12.dp)) {
                            HorizontalDivider(color = CardBorder)
                            Spacer(modifier = Modifier.height(12.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Gmail SMTP Credentials", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 14.sp)
                                Surface(
                                    color = if (smtpPass.isNotBlank()) EmeraldContainer else Color(0xFF451A03),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = if (smtpPass.isNotBlank()) "Configured" else "Password Needed",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (smtpPass.isNotBlank()) EmeraldPrimary else AmberAccent,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            // Host & Port
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = smtpHost,
                                    onValueChange = { smtpHost = it },
                                    label = { Text("SMTP Host") },
                                    placeholder = { Text("smtp.gmail.com") },
                                    modifier = Modifier.weight(2f),
                                    singleLine = true,
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedTextColor = Color.White,
                                        unfocusedTextColor = Color.White,
                                        focusedBorderColor = EmeraldPrimary,
                                        unfocusedBorderColor = CardBorder
                                    )
                                )

                                OutlinedTextField(
                                    value = smtpPort,
                                    onValueChange = { smtpPort = it.filter { ch -> ch.isDigit() } },
                                    label = { Text("Port") },
                                    placeholder = { Text("465") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedTextColor = Color.White,
                                        unfocusedTextColor = Color.White,
                                        focusedBorderColor = EmeraldPrimary,
                                        unfocusedBorderColor = CardBorder
                                    )
                                )
                            }

                            // Quick Port Presets
                            Row(
                                modifier = Modifier.padding(top = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                TextButton(
                                    onClick = {
                                        smtpHost = "smtp.gmail.com"
                                        smtpPort = "465"
                                        if (smtpUser.isBlank()) smtpUser = recipient
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text("Gmail SSL (465)", fontSize = 11.sp, color = EmeraldPrimary)
                                }
                                TextButton(
                                    onClick = {
                                        smtpHost = "smtp.gmail.com"
                                        smtpPort = "587"
                                        if (smtpUser.isBlank()) smtpUser = recipient
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text("Gmail TLS (587)", fontSize = 11.sp, color = TextSecondary)
                                }
                            }

                            Spacer(modifier = Modifier.height(6.dp))

                            OutlinedTextField(
                                value = smtpUser,
                                onValueChange = { smtpUser = it },
                                label = { Text("Gmail Address (Sender)") },
                                placeholder = { Text("your.email@gmail.com", color = TextMuted) },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                    focusedBorderColor = EmeraldPrimary,
                                    unfocusedBorderColor = CardBorder
                                )
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            // 16-letter App Password HIDDEN by default
                            OutlinedTextField(
                                value = smtpPass,
                                onValueChange = { smtpPass = it },
                                label = { Text("16-char Google App Password") },
                                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                trailingIcon = {
                                    IconButton(onClick = { showPassword = !showPassword }) {
                                        Icon(
                                            imageVector = if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                            contentDescription = if (showPassword) "Hide password" else "Show password",
                                            tint = TextSecondary
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                    focusedBorderColor = EmeraldPrimary,
                                    unfocusedBorderColor = CardBorder
                                )
                            )

                            // Link to generate a 16-char Google App Password
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Requires 2-Step Verification",
                                    fontSize = 11.sp,
                                    color = TextSecondary
                                )
                                TextButton(
                                    onClick = {
                                        try {
                                            uriHandler.openUri("https://myaccount.google.com/apppasswords")
                                        } catch (_: Exception) {
                                            Toast.makeText(
                                                context,
                                                "Open https://myaccount.google.com/apppasswords in your browser",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.OpenInNew,
                                        contentDescription = null,
                                        tint = EmeraldPrimary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "Get App Password",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = EmeraldPrimary
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(6.dp))

                            // Test & Send Test Email Button
                            OutlinedButton(
                                onClick = {
                                    deliveryMode = DeliveryMode.SMTP
                                    val updated = buildCurrentSettings().copy(deliveryMode = DeliveryMode.SMTP)
                                    onSaveSettings(updated)

                                    isTestingSmtp = true
                                    smtpTestSuccess = null
                                    smtpTestError = null

                                    CoroutineScope(Dispatchers.IO).launch {
                                        val res = EmailSender.testSmtpAndSendSample(updated)
                                        CoroutineScope(Dispatchers.Main).launch {
                                            isTestingSmtp = false
                                            res.onSuccess { msg ->
                                                smtpTestSuccess = msg
                                                AudioChimePlayer.playSentChime(context, audioFeedback)
                                            }.onFailure { err ->
                                                smtpTestError = err.message ?: "SMTP connection failed"
                                                AudioChimePlayer.playErrorTone(context, audioFeedback)
                                            }
                                        }
                                    }
                                },
                                enabled = !isTestingSmtp,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                if (isTestingSmtp) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = EmeraldPrimary
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Testing SMTP & Sending Test Email...", color = TextPrimary, fontSize = 12.sp)
                                } else {
                                    Icon(Icons.Default.Refresh, contentDescription = null, tint = EmeraldPrimary, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Test SMTP & Send Test Email", color = EmeraldPrimary, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                                }
                            }

                            // Show Test Result or Exact SMTP Error
                            if (smtpTestSuccess != null) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Surface(
                                    color = EmeraldContainer,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "✓ $smtpTestSuccess",
                                        fontSize = 12.sp,
                                        color = Color(0xFFA7F3D0),
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }
                            }
                            if (smtpTestError != null) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Surface(
                                    color = Color(0xFF450A0A),
                                    shape = RoundedCornerShape(12.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, RedCancel),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "✕ $smtpTestError",
                                        fontSize = 12.sp,
                                        color = Color(0xFFFCA5A5),
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Subject Prefix Card
        item {
            Surface(
                color = CardBackground,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Email Subject Prefix", fontWeight = FontWeight.Bold, color = EmeraldPrimary)
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = prefix,
                        onValueChange = { prefix = it },
                        placeholder = { Text("[Note to Self]") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = EmeraldPrimary,
                            unfocusedBorderColor = CardBorder
                        )
                    )
                }
            }
        }

        // Audio Chime Confirmation Toggle
        item {
            Surface(
                color = CardBackground,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Audio Chime on Sent", fontWeight = FontWeight.Bold, color = Color.White)
                        Text("Plays a chime when your note is sent or saved.", fontSize = 12.sp, color = TextSecondary)
                    }
                    Switch(
                        checked = audioFeedback,
                        onCheckedChange = { audioFeedback = it },
                        colors = SwitchDefaults.colors(checkedThumbColor = EmeraldPrimary)
                    )
                }
            }
        }

        // Driving Utilities & Permissions Card
        item {
            Surface(
                color = CardBackground,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Driving Utilities & Permissions", fontWeight = FontWeight.Bold, color = EmeraldPrimary)
                    Text(
                        text = "One-time phone setup for the Android Auto Utilities screen (Turn Phone GPS On & Email My Location).",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    // Location Permission Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Location Permission", fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = 14.sp)
                            Text(
                                text = if (hasLocationPermission) "Granted (ready to email location)" else "Required to read GPS coordinates",
                                fontSize = 11.sp,
                                color = if (hasLocationPermission) EmeraldPrimary else AmberAccent
                            )
                        }
                        if (!hasLocationPermission) {
                            OutlinedButton(
                                onClick = {
                                    locationPermissionLauncher.launch(
                                        arrayOf(
                                            Manifest.permission.ACCESS_FINE_LOCATION,
                                            Manifest.permission.ACCESS_COARSE_LOCATION
                                        )
                                    )
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Grant", fontSize = 12.sp, color = EmeraldPrimary, fontWeight = FontWeight.Bold)
                            }
                        } else {
                            Surface(color = EmeraldContainer, shape = RoundedCornerShape(8.dp)) {
                                Text(
                                    text = "Granted",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = EmeraldPrimary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = CardBorder)
                    Spacer(modifier = Modifier.height(12.dp))

                    // Shizuku Silent GPS Authorization Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Silent GPS Enable (Shizuku)", fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = 14.sp)
                            Text(
                                text = when {
                                    hasShizukuPerm -> "Shizuku authorized (silent enable ready)"
                                    hasWriteSecure -> "ADB WRITE_SECURE_SETTINGS ready"
                                    isShizukuRunning -> "Shizuku running — tap Authorize"
                                    else -> "Start Shizuku for silent enable, or app opens Location Settings"
                                },
                                fontSize = 11.sp,
                                color = if (hasShizukuPerm || hasWriteSecure) EmeraldPrimary else TextSecondary
                            )
                        }
                        when {
                            hasShizukuPerm || hasWriteSecure -> {
                                Surface(color = EmeraldContainer, shape = RoundedCornerShape(8.dp)) {
                                    Text(
                                        text = "Ready",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = EmeraldPrimary,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                            isShizukuRunning -> {
                                OutlinedButton(
                                    onClick = {
                                        try {
                                            if (Shizuku.isPreV11()) {
                                                Toast.makeText(context, "Please update Shizuku", Toast.LENGTH_SHORT).show()
                                            } else {
                                                Shizuku.requestPermission(1001)
                                            }
                                        } catch (e: Exception) {
                                            Toast.makeText(context, "Shizuku error: ${e.message}", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text("Authorize", fontSize = 12.sp, color = EmeraldPrimary, fontWeight = FontWeight.Bold)
                                }
                            }
                            else -> {
                                OutlinedButton(
                                    onClick = { refreshUtilityStates() },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text("Recheck", fontSize = 12.sp, color = TextSecondary)
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = CardBorder)
                    Spacer(modifier = Modifier.height(12.dp))

                    // Current Phone GPS Status + One-Way Enable Test Button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Phone GPS Status", fontWeight = FontWeight.SemiBold, color = Color.White, fontSize = 14.sp)
                            Text(
                                text = if (isGpsOn) "GPS is currently ON" else "GPS is currently OFF",
                                fontSize = 11.sp,
                                color = if (isGpsOn) EmeraldPrimary else AmberAccent
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                if (isEnablingGps) return@OutlinedButton
                                if (PhoneGpsController.isGpsEnabled(context)) {
                                    refreshUtilityStates()
                                    gpsActionMessage = "Phone GPS is already ON."
                                    return@OutlinedButton
                                }
                                isEnablingGps = true
                                gpsActionMessage = null
                                CoroutineScope(Dispatchers.Main).launch {
                                    val result = PhoneGpsController.enableGps(context)
                                    isEnablingGps = false
                                    refreshUtilityStates()
                                    gpsActionMessage = when (result) {
                                        is GpsEnableResult.AlreadyEnabled -> "Phone GPS is already ON."
                                        is GpsEnableResult.EnabledSilently -> "Phone GPS turned ON via ${result.method}."
                                        is GpsEnableResult.OpenedLocationSettings -> result.note
                                        is GpsEnableResult.Failed -> result.message
                                    }
                                }
                            },
                            enabled = !isEnablingGps,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = if (isEnablingGps) "Enabling..." else if (isGpsOn) "GPS is ON" else "Turn GPS On",
                                fontSize = 12.sp,
                                color = EmeraldPrimary,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (!gpsActionMessage.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Surface(
                            color = DarkBackground,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = gpsActionMessage!!,
                                fontSize = 11.sp,
                                color = TextSecondary,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }
            }
        }

        // Save Button
        item {
            Button(
                onClick = { onSaveSettings(buildCurrentSettings()) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary)
            ) {
                Text("Save Settings", fontWeight = FontWeight.Bold, color = Color.White)
            }
        }
    }
}
