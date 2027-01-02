package com.mapsocket.internal

import com.mapsocket.AttestationVerdict
import com.mapsocket.CheckPoint
import com.mapsocket.ContextResult
import com.mapsocket.Coordinate
import com.mapsocket.ElevationProfile
import com.mapsocket.ElevationResult
import com.mapsocket.ElevationUnits
import com.mapsocket.Geofence
import com.mapsocket.GeofenceCheckResult
import com.mapsocket.MapSocketError
import com.mapsocket.Place
import com.mapsocket.PointCheckResult
import com.mapsocket.TripOptions
import com.mapsocket.TripResult
import com.mapsocket.TripUpdate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import kotlin.math.min
import kotlin.random.Random

internal const val DEFAULT_BASE_URL = "https://api.mapsocket.com"
internal const val DEFAULT_TIMEOUT_MILLIS = 10_000

internal data class FraudChallenge(val nonce: String, val expiresAt: String?)

internal data class FraudAttestResult(val verdict: AttestationVerdict, val expiresAt: String?)

internal data class ApiConfig(
    val publishableKey: String,
    val baseUrl: String = DEFAULT_BASE_URL,
    val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    val userAgent: String = "mapsocket-android/0.3.0",
)

/**
 * Retry rules from the SDK spec: at most [maxRetries] retries, only for 429 `rate_limited`, 502/503/504 and network
 * errors; exponential backoff with jitter; `Retry-After` wins when present. A `Retry-After` longer than
 * [maxRetryAfterSeconds] is not waited out on the device: the error is returned with its [MapSocketError.retryAfter].
 */
internal data class RetryPolicy(
    val maxRetries: Int = 3,
    val baseDelayMillis: Long = 500,
    val maxDelayMillis: Long = 8_000,
    val maxRetryAfterSeconds: Long = 60,
) {
    fun isRetryable(error: MapSocketError): Boolean = when {
        error.status == 0 -> error.code == MapSocketError.NETWORK_ERROR
        error.status == 429 -> error.code == "rate_limited"
        error.status == 502 || error.status == 503 || error.status == 504 -> true
        else -> false
    }

    /** Milliseconds to wait before retry number [attempt] (0-based), or null to stop retrying. */
    fun delayFor(attempt: Int, error: MapSocketError, random: Random): Long? {
        if (attempt >= maxRetries || !isRetryable(error)) return null
        val retryAfter = error.retryAfter
        if (retryAfter != null) {
            if (retryAfter > maxRetryAfterSeconds) return null
            return retryAfter * 1000
        }
        val exp = min(maxDelayMillis, baseDelayMillis shl attempt)
        // Jitter: between half and all of the exponential delay.
        return exp / 2 + (random.nextDouble() * (exp / 2)).toLong()
    }
}

