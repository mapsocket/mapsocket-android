package com.mapsocket.internal

import com.mapsocket.LocationFix
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

internal enum class SkipReason(val message: String) {
    TOO_OLD("The location fix is more than 2 minutes old."),
    TOO_INACCURATE("The location fix is less accurate than 1,000 m."),
    STATIONARY("Stationary: a stopped location was already sent from here."),
}

/** The spec's skip rules: never send a fix older than 2 minutes or less accurate than 1,000 m. */
internal object TrackRules {
    const val MAX_AGE_MILLIS: Long = 2 * 60 * 1000
    const val MAX_ACCURACY_METERS: Double = 1000.0

    fun skipReason(fix: LocationFix, nowMillis: Long): SkipReason? = when {
        nowMillis - fix.recordedAtMillis > MAX_AGE_MILLIS -> SkipReason.TOO_OLD
        fix.accuracy != null && fix.accuracy > MAX_ACCURACY_METERS -> SkipReason.TOO_INACCURATE
        else -> null
    }
}

/** Where the device has been sitting, and since when. Persisted so it survives process death. */
internal data class StationaryState(
    val latitude: Double,
    val longitude: Double,
    val sinceMillis: Long,
    /** A `stopped=true` location from this anchor has been sent (or queued). */
    val stoppedSent: Boolean = false,
)

/**
 * Stationary detection. The first fix sets an anchor. A later fix within [radiusMeters] of it (or within its own
 * accuracy, capped at [maxAccuracyRadiusMeters]) and not moving faster than [movingSpeedMps] keeps the anchor; once
 * the device has stayed for [durationMillis] it is stopped. Anything else moves the anchor to the new fix.
 */
internal class StationaryDetector(
    private val radiusMeters: Double = 75.0,
    private val maxAccuracyRadiusMeters: Double = 200.0,
    private val durationMillis: Long = 3 * 60 * 1000,
    private val movingSpeedMps: Double = 1.0,
) {
    data class Result(val state: StationaryState, val stopped: Boolean, val newAnchor: Boolean)

    fun update(previous: StationaryState?, fix: LocationFix): Result {
        if (previous == null) return reset(fix)
        val threshold = max(radiusMeters, min(fix.accuracy ?: 0.0, maxAccuracyRadiusMeters))
        val distance = distanceMeters(previous.latitude, previous.longitude, fix.latitude, fix.longitude)
        val moving = (fix.speed ?: 0.0) >= movingSpeedMps
        if (distance > threshold || moving || fix.recordedAtMillis < previous.sinceMillis) return reset(fix)
        val stopped = fix.recordedAtMillis - previous.sinceMillis >= durationMillis
        return Result(previous, stopped, newAnchor = false)
    }

    private fun reset(fix: LocationFix) =
        Result(StationaryState(fix.latitude, fix.longitude, fix.recordedAtMillis), stopped = false, newAnchor = true)

    companion object {
        /** Haversine distance in meters. */
        fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
            val r = 6_371_008.8
            val dLat = Math.toRadians(lat2 - lat1)
            val dLng = Math.toRadians(lng2 - lng1)
            val a = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).pow(2)
            return 2 * r * asin(sqrt(min(1.0, a)))
        }
    }
}

/** Android reports mock locations differently before and after API 31. */
internal object MockFlag {
    fun isMocked(sdkInt: Int, isMock: () -> Boolean, isFromMockProvider: () -> Boolean): Boolean =
        if (sdkInt >= 31) isMock() else isFromMockProvider()
}
