package com.mapsocket.internal

import com.mapsocket.LocationFix
import kotlinx.coroutines.CoroutineDispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.random.Random

internal const val NOW = 1_765_440_000_000L // 2025-12-11T08:00:00Z

internal fun fix(
    lat: Double = 38.7102,
    lng: Double = -9.1404,
    accuracy: Double? = 12.0,
    at: Long = NOW,
    speed: Double? = null,
    mocked: Boolean = false,
    course: Double? = null,
) = LocationFix(lat, lng, accuracy, at, speed, mocked, course)

/** An ApiClient on a MockWebServer that records waits instead of sleeping. */
internal class TestApi(
    val server: MockWebServer,
    dispatcher: CoroutineDispatcher,
    key: String = "pk_live_example",
    retry: RetryPolicy = RetryPolicy(),
) {
    val sleeps = mutableListOf<Long>()
    val client = ApiClient(
        ApiConfig(key, baseUrl = server.url("/").toString(), timeoutMillis = 2_000, userAgent = "mapsocket-android/0.1.1"),
        transport = UrlConnectionTransport(),
        retry = retry,
        ioDispatcher = dispatcher,
        random = Random(42),
        sleep = { sleeps += it },
    )
}

internal fun json(body: String, status: Int = 200) =
    MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body)

internal fun apiError(status: Int, code: String, message: String = "nope") =
    json("""{"error":{"code":"$code","message":"$message"}}""", status)

internal const val TRACK_OK = """{"user":{"userId":"u1","geofenceIds":["g1"]},"events":[{"id":"e1","type":"user.entered_geofence","userId":"u1","geofence":{"id":"g1","tag":"store","externalId":"chiado","description":"Chiado"},"location":{"type":"Point","coordinates":[-9.1404,38.7102]},"confidence":3,"createdAt":"2026-11-17T10:42:05Z"}],"geofences":[],"place":null,"country":{"type":"country","code":"PT","name":"Portugal","flag":null},"state":null}"""
