package com.drivenote.auto.shizuku

import android.util.Log
import androidx.annotation.Keep
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged shell process (UID 2000) to turn phone GPS ON
 * without needing root access. Strictly one-way enable only.
 */
@Keep
class GpsControlUserService : IGpsControlService.Stub() {

    override fun enableGps(): Boolean {
        var succeeded = false

        // Primary method for Android 11+: direct LocationManagerService shell command
        try {
            val process = ProcessBuilder("cmd", "location", "set-location-enabled", "true")
                .redirectErrorStream(true)
                .start()
            val exitCode = process.waitFor()
            if (exitCode == 0) {
                succeeded = true
            }
        } catch (e: Exception) {
            Log.w(TAG, "cmd location failed: ${e.message}")
        }

        // Secondary method for older / custom OEM ROMs
        if (!succeeded) {
            try {
                val process = ProcessBuilder("settings", "put", "secure", "location_mode", "3")
                    .redirectErrorStream(true)
                    .start()
                if (process.waitFor() == 0) {
                    succeeded = true
                }
            } catch (e: Exception) {
                Log.w(TAG, "settings put location_mode failed: ${e.message}")
            }
        }

        // Best-effort grant WRITE_SECURE_SETTINGS so future enables can work even if Shizuku stops
        try {
            ProcessBuilder(
                "pm",
                "grant",
                "com.drivenote.auto",
                "android.permission.WRITE_SECURE_SETTINGS"
            ).redirectErrorStream(true).start().waitFor()
        } catch (_: Exception) {
            // Non-fatal
        }

        return succeeded
    }

    override fun destroy() {
        exitProcess(0)
    }

    companion object {
        private const val TAG = "GpsControlUserService"
    }
}
