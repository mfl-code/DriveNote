package com.drivenote.auto.utilities

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.drivenote.auto.shizuku.GpsControlUserService
import com.drivenote.auto.shizuku.IGpsControlService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import kotlin.coroutines.resume

sealed class GpsEnableResult {
    data object AlreadyEnabled : GpsEnableResult()
    data class EnabledSilently(val method: String) : GpsEnableResult()
    data class OpenedLocationSettings(val note: String) : GpsEnableResult()
    data class Failed(val message: String) : GpsEnableResult()
}

object PhoneGpsController {
    private const val TAG = "PhoneGpsController"

    fun isGpsEnabled(context: Context): Boolean {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            locationManager.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    fun isShizukuAvailable(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasShizukuPermission(): Boolean {
        return try {
            isShizukuAvailable() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun hasWriteSecureSettings(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun readinessSummary(context: Context): String {
        return when {
            hasShizukuPermission() -> "Shizuku ready (silent enable)"
            hasWriteSecureSettings(context) -> "ADB permission ready"
            isShizukuAvailable() -> "Shizuku running (authorize in phone Settings)"
            else -> "Opens Location Settings if off"
        }
    }

    /**
     * One-way GPS enable only. Never turns GPS off.
     * 1. Checks if GPS is already enabled.
     * 2. Tries Shizuku Binder (ILocationManager) and Shizuku UserService (cmd location).
     * 3. Tries WRITE_SECURE_SETTINGS if granted via ADB.
     * 4. Falls back to opening the phone's Location Settings screen.
     */
    suspend fun enableGps(context: Context): GpsEnableResult = withContext(Dispatchers.IO) {
        if (isGpsEnabled(context)) {
            return@withContext GpsEnableResult.AlreadyEnabled
        }

        // Tier 1: Shizuku privileged execution
        if (hasShizukuPermission()) {
            // Tier 1a: Direct Binder call via ShizukuBinderWrapper on system "location" service
            if (tryEnableViaShizukuBinder()) {
                delay(250L)
                if (isGpsEnabled(context)) {
                    return@withContext GpsEnableResult.EnabledSilently("Shizuku")
                }
            }

            // Tier 1b: Shizuku UserService running `cmd location set-location-enabled true`
            if (tryEnableViaShizukuUserService(context)) {
                delay(300L)
                if (isGpsEnabled(context)) {
                    return@withContext GpsEnableResult.EnabledSilently("Shizuku Service")
                }
            }
        }

        // Tier 2: WRITE_SECURE_SETTINGS (if granted via ADB or previous Shizuku run)
        if (hasWriteSecureSettings(context)) {
            if (tryEnableViaSecureSettings(context)) {
                delay(250L)
                if (isGpsEnabled(context)) {
                    return@withContext GpsEnableResult.EnabledSilently("Secure Settings")
                }
            }
        }

        // Tier 3: Open phone Location Settings screen
        return@withContext withContext(Dispatchers.Main) {
            try {
                val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                val hint = if (isShizukuAvailable() && !hasShizukuPermission()) {
                    "Opened phone Location Settings. Authorize Shizuku in phone DriveNote Settings for silent 1-tap enable."
                } else {
                    "Opened phone Location Settings to turn GPS on."
                }
                GpsEnableResult.OpenedLocationSettings(hint)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to open Location Settings: ${e.message}")
                GpsEnableResult.Failed(
                    "Android blocked opening Settings while driving. Start Shizuku & authorize it in DriveNote phone Settings."
                )
            }
        }
    }

    private fun tryEnableViaShizukuBinder(): Boolean {
        return try {
            val rawBinder = SystemServiceHelper.getSystemService("location") ?: return false
            val wrappedBinder = ShizukuBinderWrapper(rawBinder)
            val stubClass = Class.forName("android.location.ILocationManager\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val locationService = asInterface.invoke(null, wrappedBinder) ?: return false

            val userId = Process.myUserHandle().hashCode().let {
                try {
                    val userHandleClass = Class.forName("android.os.UserHandle")
                    val myUserIdMethod = userHandleClass.getMethod("myUserId")
                    myUserIdMethod.invoke(null) as? Int ?: 0
                } catch (_: Exception) {
                    0
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val method = locationService.javaClass.getMethod(
                    "setLocationEnabledForUser",
                    Boolean::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                method.invoke(locationService, true, userId)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku binder ILocationManager call failed: ${e.message}")
            false
        }
    }

    private suspend fun tryEnableViaShizukuUserService(context: Context): Boolean {
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, GpsControlUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("gps_control")
            .debuggable(false)
            .version(1)

        val result = withTimeoutOrNull(3500L) {
            suspendCancellableCoroutine { cont ->
                var resumed = false
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        val enabled = try {
                            val gpsService = IGpsControlService.Stub.asInterface(service)
                            gpsService?.enableGps() == true
                        } catch (e: Exception) {
                            Log.w(TAG, "UserService enableGps failed: ${e.message}")
                            false
                        } finally {
                            try {
                                Shizuku.unbindUserService(args, this, true)
                            } catch (_: Exception) {
                            }
                        }
                        if (!resumed && cont.isActive) {
                            resumed = true
                            cont.resume(enabled)
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        if (!resumed && cont.isActive) {
                            resumed = true
                            cont.resume(false)
                        }
                    }
                }

                try {
                    Shizuku.bindUserService(args, connection)
                } catch (e: Exception) {
                    Log.w(TAG, "Shizuku bindUserService error: ${e.message}")
                    if (!resumed && cont.isActive) {
                        resumed = true
                        cont.resume(false)
                    }
                }

                cont.invokeOnCancellation {
                    try {
                        Shizuku.unbindUserService(args, connection, true)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return result == true
    }

    @Suppress("DEPRECATION")
    private fun tryEnableViaSecureSettings(context: Context): Boolean {
        return try {
            Settings.Secure.putInt(
                context.contentResolver,
                Settings.Secure.LOCATION_MODE,
                Settings.Secure.LOCATION_MODE_HIGH_ACCURACY
            )
        } catch (e: Exception) {
            Log.w(TAG, "WRITE_SECURE_SETTINGS fallback failed: ${e.message}")
            false
        }
    }
}
