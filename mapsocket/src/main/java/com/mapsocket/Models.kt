package com.mapsocket

import com.mapsocket.internal.JsonModels
import org.json.JSONObject

/** A latitude/longitude pair in WGS 84 degrees. */
public data class Coordinate(val latitude: Double, val longitude: Double)

/**
 * One location fix as the SDK sees it.
 *
 * @property accuracy horizontal accuracy in meters, when the OS reported one.
 * @property recordedAtMillis when the fix was taken (Unix epoch milliseconds).
 * @property speed meters per second, when the OS reported one.
 * @property mocked the OS flagged the fix as coming from a mock location provider.
 * @property course direction of travel in degrees from true north (0–360), when the OS reported a bearing.
 */
public data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Double? = null,
    val recordedAtMillis: Long,
    val speed: Double? = null,
    val mocked: Boolean = false,
    val course: Double? = null,
)

/** Every event type the API sends. [UNKNOWN] keeps the SDK working when the API adds a new one. */
public enum class GeoEventType(public val value: String) {
    ENTERED_GEOFENCE("user.entered_geofence"),
    EXITED_GEOFENCE("user.exited_geofence"),
    DWELLED_IN_GEOFENCE("user.dwelled_in_geofence"),
    ENTERED_PLACE("user.entered_place"),
    EXITED_PLACE("user.exited_place"),
    ENTERED_REGION_COUNTRY("user.entered_region_country"),
    EXITED_REGION_COUNTRY("user.exited_region_country"),
    ENTERED_REGION_STATE("user.entered_region_state"),
    EXITED_REGION_STATE("user.exited_region_state"),
    ENTERED_BEACON("user.entered_beacon"),
    EXITED_BEACON("user.exited_beacon"),
    STARTED_TRIP("user.started_trip"),
    UPDATED_TRIP("user.updated_trip"),
    APPROACHING_TRIP_DESTINATION("user.approaching_trip_destination"),
    ARRIVED_AT_TRIP_DESTINATION("user.arrived_at_trip_destination"),
    ARRIVED_AT_WRONG_TRIP_DESTINATION("user.arrived_at_wrong_trip_destination"),
    STOPPED_TRIP("user.stopped_trip"),
    UNKNOWN("unknown");

    public companion object {
        /** The type for an API string; [UNKNOWN] for one this SDK version doesn't know. */
        @JvmStatic
        public fun fromValue(value: String?): GeoEventType = entries.firstOrNull { it.value == value } ?: UNKNOWN
    }
}

/** The short form of a geofence that events and users carry. */
public data class GeofenceRef(
    val id: String,
    val tag: String,
    val externalId: String,
    val description: String,
    val metadata: Map<String, Any?> = emptyMap(),
)

/** A geofence. The GeoJSON geometry and every other field are in [rawJson]. */
public data class Geofence(
    val id: String,
    val type: String,
    val tag: String,
    val externalId: String,
    val description: String?,
    val metadata: Map<String, Any?>,
    val radius: Double?,
    val center: Coordinate?,
    val enabled: Boolean?,
    val dwellThresholdMinutes: Int?,
    val stopDetection: Boolean?,
    val currentlyOperating: Boolean?,
    val rawJson: String,
)

/** The short form of a place. */
public data class PlaceRef(
    val id: String?,
    val name: String?,
    val chain: Map<String, Any?>?,
    val categories: List<String>,
)

/** A country or state. [type] is `country` or `state`. */
public data class RegionRef(
    val type: String,
    val code: String,
    val name: String,
    val flag: String?,
    val allowed: Boolean?,
)

/** A geofencing event, such as entering a geofence or arriving at a trip destination. */
public data class GeoEvent(
    val id: String,
    val type: GeoEventType,
    /** The type string as the API sent it, useful when [type] is [GeoEventType.UNKNOWN]. */
    val rawType: String,
    val userId: String,
    val deviceId: String?,
    val geofence: GeofenceRef?,
    val place: PlaceRef?,
    val region: RegionRef?,
    val location: Coordinate?,
    val accuracy: Double?,
    /** 3 fully inside, 2 inside but the accuracy circle crosses the edge, 1 outside within accuracy. */
    val confidence: Int?,
    /** Dwell and exit events: minutes inside. */
    val duration: Double?,
    val currentlyOperating: Boolean?,
    val verification: String?,
    val createdAt: String,
    val actualCreatedAt: String?,
    val rawJson: String,
)

