package com.mapsocket.internal

import com.mapsocket.AttestationVerdict
import com.mapsocket.Chain
import com.mapsocket.DeviceAttestation
import com.mapsocket.ContextResult
import com.mapsocket.Coordinate
import com.mapsocket.ElevationPoint
import com.mapsocket.ElevationProfile
import com.mapsocket.ElevationProfilePoint
import com.mapsocket.ElevationResult
import com.mapsocket.ElevationUnits
import com.mapsocket.GeoEvent
import com.mapsocket.GeoEventType
import com.mapsocket.Geofence
import com.mapsocket.GeofenceCheckResult
import com.mapsocket.GeofenceRef
import com.mapsocket.LocationFix
import com.mapsocket.Place
import com.mapsocket.PlaceRef
import com.mapsocket.PointCheckResult
import com.mapsocket.RegionRef
import com.mapsocket.TrackResult
import com.mapsocket.TrackedUser
import com.mapsocket.Trip
import com.mapsocket.TripMode
import com.mapsocket.TripResult
import com.mapsocket.TripStatus
import com.mapsocket.TripStop
import com.mapsocket.TripStopEventData
import com.mapsocket.TripStopStatus
import com.mapsocket.UserFraud
import org.json.JSONArray
import org.json.JSONObject

/** Null-safe readers for org.json (whose optString returns "null" for JSON null). */
internal fun JSONObject.str(key: String): String? =
    if (!has(key) || isNull(key)) null else opt(key)?.toString()

internal fun JSONObject.dbl(key: String): Double? =
    if (!has(key) || isNull(key)) null else (opt(key) as? Number)?.toDouble()

internal fun JSONObject.int(key: String): Int? =
    if (!has(key) || isNull(key)) null else (opt(key) as? Number)?.toInt()

internal fun JSONObject.bool(key: String): Boolean? =
    if (!has(key) || isNull(key)) null else opt(key) as? Boolean

internal fun JSONObject.obj(key: String): JSONObject? =
    if (!has(key) || isNull(key)) null else opt(key) as? JSONObject

internal fun JSONObject.arr(key: String): JSONArray? =
    if (!has(key) || isNull(key)) null else opt(key) as? JSONArray

internal inline fun <T> JSONArray?.mapObjects(f: (JSONObject) -> T): List<T> {
    if (this == null) return emptyList()
    val out = ArrayList<T>(length())
    for (i in 0 until length()) {
        val o = optJSONObject(i) ?: continue
        out.add(f(o))
    }
    return out
}

internal fun JSONArray?.strings(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { if (isNull(it)) null else opt(it)?.toString() }
}

/** Converts org.json values to plain Kotlin (Map/List/String/Number/Boolean/null). */
internal fun jsonToKotlin(value: Any?): Any? = when (value) {
    null, JSONObject.NULL -> null
    is JSONObject -> value.toMap()
    is JSONArray -> (0 until value.length()).map { jsonToKotlin(value.opt(it)) }
    else -> value
}

internal fun JSONObject.toMap(): Map<String, Any?> {
    val out = LinkedHashMap<String, Any?>()
    val it = keys()
    while (it.hasNext()) {
        val k = it.next()
        out[k] = jsonToKotlin(opt(k))
    }
    return out
}

/** Converts plain Kotlin values (maps, lists, primitives) to org.json values. */
internal fun kotlinToJson(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is Map<*, *> -> JSONObject().also { o -> value.forEach { (k, v) -> o.put(k.toString(), kotlinToJson(v)) } }
    is Iterable<*> -> JSONArray().also { a -> value.forEach { a.put(kotlinToJson(it)) } }
    is Array<*> -> JSONArray().also { a -> value.forEach { a.put(kotlinToJson(it)) } }
    is Boolean, is String -> value
    is Int, is Long, is Short, is Byte -> (value as Number).toLong()
    is Float, is Double -> (value as Number).toDouble()
    is Number -> value.toDouble()
    is Enum<*> -> value.name
    else -> value.toString()
}

internal object JsonModels {

    /** GeoJSON Point `{type, coordinates:[lng, lat]}`. */
    fun point(o: JSONObject?): Coordinate? {
        val c = o?.arr("coordinates") ?: return null
        if (c.length() < 2) return null
        val lng = (c.opt(0) as? Number)?.toDouble() ?: return null
        val lat = (c.opt(1) as? Number)?.toDouble() ?: return null
        return Coordinate(lat, lng)
    }

    fun geofenceRef(o: JSONObject): GeofenceRef = GeofenceRef(
        id = o.str("id").orEmpty(),
        tag = o.str("tag").orEmpty(),
        externalId = o.str("externalId").orEmpty(),
        description = o.str("description").orEmpty(),
        metadata = o.obj("metadata")?.toMap() ?: emptyMap(),
        externalProjectId = o.str("externalProjectId"),
        externalTaskId = o.str("externalTaskId"),
    )