/** The publishable-key part of the MapSocket API. Pure Kotlin: no Android types. */
internal class ApiClient(
    private val config: ApiConfig,
    private val transport: HttpTransport = UrlConnectionTransport(),
    private val retry: RetryPolicy = RetryPolicy(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val random: Random = Random.Default,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    init {
        KeyValidator.requirePublishable(config.publishableKey)
    }

    suspend fun track(body: JSONObject): JSONObject = send("POST", "/v1/track", body = body)

    /** `POST /v1/fraud/challenge`: a single-use nonce (43 base64url characters, valid 5 minutes). */
    suspend fun fraudChallenge(userId: String, deviceId: String): FraudChallenge {
        val body = JSONObject().put("platform", "android").put("userId", userId).put("deviceId", deviceId)
        val json = send("POST", "/v1/fraud/challenge", body = body, retryRateLimited = false)
        val nonce = json.str("nonce")
            ?: throw MapSocketError(200, MapSocketError.INVALID_RESPONSE, "The challenge response has no nonce.")
        return FraudChallenge(nonce, json.str("expiresAt"))
    }

    /** `POST /v1/fraud/attest` with a Play Integrity token made for [nonce]. */
    suspend fun fraudAttest(userId: String, deviceId: String, nonce: String, token: String): FraudAttestResult {
        val body = JSONObject()
            .put("platform", "android")
            .put("userId", userId)
            .put("deviceId", deviceId)
            .put("nonce", nonce)
            .put("token", token)
        val json = send("POST", "/v1/fraud/attest", body = body, retryRateLimited = false)
        return FraudAttestResult(AttestationVerdict.fromValue(json.str("verdict")), json.str("expiresAt"))
    }

    suspend fun context(latitude: Double, longitude: Double): ContextResult =
        JsonModels.context(send("GET", "/v1/context", query = listOf("coordinates" to latLng(latitude, longitude))))

    suspend fun searchPlaces(
        latitude: Double,
        longitude: Double,
        radius: Double? = null,
        limit: Int? = null,
        chains: List<String>? = null,
        categories: List<String>? = null,
    ): List<Place> {
        val q = mutableListOf("near" to latLng(latitude, longitude))
        radius?.let { q += "radius" to num(it) }
        limit?.let { q += "limit" to it.toString() }
        chains?.takeIf { it.isNotEmpty() }?.let { q += "chains" to it.joinToString(",") }
        categories?.takeIf { it.isNotEmpty() }?.let { q += "categories" to it.joinToString(",") }
        return JsonModels.places(send("GET", "/v1/search/places", query = q))
    }

    suspend fun elevation(points: List<Coordinate>, units: ElevationUnits): ElevationResult {
        if (points.isEmpty() || points.size > MAX_ELEVATION_POINTS) {
            throw MapSocketError(
                0, MapSocketError.INVALID_REQUEST,
                "getElevation takes 1 to $MAX_ELEVATION_POINTS points; got ${points.size}.",
            )
        }
        val locations = points.joinToString("|") { latLng(it.latitude, it.longitude) }
        val json = send("GET", "/v1/elevation", query = listOf("locations" to locations, "units" to units.value))
        return JsonModels.elevation(json, units)
    }

    /**
     * `POST /v1/elevation/profile` with a GeoJSON LineString ([line]) or an encoded [polyline]: exactly one of them.
     * At most one of [samples] and [spacing]; the server defaults to 100 samples.
     */
    suspend fun elevationProfile(
        line: List<Coordinate>?,
        polyline: String?,
        precision: Int?,
        samples: Int?,
        spacing: Double?,
        units: ElevationUnits,
    ): ElevationProfile {
        if ((line == null) == (polyline == null)) invalid("Send either a line or a polyline.")
        if (samples != null && spacing != null) invalid("Send either samples or spacing, not both.")
        if (samples != null && samples !in 2..MAX_PROFILE_SAMPLES) {
            invalid("samples must be 2 to $MAX_PROFILE_SAMPLES; got $samples.")
        }
        if (spacing != null && !(spacing.isFinite() && spacing >= 1.0)) invalid("spacing must be at least 1 meter.")
        val body = JSONObject().put("units", units.value)
        if (line != null) {
            if (line.size < 2 || line.size > MAX_PROFILE_VERTICES) {
                invalid("getElevationProfile takes a line of 2 to $MAX_PROFILE_VERTICES points; got ${line.size}.")
            }
            line.forEach { requireCoordinate(it.latitude, it.longitude) }
            val coordinates = JSONArray()
            line.forEach { coordinates.put(JSONArray().put(it.longitude).put(it.latitude)) }
            body.put("line", JSONObject().put("type", "LineString").put("coordinates", coordinates))
        }
        if (polyline != null) {
            if (polyline.isEmpty() || polyline.length > MAX_POLYLINE_LENGTH) {
                invalid("polyline must be 1 to $MAX_POLYLINE_LENGTH characters.")
            }
            if (precision != null && precision != 5 && precision != 6) invalid("precision must be 5 or 6.")
            body.put("polyline", polyline)
            precision?.let { body.put("precision", it) }
        }
        samples?.let { body.put("samples", it) }
        spacing?.let { body.put("spacing", it) }
        return JsonModels.elevationProfile(send("POST", "/v1/elevation/profile", body = body), units)
    }

    /** `GET /v1/search/geofences`: geofences near a point, nearest first. */
    suspend fun searchGeofences(
        latitude: Double,
        longitude: Double,
        radius: Double? = null,
        tags: List<String>? = null,
        limit: Int? = null,
    ): List<Geofence> {
        val q = mutableListOf("near" to latLng(latitude, longitude))
        radius?.let { q += "radius" to num(it) }
        tags?.takeIf { it.isNotEmpty() }?.let { q += "tags" to it.joinToString(",") }
        limit?.let { q += "limit" to it.toString() }
        return JsonModels.geofences(send("GET", "/v1/search/geofences", query = q))
    }

    /** `POST /v1/geofences/check`: which geofences each point is inside. Results come in input order. */
    suspend fun checkPoints(points: List<CheckPoint>, tag: String? = null): List<PointCheckResult> {
        if (points.isEmpty() || points.size > MAX_CHECK_POINTS) {
            invalid("checkPoints takes 1 to $MAX_CHECK_POINTS points; got ${points.size}.")
        }
        points.forEach { requireCoordinate(it.latitude, it.longitude) }
        val arr = JSONArray()
        points.forEach { p ->
            val o = JSONObject().put("latitude", p.latitude).put("longitude", p.longitude)
            p.id?.let { o.put("id", it) }
            arr.put(o)
        }
        val body = JSONObject().put("points", arr)
        tag?.let { body.put("tag", it) }
        return JsonModels.pointChecks(send("POST", "/v1/geofences/check", body = body))
    }

    /** `GET /v1/geofences/{tag}/{externalId}/check`: is the point inside that geofence, and how far from its edge. */
    suspend fun checkGeofence(tag: String, externalId: String, latitude: Double, longitude: Double): GeofenceCheckResult {
        val path = "/v1/geofences/${encode(tag)}/${encode(externalId)}/check"
        return JsonModels.geofenceCheck(send("GET", path, query = listOf("coordinates" to latLng(latitude, longitude))))
    }

    suspend fun createTrip(userId: String, options: TripOptions): TripResult {
        val body = JSONObject()
            .put("externalId", options.externalId)
            .put("userId", userId)
        options.mode?.let { body.put("mode", it.value) }
        options.destinationGeofenceTag?.let { body.put("destinationGeofenceTag", it) }
        options.destinationGeofenceExternalId?.let { body.put("destinationGeofenceExternalId", it) }
        options.approachingThreshold?.let { body.put("approachingThreshold", it) }
        options.scheduledArrivalAt?.let { body.put("scheduledArrivalAt", it) }
        options.metadata?.let { body.put("metadata", kotlinToJson(it)) }
        return JsonModels.tripResult(send("POST", "/v1/trips", body = body))
    }

    suspend fun updateTrip(tripId: String, update: TripUpdate): TripResult {
        val body = JSONObject().put("status", update.status.value)
        update.mode?.let { body.put("mode", it.value) }
        update.destinationGeofenceTag?.let { body.put("destinationGeofenceTag", it) }
        update.destinationGeofenceExternalId?.let { body.put("destinationGeofenceExternalId", it) }
        update.approachingThreshold?.let { body.put("approachingThreshold", it) }
        update.scheduledArrivalAt?.let { body.put("scheduledArrivalAt", it) }
        update.metadata?.let { body.put("metadata", kotlinToJson(it)) }
        return JsonModels.tripResult(send("PATCH", "/v1/trips/${encode(tripId)}", body = body))
    }

    /** JSON has no NaN or infinity (org.json would throw), and the API refuses anything off the globe. */
    private fun requireCoordinate(latitude: Double, longitude: Double) {
        if (!(latitude in -90.0..90.0 && longitude in -180.0..180.0)) {
            invalid("Coordinates must be latitude -90 to 90 and longitude -180 to 180; got $latitude, $longitude.")
        }
    }

    private fun invalid(message: String): Nothing = throw MapSocketError(0, MapSocketError.INVALID_REQUEST, message)

    /** One API call with the retry policy applied. Returns the parsed JSON body or throws [MapSocketError]. */
    suspend fun send(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: JSONObject? = null,
        /**
         * False for the attestation calls: their per-minute limits (per device, per client address, per project)
         * don't clear in the seconds a retry waits, so a 429 goes straight to the [Attestor]'s own backoff.
         */
        retryRateLimited: Boolean = true,
    ): JSONObject {
        val request = buildRequest(method, path, query, body)
        var attempt = 0
        while (true) {
            val error = try {
                val response = withContext(ioDispatcher) { transport.execute(request, config.timeoutMillis) }
                if (response.status in 200..299) return parseBody(response)
                mapError(response)
            } catch (e: IOException) {
                MapSocketError(0, MapSocketError.NETWORK_ERROR, e.message ?: "Network error", cause = e)
            }
            if (error.status == 429 && !retryRateLimited) throw error
            val wait = retry.delayFor(attempt, error, random) ?: throw error
            attempt++
            sleep(wait)
        }
    }

    fun buildRequest(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: JSONObject? = null,
    ): HttpRequest {
        val base = config.baseUrl.trimEnd('/')
        val qs = if (query.isEmpty()) "" else "?" + query.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
        val headers = linkedMapOf(
            "Authorization" to config.publishableKey,
            "User-Agent" to config.userAgent,
            "Accept" to "application/json",
        )
        if (body != null) headers["Content-Type"] = "application/json"
        return HttpRequest(method, base + path + qs, headers, body?.toString())
    }

    private fun parseBody(response: HttpResponse): JSONObject {
        if (response.body.isBlank()) return JSONObject()
        return try {
            JSONObject(response.body)
        } catch (e: JSONException) {
            throw MapSocketError(
                response.status, MapSocketError.INVALID_RESPONSE,
                "The API returned a response that isn't JSON.", cause = e,
            )
        }
    }

    companion object {
        const val MAX_ELEVATION_POINTS = 100
        const val MAX_PROFILE_SAMPLES = 100
        const val MAX_PROFILE_VERTICES = 1000
        const val MAX_POLYLINE_LENGTH = 20_000
        const val MAX_CHECK_POINTS = 1000

        /** Turns an HTTP error response into a [MapSocketError], reading `{ error: { code, message } }` when present. */
        fun mapError(response: HttpResponse): MapSocketError {
            var code: String? = null
            var message: String? = null
            try {
                val err = JSONObject(response.body).optJSONObject("error")
                code = err?.str("code")
                message = err?.str("message")
            } catch (_: JSONException) {
                // Not JSON (a proxy's HTML page, an empty body): fall back to the status.
            }
            val retryAfter = response.header("Retry-After")?.trim()?.toDoubleOrNull()?.let { kotlin.math.ceil(it).toLong() }
            return MapSocketError(
                status = response.status,
                code = code ?: defaultCode(response.status),
                message = message ?: "HTTP ${response.status}",
                retryAfter = retryAfter,
            )
        }

        fun defaultCode(status: Int): String = when (status) {
            400 -> "invalid_request"
            401 -> "invalid_key"
            402 -> "plan_limit"
            403 -> "forbidden"
            404 -> "not_found"
            429 -> "rate_limited"
            in 500..599 -> "server_error"
            else -> "http_error"
        }

        fun latLng(latitude: Double, longitude: Double): String = "${num(latitude)},${num(longitude)}"

        /** Plain decimal, no exponent, no trailing ".0" noise. */
        fun num(v: Double): String =
            if (v == Math.floor(v) && !v.isInfinite() && kotlin.math.abs(v) < 1e15) v.toLong().toString()
            else java.math.BigDecimal(v.toString()).stripTrailingZeros().toPlainString()

        fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