/** A device integrity verdict from Play Integrity (Android) or App Attest (iOS), as MapSocket's server decided it. */
public enum class AttestationVerdict(public val value: String) {
    PASSED("passed"),
    FAILED("failed"),

    /** Google or Apple couldn't give a verdict this time; also used for a value this SDK version doesn't know. */
    UNKNOWN("unknown");

    public companion object {
        @JvmStatic
        public fun fromValue(value: String?): AttestationVerdict = entries.firstOrNull { it.value == value } ?: UNKNOWN
    }
}

/**
 * The device's last attestation, as the track response's `user.fraud.device` reports it.
 *
 * @property platform `android` or `ios`.
 * @property attestedAt ISO-8601, when the verdict was made.
 * @property expiresAt ISO-8601, when the verdict stops counting; null when it doesn't expire or isn't known.
 */
public data class DeviceAttestation(
    val platform: String,
    val verdict: AttestationVerdict,
    val attestedAt: String?,
    val expiresAt: String?,
)

/**
 * The fraud check on the user's last fix (`user.fraud`).
 *
 * The SDK calls the API with a publishable key, and a track response to a publishable key has only `passed` and
 * `device` in `user.fraud`: the score, level, signals, reasons, block and bypass state and network facts go to
 * secret-key calls, webhooks and `GET /v1/fraud/users/{userId}` on your server. Whatever the API does send is in
 * [rawJson]; missing fields are null, never an error.
 *
 * @property passed whether the fix passed the project's fraud checks.
 * @property device the device's attestation, or null when the device hasn't attested.
 */
public data class UserFraud(
    val passed: Boolean?,
    val device: DeviceAttestation?,
    val rawJson: String,
)

/** The user (device) as MapSocket stores it after a track call. */
public data class TrackedUser(
    val userId: String,
    val deviceId: String?,
    val description: String?,
    val location: Coordinate?,
    val accuracy: Double?,
    val stopped: Boolean?,
    val geofenceIds: List<String>,
    val geofences: List<GeofenceRef>,
    val place: PlaceRef?,
    val country: RegionRef?,
    val state: RegionRef?,
    val metadata: Map<String, Any?>,
    /** ISO-8601. When MapSocket last received a fix for this user, by the server's clock (not the fix's `recordedAt`). */
    val lastSeenAt: String?,
    val updatedAt: String?,
    /** The fraud check on the last fix, when the API sends one. */
    val fraud: UserFraud? = null,
    /**
     * ISO-8601. The stored location's own time: the `recordedAt` the fix was sent with (taken as now if it was more
     * than 5 minutes ahead). Null from servers that don't send it.
     */
    val recordedAt: String? = null,
)

/**
 * The response to one `POST /v1/track`.
 *
 * @property location the fix that was sent.
 * @property stopped whether the SDK sent `stopped=true` for it.
 * @property rawJson the API response body, for wrappers that pass it on as-is.
 */
public data class TrackResult(
    val user: TrackedUser?,
    val events: List<GeoEvent>,
    val geofences: List<Geofence>,
    val place: PlaceRef?,
    val country: RegionRef?,
    val state: RegionRef?,
    val location: LocationFix?,
    val stopped: Boolean,
    val rawJson: String,
) {
    public companion object {
        /** Rebuilds a result from the API JSON, e.g. the one [MapSocketReceiver] receives. */
        @JvmStatic
        @JvmOverloads
        public fun fromJson(json: String, location: LocationFix? = null, stopped: Boolean = false): TrackResult =
            JsonModels.trackResult(JSONObject(json), location, stopped)
    }
}