    fun geofence(o: JSONObject): Geofence = Geofence(
        id = o.str("id").orEmpty(),
        type = o.str("type").orEmpty(),
        tag = o.str("tag").orEmpty(),
        externalId = o.str("externalId").orEmpty(),
        description = o.str("description"),
        metadata = o.obj("metadata")?.toMap() ?: emptyMap(),
        radius = o.dbl("radius"),
        center = point(o.obj("center")),
        enabled = o.bool("enabled"),
        dwellThresholdMinutes = o.int("dwellThresholdMinutes"),
        stopDetection = o.bool("stopDetection"),
        currentlyOperating = o.bool("currentlyOperating"),
        rawJson = o.toString(),
        distance = o.dbl("distance"),
        externalProjectId = o.str("externalProjectId"),
        externalTaskId = o.str("externalTaskId"),
    )

    fun geofences(o: JSONObject): List<Geofence> = o.arr("geofences").mapObjects(::geofence)

    fun placeRef(o: JSONObject?): PlaceRef? = o?.let {
        PlaceRef(
            id = it.str("id"),
            name = it.str("name"),
            chain = it.obj("chain")?.toMap(),
            categories = it.arr("categories").strings(),
        )
    }

    fun region(o: JSONObject?): RegionRef? = o?.let {
        RegionRef(
            type = it.str("type").orEmpty(),
            code = it.str("code").orEmpty(),
            name = it.str("name").orEmpty(),
            flag = it.str("flag"),
            allowed = it.bool("allowed"),
        )
    }

    fun event(o: JSONObject): GeoEvent {
        val rawType = o.str("type").orEmpty()
        return GeoEvent(
            id = o.str("id").orEmpty(),
            type = GeoEventType.fromValue(rawType),
            rawType = rawType,
            userId = o.str("userId").orEmpty(),
            deviceId = o.str("deviceId"),
            geofence = o.obj("geofence")?.let(::geofenceRef),
            place = placeRef(o.obj("place")),
            region = region(o.obj("region")),
            location = point(o.obj("location")),
            accuracy = o.dbl("accuracy"),
            confidence = o.int("confidence"),
            duration = o.dbl("duration"),
            currentlyOperating = o.bool("currentlyOperating"),
            verification = o.str("verification"),
            createdAt = o.str("createdAt").orEmpty(),
            actualCreatedAt = o.str("actualCreatedAt"),
            rawJson = o.toString(),
            data = o.obj("data")?.toMap(),
        )
    }

    fun user(o: JSONObject?): TrackedUser? = o?.let {
        TrackedUser(
            userId = it.str("userId").orEmpty(),
            deviceId = it.str("deviceId"),
            description = it.str("description"),
            location = point(it.obj("location")),
            accuracy = it.dbl("accuracy"),
            stopped = it.bool("stopped"),
            geofenceIds = it.arr("geofenceIds").strings(),
            geofences = it.arr("geofences").mapObjects(::geofenceRef),
            place = placeRef(it.obj("place")),
            country = region(it.obj("country")),
            state = region(it.obj("state")),
            metadata = it.obj("metadata")?.toMap() ?: emptyMap(),
            lastSeenAt = it.str("lastSeenAt"),
            updatedAt = it.str("updatedAt"),
            trip = it.obj("trip")?.let(::trip),
            fraud = userFraud(it.obj("fraud")),
            recordedAt = it.str("recordedAt"),
        )
    }

    fun userFraud(o: JSONObject?): UserFraud? = o?.let {
        UserFraud(passed = it.bool("passed"), device = deviceAttestation(it.obj("device")), rawJson = it.toString())
    }

    fun deviceAttestation(o: JSONObject?): DeviceAttestation? = o?.let {
        DeviceAttestation(
            platform = it.str("platform").orEmpty(),
            verdict = AttestationVerdict.fromValue(it.str("verdict")),
            attestedAt = it.str("attestedAt"),
            expiresAt = it.str("expiresAt"),
        )
    }

    fun trackResult(o: JSONObject, location: LocationFix?, stopped: Boolean): TrackResult = TrackResult(
        user = user(o.obj("user")),
        events = o.arr("events").mapObjects(::event),
        geofences = o.arr("geofences").mapObjects(::geofence),
        place = placeRef(o.obj("place")),
        country = region(o.obj("country")),
        state = region(o.obj("state")),
        location = location,
        stopped = stopped,
        rawJson = o.toString(),
    )

    fun context(o: JSONObject): ContextResult = ContextResult(
        geofences = o.arr("geofences").mapObjects(::geofence),
        place = placeRef(o.obj("place")),
        country = region(o.obj("country")),
        state = region(o.obj("state")),
        rawJson = o.toString(),
    )

    fun place(o: JSONObject): Place = Place(
        id = o.str("id").orEmpty(),
        name = o.str("name").orEmpty(),
        chain = o.obj("chain")?.let { Chain(it.str("slug").orEmpty(), it.str("name").orEmpty()) },
        categories = o.arr("categories").strings(),
        source = o.str("source"),
        distance = o.dbl("distance"),
        rawJson = o.toString(),
    )

    fun places(o: JSONObject): List<Place> = o.arr("places").mapObjects(::place)

