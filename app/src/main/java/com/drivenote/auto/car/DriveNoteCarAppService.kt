package com.drivenote.auto.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

/**
 * Android Auto Official Car App Service.
 * Allows DriveNote to run natively on the car's head unit screen.
 */
class DriveNoteCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator {
        // Allows connection from Android Auto host and Desktop Head Unit (DHU)
        return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    }

    override fun onCreateSession(): Session {
        return DriveNoteCarSession()
    }
}