/** `GET /v1/context`: what is at a point, without tracking anyone. */
public data class ContextResult(
    val geofences: List<Geofence>,
    val place: PlaceRef?,
    val country: RegionRef?,
    val state: RegionRef?,
    val rawJson: String,
)

/** A place chain. */
public data class Chain(val slug: String, val name: String)

/** A place from `GET /v1/search/places`. [distance] is meters from the search point. */
public data class Place(
    val id: String,
    val name: String,
    val chain: Chain?,
    val categories: List<String>,
    val source: String?,
    val distance: Double?,
    val rawJson: String,
)

/** Elevation units. */
public enum class ElevationUnits(public val value: String) { METERS("m"), FEET("ft") }

/** One point of an elevation answer. [elevation] is null where there is no data. */
public data class ElevationPoint(val latitude: Double, val longitude: Double, val elevation: Double?)

/** `GET /v1/elevation`. */
public data class ElevationResult(val units: ElevationUnits, val elevations: List<ElevationPoint>)

/** How a trip is travelled. */
public enum class TripMode(public val value: String) {
    FOOT("foot"), BIKE("bike"), CAR("car"), TRUCK("truck"), MOTORBIKE("motorbike");

    public companion object {
        @JvmStatic
        public fun fromValue(value: String?): TripMode? = entries.firstOrNull { it.value == value }
    }
}

/** A trip's status. [EXPIRED] is set by the server only. */
public enum class TripStatus(public val value: String) {
    STARTED("started"), APPROACHING("approaching"), ARRIVED("arrived"), COMPLETED("completed"),
    CANCELED("canceled"), EXPIRED("expired");

    public companion object {
        @JvmStatic
        public fun fromValue(value: String?): TripStatus? = entries.firstOrNull { it.value == value }
    }
}

/**
 * Starts a trip for the current user (see [MapSocket.startTrip]).
 *
 * @property externalId your id for the trip (order, delivery…), 1–128 characters.
 * @property destinationGeofenceTag together with [destinationGeofenceExternalId], the geofence the trip goes to.
 * @property approachingThreshold minutes before arrival that count as approaching (1–120).
 * @property scheduledArrivalAt ISO-8601 date-time.
 */
public data class TripOptions @JvmOverloads constructor(
    val externalId: String,
    val mode: TripMode? = null,
    val destinationGeofenceTag: String? = null,
    val destinationGeofenceExternalId: String? = null,
    val approachingThreshold: Int? = null,
    val scheduledArrivalAt: String? = null,
    val metadata: Map<String, Any?>? = null,
)

/** Changes to a started trip (see [MapSocket.updateTrip]). Only non-null fields are sent. */
public data class TripUpdate @JvmOverloads constructor(
    val status: TripStatus,
    val mode: TripMode? = null,
    val destinationGeofenceTag: String? = null,
    val destinationGeofenceExternalId: String? = null,
    val approachingThreshold: Int? = null,
    val scheduledArrivalAt: String? = null,
    val metadata: Map<String, Any?>? = null,
)

/** A trip. Every field the API returns is also in [rawJson]. */
public data class Trip(
    val id: String,
    val externalId: String,
    val userId: String,
    val mode: TripMode?,
    val status: TripStatus?,
    val destinationGeofenceTag: String?,
    val destinationGeofenceExternalId: String?,
    val destinationLocation: Coordinate?,
    val approachingThreshold: Int?,
    val scheduledArrivalAt: String?,
    val metadata: Map<String, Any?>,
    /** Minutes to arrival, when the API has an ETA. */
    val etaDuration: Double?,
    /** Meters to arrival, when the API has an ETA. */
    val etaDistance: Double?,
    val delayed: Boolean?,
    val startedAt: String?,
    val approachingAt: String?,
    val arrivedAt: String?,
    val endedAt: String?,
    val rawJson: String,
)

/** The answer to starting or updating a trip: the trip and the events the change caused. */
public data class TripResult(val trip: Trip, val events: List<GeoEvent>, val rawJson: String)
