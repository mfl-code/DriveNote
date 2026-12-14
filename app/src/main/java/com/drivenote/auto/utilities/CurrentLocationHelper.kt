package com.drivenote.auto.utilities

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

data class CapturedLocation(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float?,
    val addressLine: String?,
    val mapsUrl: String,
    val capturedAt: String
) {
    fun shortLabel(): String {
        return if (!addressLine.isNullOrBlank()) {
            addressLine
        } else {
            String.format(Locale.US, "%.5f, %.5f", latitude, longitude)
        }
    }

    fun formatEmailBody(): String {
        val coords = String.format(Locale.US, "%.6f, %.6f", latitude, longitude)
        return buildString {
            appendLine("Current location captured via DriveNote Auto:")
            appendLine()
            if (!addressLine.isNullOrBlank()) {
                appendLine("Address: $addressLine")
            }
            appendLine("Coordinates: $coords")
            if (accuracyMeters != null) {
                appendLine("Accuracy: ~${accuracyMeters.toInt()} m")
            }
            appendLine("Time: $capturedAt")
            appendLine()
            appendLine("Google Maps: $mapsUrl")
        }
    }
}

object CurrentLocationHelper {
    private const val TAG = "CurrentLocationHelper"
    private const val LOCATION_TIMEOUT_MS = 12_000L
    private const val GEOCODE_TIMEOUT_MS = 2_500L
    private const val RECENT_FALLBACK_AGE_MS = 3 * 60 * 1000L

    fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    @SuppressLint("MissingPermission")
    suspend fun getCurrentLocationFix(context: Context): Result<CapturedLocation> {
        if (!hasLocationPermission(context)) {
            return Result.failure(
                Exception("Location permission needed. Open DriveNote on your phone once and grant Location permission.")
            )
        }
        if (!PhoneGpsController.isGpsEnabled(context)) {
            return Result.failure(
                Exception("Phone GPS is currently OFF. Tap \"Turn Phone GPS On\" first.")
            )
        }

        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return Result.failure(Exception("Location service unavailable on this phone."))

        val provider = selectBestProvider(locationManager)
            ?: return Result.failure(Exception("No active location provider available. Turn Phone GPS On first."))

        val location = requestFreshLocation(context, locationManager, provider)
            ?: findRecentLastKnownLocation(locationManager)
            ?: return Result.failure(
                Exception("Could not acquire a GPS fix in time. Try again with a clear sky view.")
            )

        val address = resolveAddress(context, location.latitude, location.longitude)
        val mapsUrl = String.format(Locale.US, "https://maps.google.com/?q=%.6f,%.6f", location.latitude, location.longitude)
        val capturedAt = SimpleDateFormat("h:mm a, MMM d", Locale.getDefault()).format(Date())
        val accuracy = if (location.hasAccuracy()) location.accuracy else null

        return Result.success(
            CapturedLocation(
                latitude = location.latitude,
                longitude = location.longitude,
                accuracyMeters = accuracy,
                addressLine = address,
                mapsUrl = mapsUrl,
                capturedAt = capturedAt
            )
        )
    }

    private fun selectBestProvider(locationManager: LocationManager): String? {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        for (candidate in candidates) {
            try {
                if (locationManager.isProviderEnabled(candidate)) {
                    return candidate
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFreshLocation(
        context: Context,
        locationManager: LocationManager,
        provider: String
    ): Location? {
        return withTimeoutOrNull(LOCATION_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                var finished = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val cancellationSignal = CancellationSignal()
                    cont.invokeOnCancellation { cancellationSignal.cancel() }
                    try {
                        locationManager.getCurrentLocation(
                            provider,
                            cancellationSignal,
                            ContextCompat.getMainExecutor(context)
                        ) { loc ->
                            if (!finished && cont.isActive) {
                                finished = true
                                cont.resume(loc)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "getCurrentLocation failed: ${e.message}")
                        if (!finished && cont.isActive) {
                            finished = true
                            cont.resume(null)
                        }
                    }
                } else {
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            try {
                                locationManager.removeUpdates(this)
                            } catch (_: Exception) {
                            }
                            if (!finished && cont.isActive) {
                                finished = true
                                cont.resume(location)
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                        override fun onProviderEnabled(provider: String) {}
                        override fun onProviderDisabled(provider: String) {}
                    }
                    cont.invokeOnCancellation {
                        try {
                            locationManager.removeUpdates(listener)
                        } catch (_: Exception) {
                        }
                    }
                    try {
                        @Suppress("DEPRECATION")
                        locationManager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                    } catch (e: Exception) {
                        Log.w(TAG, "requestSingleUpdate failed: ${e.message}")
                        if (!finished && cont.isActive) {
                            finished = true
                            cont.resume(null)
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun findRecentLastKnownLocation(locationManager: LocationManager): Location? {
        val now = System.currentTimeMillis()
        val providers = listOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) LocationManager.FUSED_PROVIDER else null,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        )
        return providers.mapNotNull { provider ->
            try {
                locationManager.getLastKnownLocation(provider)
            } catch (_: Exception) {
                null
            }
        }.filter { loc ->
            (now - loc.time) <= RECENT_FALLBACK_AGE_MS
        }.maxByOrNull { it.time }
    }

    private suspend fun resolveAddress(context: Context, lat: Double, lon: Double): String? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context, Locale.getDefault())
        return withTimeoutOrNull(GEOCODE_TIMEOUT_MS) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine { cont ->
                    try {
                        geocoder.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (cont.isActive) {
                                    cont.resume(formatBestAddress(addresses.firstOrNull()))
                                }
                            }

                            override fun onError(errorMessage: String?) {
                                if (cont.isActive) {
                                    cont.resume(null)
                                }
                            }
                        })
                    } catch (_: Exception) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            } else {
                withContext(Dispatchers.IO) {
                    try {
                        @Suppress("DEPRECATION")
                        val addresses = geocoder.getFromLocation(lat, lon, 1)
                        formatBestAddress(addresses?.firstOrNull())
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        }
    }

    private fun formatBestAddress(address: Address?): String? {
        if (address == null) return null
        val line0 = address.getAddressLine(0)?.trim()
        if (!line0.isNullOrBlank()) return line0
        val parts = listOfNotNull(
            address.thoroughfare?.trim(),
            address.locality?.trim(),
            address.adminArea?.trim()
        ).filter { it.isNotBlank() }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }
}
