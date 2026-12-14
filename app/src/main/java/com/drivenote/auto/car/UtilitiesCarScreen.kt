package com.drivenote.auto.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.drivenote.auto.DriveNoteApp
import com.drivenote.auto.R
import com.drivenote.auto.mail.EmailSender
import com.drivenote.auto.model.DeliveryMode
import com.drivenote.auto.model.NoteItem
import com.drivenote.auto.speech.AudioChimePlayer
import com.drivenote.auto.utilities.CurrentLocationHelper
import com.drivenote.auto.utilities.GpsEnableResult
import com.drivenote.auto.utilities.PhoneGpsController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Driving utilities sub-screen on Android Auto.
 * Keeps row count constant (always 2 rows) so state updates count as quota-free refreshes.
 */
class UtilitiesCarScreen(
    carContext: CarContext,
    private val onUpdated: () -> Unit
) : Screen(carContext) {

    private val app: DriveNoteApp
        get() = carContext.applicationContext as DriveNoteApp

    private var isEnablingGps: Boolean = false
    private var gpsStatusOverride: String? = null

    private var isSendingLocation: Boolean = false
    private var locationStatusText: String? = null
    private var statusResetJob: Job? = null
    private var isDestroyed: Boolean = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                safeInvalidate()
            }

            override fun onDestroy(owner: LifecycleOwner) {
                isDestroyed = true
                statusResetJob?.cancel()
            }
        })
    }

    private fun safeInvalidate() {
        if (!isDestroyed) {
            invalidate()
        }
    }

    private fun handleTurnGpsOnClick() {
        if (isEnablingGps) return

        if (PhoneGpsController.isGpsEnabled(carContext)) {
            gpsStatusOverride = null
            CarToast.makeText(carContext, "Phone GPS is already ON", CarToast.LENGTH_SHORT).show()
            safeInvalidate()
            return
        }

        isEnablingGps = true
        gpsStatusOverride = "Turning phone GPS on..."
        safeInvalidate()

        CoroutineScope(Dispatchers.Main).launch {
            val result = PhoneGpsController.enableGps(carContext)
            if (isDestroyed) return@launch
            isEnablingGps = false

            when (result) {
                is GpsEnableResult.AlreadyEnabled -> {
                    gpsStatusOverride = null
                    CarToast.makeText(carContext, "Phone GPS is already ON", CarToast.LENGTH_SHORT).show()
                }
                is GpsEnableResult.EnabledSilently -> {
                    gpsStatusOverride = null
                    AudioChimePlayer.playSentChime(carContext, app.settings.audioFeedbackEnabled)
                    CarToast.makeText(
                        carContext,
                        "Phone GPS turned ON (${result.method})",
                        CarToast.LENGTH_SHORT
                    ).show()
                }
                is GpsEnableResult.OpenedLocationSettings -> {
                    gpsStatusOverride = result.note
                    CarToast.makeText(carContext, result.note, CarToast.LENGTH_LONG).show()
                }
                is GpsEnableResult.Failed -> {
                    gpsStatusOverride = result.message
                    AudioChimePlayer.playErrorTone(carContext, app.settings.audioFeedbackEnabled)
                    CarToast.makeText(carContext, result.message, CarToast.LENGTH_LONG).show()
                }
            }
            safeInvalidate()
        }
    }

    private fun handleEmailLocationClick() {
        if (isSendingLocation) return

        statusResetJob?.cancel()
        isSendingLocation = true
        locationStatusText = "Acquiring GPS location..."
        safeInvalidate()

        CoroutineScope(Dispatchers.Main).launch {
            val fixResult = CurrentLocationHelper.getCurrentLocationFix(carContext)
            if (isDestroyed) return@launch

            fixResult.onFailure { err ->
                isSendingLocation = false
                val errMsg = err.message ?: "Unable to read location"
                locationStatusText = errMsg
                AudioChimePlayer.playErrorTone(carContext, app.settings.audioFeedbackEnabled)
                CarToast.makeText(carContext, errMsg, CarToast.LENGTH_LONG).show()
                safeInvalidate()
            }.onSuccess { captured ->
                val settings = app.settings
                val baseSubject = "Location: ${captured.shortLabel()}"
                val subject = if (settings.subjectPrefix.isNotBlank()) {
                    "${settings.subjectPrefix} $baseSubject"
                } else {
                    baseSubject
                }

                val noteId = System.currentTimeMillis().toString()
                val note = NoteItem(
                    id = noteId,
                    text = "${captured.shortLabel()} (${captured.mapsUrl})",
                    subject = subject,
                    recipient = settings.recipientEmail,
                    timestamp = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()),
                    status = "sending",
                    source = "location_car"
                )
                app.addNote(note)
                locationStatusText = if (settings.deliveryMode == DeliveryMode.NONE) {
                    "Saving location locally..."
                } else {
                    "Sending location to ${settings.recipientEmail}..."
                }
                safeInvalidate()

                val dispatchResult = EmailSender.dispatchNoteEmail(
                    context = carContext,
                    settings = settings,
                    subject = subject,
                    body = captured.formatEmailBody()
                )
                if (isDestroyed) return@launch
                isSendingLocation = false

                dispatchResult.onSuccess {
                    val finalStatus = if (settings.deliveryMode == DeliveryMode.NONE) "saved" else "sent"
                    app.updateNoteStatus(noteId, finalStatus, null)
                    AudioChimePlayer.playSentChime(carContext, settings.audioFeedbackEnabled)
                    val doneMsg = if (settings.deliveryMode == DeliveryMode.NONE) {
                        "Location saved locally"
                    } else {
                        "Location sent to ${settings.recipientEmail}"
                    }
                    locationStatusText = "$doneMsg ✓"
                    CarToast.makeText(carContext, doneMsg, CarToast.LENGTH_SHORT).show()
                    onUpdated()
                    safeInvalidate()

                    statusResetJob = CoroutineScope(Dispatchers.Main).launch {
                        delay(3000L)
                        if (!isDestroyed && !isSendingLocation) {
                            locationStatusText = null
                            safeInvalidate()
                        }
                    }
                }.onFailure { err ->
                    val errText = err.message ?: "Email delivery failed"
                    app.updateNoteStatus(noteId, "failed", errText)
                    AudioChimePlayer.playErrorTone(carContext, settings.audioFeedbackEnabled)
                    locationStatusText = "Failed: $errText"
                    CarToast.makeText(carContext, "Failed: $errText", CarToast.LENGTH_LONG).show()
                    onUpdated()
                    safeInvalidate()
                }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val settings = app.settings
        val gpsEnabled = PhoneGpsController.isGpsEnabled(carContext)
        val hasLocationPerm = CurrentLocationHelper.hasLocationPermission(carContext)

        val gpsSubtitle = when {
            isEnablingGps -> "Turning phone GPS on..."
            gpsEnabled -> "GPS is ON"
            !gpsStatusOverride.isNullOrBlank() -> gpsStatusOverride!!
            else -> "GPS is OFF • Tap to turn on (${PhoneGpsController.readinessSummary(carContext)})"
        }

        val locationSubtitle = when {
            !locationStatusText.isNullOrBlank() -> locationStatusText!!
            !hasLocationPerm -> "Location permission needed (grant in phone Settings)"
            !gpsEnabled -> "GPS is OFF • Tap \"Turn Phone GPS On\" above first"
            settings.deliveryMode == DeliveryMode.NONE -> "Save GPS pin & Google Maps link locally"
            settings.recipientEmail.isBlank() -> "Set recipient email in phone Settings"
            else -> "Send GPS pin & Maps link to ${settings.recipientEmail}"
        }

        val itemList = ItemList.Builder()
            .addItem(
                Row.Builder()
                    .setTitle("Turn Phone GPS On")
                    .addText(gpsSubtitle)
                    .setImage(
                        CarIcon.Builder(
                            IconCompat.createWithResource(carContext, R.drawable.ic_gps)
                        ).build()
                    )
                    .setOnClickListener { handleTurnGpsOnClick() }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle("Email My Location")
                    .addText(locationSubtitle)
                    .setImage(
                        CarIcon.Builder(
                            IconCompat.createWithResource(carContext, R.drawable.ic_my_location)
                        ).build()
                    )
                    .setOnClickListener { handleEmailLocationClick() }
                    .build()
            )
            .build()

        return ListTemplate.Builder()
            .setTitle("Utilities")
            .setHeaderAction(Action.BACK)
            .setSingleList(itemList)
            .build()
    }
}