    fun elevation(o: JSONObject, requested: ElevationUnits): ElevationResult = ElevationResult(
        units = ElevationUnits.entries.firstOrNull { it.value == o.str("units") } ?: requested,
        elevations = o.arr("elevations").mapObjects {
            ElevationPoint(it.dbl("latitude") ?: 0.0, it.dbl("longitude") ?: 0.0, it.dbl("elevation"))
        },
    )

    fun elevationProfile(o: JSONObject, requested: ElevationUnits): ElevationProfile = ElevationProfile(
        units = ElevationUnits.entries.firstOrNull { it.value == o.str("units") } ?: requested,
        length = o.dbl("length") ?: 0.0,
        minElevation = o.dbl("minElevation"),
        maxElevation = o.dbl("maxElevation"),
        ascent = o.dbl("ascent"),
        descent = o.dbl("descent"),
        elevations = o.arr("elevations").mapObjects {
            ElevationProfilePoint(
                it.dbl("latitude") ?: 0.0, it.dbl("longitude") ?: 0.0, it.dbl("distance") ?: 0.0, it.dbl("elevation"),
            )
        },
    )

    fun pointCheck(o: JSONObject): PointCheckResult = PointCheckResult(
        id = o.str("id"),
        latitude = o.dbl("latitude") ?: 0.0,
        longitude = o.dbl("longitude") ?: 0.0,
        inside = o.bool("inside") ?: false,
        geofences = o.arr("geofences").mapObjects(::geofenceRef),
    )

    fun pointChecks(o: JSONObject): List<PointCheckResult> = o.arr("results").mapObjects(::pointCheck)

    fun geofenceCheck(o: JSONObject): GeofenceCheckResult = GeofenceCheckResult(
        inside = o.bool("inside") ?: false,
        distance = o.dbl("distance"),
        geofence = o.obj("geofence")?.let(::geofenceRef),
    )

    fun tripStop(o: JSONObject, position: Int): TripStop {
        val eta = o.obj("eta")
        return TripStop(
            index = o.int("index") ?: position,
            externalId = o.str("externalId"),
            geofenceTag = o.str("geofenceTag"),
            geofenceExternalId = o.str("geofenceExternalId"),
            location = point(o.obj("location")),
            radius = o.dbl("radius"),
            status = TripStopStatus.fromValue(o.str("status")),
            approachingAt = o.str("approachingAt"),
            arrivedAt = o.str("arrivedAt"),
            skippedAt = o.str("skippedAt"),
            etaDuration = eta?.dbl("duration"),
            etaDistance = eta?.dbl("distance"),
            rawJson = o.toString(),
        )
    }

    /** [GeoEvent.data] when it holds a `stop` object; null otherwise. */
    fun tripStopEventData(data: Map<String, Any?>?): TripStopEventData? {
        val stop = data?.get("stop") as? Map<*, *> ?: return null
        val stopIndex = (data["stopIndex"] as? Number)?.toInt()
        return TripStopEventData(
            stopIndex = stopIndex,
            stopCount = (data["stopCount"] as? Number)?.toInt(),
            stop = tripStop(kotlinToJson(stop) as JSONObject, stopIndex ?: 0),
        )
    }

    fun tripStops(a: JSONArray?): List<TripStop> {
        if (a == null) return emptyList()
        val out = ArrayList<TripStop>(a.length())
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            out.add(tripStop(o, i))
        }
        return out
    }

    fun trip(o: JSONObject): Trip {
        val eta = o.obj("eta")
        val delay = o.obj("delay")
        return Trip(
            id = o.str("id").orEmpty(),
            externalId = o.str("externalId").orEmpty(),
            userId = o.str("userId").orEmpty(),
            mode = TripMode.fromValue(o.str("mode")),
            status = TripStatus.fromValue(o.str("status")),
            destinationGeofenceTag = o.str("destinationGeofenceTag"),
            destinationGeofenceExternalId = o.str("destinationGeofenceExternalId"),
            destinationLocation = point(o.obj("destinationLocation")),
            approachingThreshold = o.int("approachingThreshold"),
            scheduledArrivalAt = o.str("scheduledArrivalAt"),
            metadata = o.obj("metadata")?.toMap() ?: emptyMap(),
            etaDuration = eta?.dbl("duration"),
            etaDistance = eta?.dbl("distance"),
            delayed = delay?.bool("delayed"),
            startedAt = o.str("startedAt"),
            approachingAt = o.str("approachingAt"),
            arrivedAt = o.str("arrivedAt"),
            endedAt = o.str("endedAt"),
            rawJson = o.toString(),
            externalProjectId = o.str("externalProjectId"),
            externalTaskId = o.str("externalTaskId"),
            stops = tripStops(o.arr("stops")),
            currentStopIndex = o.int("currentStopIndex"),
        )
    }

    fun tripResult(o: JSONObject): TripResult {
        val t = o.obj("trip") ?: throw IllegalArgumentException("response has no trip")
        return TripResult(trip(t), o.arr("events").mapObjects(::event), o.toString())
    }
}
