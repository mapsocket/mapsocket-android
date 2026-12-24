package com.mapsocket.internal

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import com.mapsocket.DesiredAccuracy
import com.mapsocket.LocationFix
import com.mapsocket.TrackingOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object AndroidLocation {

    /** Converts an OS fix, dating it from the monotonic clock (immune to wall-clock changes). */
    fun toFix(location: Location): LocationFix {
        val ageMillis = ((SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000).coerceAtLeast(0)
        return LocationFix(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracy = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
            recordedAtMillis = System.currentTimeMillis() - ageMillis,
            speed = FixSignals.speed(location.hasSpeed(), location.speed),
            mocked = isMocked(location),
            course = FixSignals.course(location.hasBearing(), location.bearing),
        )
    }

    @Suppress("DEPRECATION")
    fun isMocked(location: Location): Boolean = MockFlag.isMocked(
        Build.VERSION.SDK_INT,
        isMock = { if (Build.VERSION.SDK_INT >= 31) location.isMock else false },
        isFromMockProvider = { location.isFromMockProvider },
    )

    fun priority(accuracy: DesiredAccuracy): Int = when (accuracy) {
        DesiredAccuracy.HIGH -> Priority.PRIORITY_HIGH_ACCURACY
        DesiredAccuracy.MEDIUM -> Priority.PRIORITY_BALANCED_POWER_ACCURACY
        DesiredAccuracy.LOW -> Priority.PRIORITY_LOW_POWER
    }

    fun request(options: TrackingOptions): LocationRequest {
        val interval = options.desiredIntervalSeconds * 1000
        return LocationRequest.Builder(priority(options.desiredAccuracy), interval)
            .setMinUpdateIntervalMillis(interval / 2)
            .setMinUpdateDistanceMeters(options.distanceFilterMeters)
            .setWaitForAccurateLocation(false)
            .build()
    }

    fun client(context: Context): FusedLocationProviderClient = LocationServices.getFusedLocationProviderClient(context)

    /** A fresh fix, or the last known one when the OS can't produce one now. */
    @SuppressLint("MissingPermission") // callers check the permission first
    suspend fun currentLocation(context: Context, accuracy: DesiredAccuracy): Location? {
        val client = client(context)
        val cts = CancellationTokenSource()
        val fresh = try {
            client.getCurrentLocation(priority(accuracy), cts.token).await { cts.cancel() }
        } catch (e: SecurityException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return fresh ?: runCatching { client.lastLocation.await {} }.getOrNull()
    }

    fun updatesIntent(context: Context): PendingIntent {
        val intent = Intent(context, LocationUpdatesReceiver::class.java).setAction(LocationUpdatesReceiver.ACTION)
        // Fused location fills the intent's extras, so it must be mutable.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    @SuppressLint("MissingPermission") // callers check the permission first
    fun requestBackgroundUpdates(context: Context, options: TrackingOptions) {
        client(context).requestLocationUpdates(request(options), updatesIntent(context))
    }

    fun removeBackgroundUpdates(context: Context) {
        client(context).removeLocationUpdates(updatesIntent(context))
    }

    @SuppressLint("MissingPermission") // callers check the permission first
    fun requestCallbackUpdates(context: Context, options: TrackingOptions, callback: LocationCallback) {
        client(context).requestLocationUpdates(request(options), callback, Looper.getMainLooper())
    }

    fun isAppInForeground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }
}

internal suspend fun <T> Task<T>.await(onCancel: () -> Unit): T? = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { cont.resume(it) }
    addOnFailureListener { cont.resumeWithException(it) }
    addOnCanceledListener { cont.resume(null) }
    cont.invokeOnCancellation { onCancel() }
}
