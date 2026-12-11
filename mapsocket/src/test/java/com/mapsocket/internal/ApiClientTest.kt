package com.mapsocket.internal

import com.mapsocket.Coordinate
import com.mapsocket.ElevationUnits
import com.mapsocket.MapSocketError
import com.mapsocket.TripMode
import com.mapsocket.TripOptions
import com.mapsocket.TripStatus
import com.mapsocket.TripUpdate
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.Dispatchers

class ApiClientTest {
    private lateinit var server: MockWebServer
    private lateinit var api: TestApi

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        api = TestApi(server, Dispatchers.IO)
    }

    @After fun tearDown() = server.shutdown()

    private suspend fun expectError(block: suspend () -> Unit): MapSocketError {
        try {
            block()
        } catch (e: MapSocketError) {
            return e
        }
        fail("expected MapSocketError")
        throw AssertionError()
    }

    // ---------- request building ----------

    @Test fun trackSendsAuthUserAgentAndJsonBody() = runTest {
        server.enqueue(json(TRACK_OK))
        val body = JSONObject().put("userId", "u1").put("latitude", 1.5).put("longitude", 2.5)
        val res = api.client.track(body)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/track", req.path)
        assertEquals("pk_live_example", req.getHeader("Authorization"))
        assertEquals("mapsocket-android/0.1.0", req.getHeader("User-Agent"))
        assertTrue(req.getHeader("Content-Type")!!.startsWith("application/json"))
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("u1", sent.getString("userId"))
        assertEquals(1.5, sent.getDouble("latitude"), 0.0)
        assertEquals("u1", res.getJSONObject("user").getString("userId"))
    }

    @Test fun contextBuildsCoordinatesQuery() = runTest {
        server.enqueue(json("""{"geofences":[],"place":null,"country":{"type":"country","code":"PT","name":"Portugal"},"state":null}"""))
        val ctx = api.client.context(38.7102, -9.1404)
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/v1/context?coordinates=38.7102%2C-9.1404", req.path)
        assertNull(req.getHeader("Content-Type"))
        assertEquals("PT", ctx.country!!.code)
    }

    @Test fun searchPlacesBuildsAllParameters() = runTest {
        server.enqueue(json("""{"places":[{"id":"p1","name":"Cafe","chain":{"slug":"sb","name":"SB"},"categories":["cafe"],"source":"osm","distance":12.5}]}"""))
        val places = api.client.searchPlaces(1.0, 2.0, radius = 500.0, limit = 5, chains = listOf("sb", "mc"), categories = listOf("cafe"))
        val path = server.takeRequest().path!!
        assertEquals("/v1/search/places?near=1%2C2&radius=500&limit=5&chains=sb%2Cmc&categories=cafe", path)
        assertEquals("sb", places.single().chain!!.slug)
        assertEquals(12.5, places.single().distance!!, 0.0)
    }

    @Test fun elevationJoinsPointsAndUnits() = runTest {
        server.enqueue(json("""{"units":"ft","elevations":[{"latitude":1,"longitude":2,"elevation":10.5},{"latitude":3,"longitude":4,"elevation":null}]}"""))
        val r = api.client.elevation(listOf(Coordinate(1.0, 2.0), Coordinate(3.0, 4.0)), ElevationUnits.FEET)
        assertEquals("/v1/elevation?locations=1%2C2%7C3%2C4&units=ft", server.takeRequest().path)
        assertEquals(ElevationUnits.FEET, r.units)
        assertNull(r.elevations[1].elevation)
    }

    @Test fun elevationRejectsMoreThan100PointsWithoutARequest() = runTest {
        val e = expectError { api.client.elevation(List(101) { Coordinate(0.0, 0.0) }, ElevationUnits.METERS) }
        assertEquals(MapSocketError.INVALID_REQUEST, e.code)
        assertEquals(0, server.requestCount)
    }

    @Test fun tripsPostAndPatch() = runTest {
        val trip = """{"trip":{"id":"t1","externalId":"order-1","userId":"u1","mode":"car","status":"started","eta":{"duration":7,"distance":3000},"metadata":{}},"events":[]}"""
        server.enqueue(json(trip, 201))
        server.enqueue(json(trip.replace("started", "completed")))
        val started = api.client.createTrip("u1", TripOptions("order-1", mode = TripMode.CAR, destinationGeofenceTag = "store", destinationGeofenceExternalId = "chiado", metadata = mapOf("n" to 1)))
        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertEquals("/v1/trips", post.path)
        val body = JSONObject(post.body.readUtf8())
        assertEquals("order-1", body.getString("externalId"))
        assertEquals("u1", body.getString("userId"))
        assertEquals("car", body.getString("mode"))
        assertEquals("chiado", body.getString("destinationGeofenceExternalId"))
        assertEquals(1, body.getJSONObject("metadata").getInt("n"))
        assertEquals(7.0, started.trip.etaDuration!!, 0.0)

        val done = api.client.updateTrip("order 1/x", TripUpdate(TripStatus.COMPLETED))
        val patch = server.takeRequest()
        assertEquals("PATCH", patch.method)
        assertEquals("/v1/trips/order%201%2Fx", patch.path)
        assertEquals("""{"status":"completed"}""", patch.body.readUtf8())
        assertEquals(TripStatus.COMPLETED, done.trip.status)
    }

    @Test fun baseUrlTrailingSlashIsNormalised() {
        val r = api.client.buildRequest("GET", "/v1/context", listOf("coordinates" to "1,2"))
        assertTrue(r.url, r.url.endsWith("/v1/context?coordinates=1%2C2") && !r.url.contains("//v1"))
    }

    // ---------- error mapping ----------

    @Test fun mapsApiErrorBody() = runTest {
        server.enqueue(apiError(402, "plan_limit", "Upgrade"))
        val e = expectError { api.client.context(1.0, 2.0) }
        assertEquals(402, e.status)
        assertEquals("plan_limit", e.code)
        assertEquals("Upgrade", e.message)
        assertNull(e.retryAfter)
    }

    @Test fun mapsNonJsonErrorToStatusCode() {
        val e = ApiClient.mapError(HttpResponse(401, emptyMap(), "<html>nope</html>"))
        assertEquals(401, e.status)
        assertEquals("invalid_key", e.code)
        assertEquals("not_found", ApiClient.mapError(HttpResponse(404, emptyMap(), "")).code)
        assertEquals("server_error", ApiClient.mapError(HttpResponse(500, emptyMap(), "")).code)
    }

    @Test fun readsRetryAfterCaseInsensitively() {
        val e = ApiClient.mapError(HttpResponse(429, mapOf("retry-after" to "7"), """{"error":{"code":"rate_limited","message":"slow"}}"""))
        assertEquals(7L, e.retryAfter)
        assertEquals("rate_limited", e.code)
    }

    @Test fun invalidJsonSuccessIsInvalidResponse() = runTest {
        server.enqueue(json("not json"))
        val e = expectError { api.client.context(1.0, 2.0) }
        assertEquals(MapSocketError.INVALID_RESPONSE, e.code)
    }

    @Test fun forbiddenIsNotRetried() = runTest {
        server.enqueue(apiError(403, "secret_key_required"))
        val e = expectError { api.client.context(1.0, 2.0) }
        assertEquals("secret_key_required", e.code)
        assertEquals(1, server.requestCount)
        assertTrue(api.sleeps.isEmpty())
    }

    // ---------- retry / backoff ----------

    @Test fun retriesRateLimitedHonouringRetryAfter() = runTest {
        server.enqueue(apiError(429, "rate_limited").setHeader("Retry-After", "3"))
        server.enqueue(json(TRACK_OK))
        api.client.track(JSONObject().put("userId", "u1"))
        assertEquals(2, server.requestCount)
        assertEquals(listOf(3_000L), api.sleeps)
    }

    @Test fun retries5xxWithExponentialBackoffThenGivesUp() = runTest {
        repeat(4) { server.enqueue(apiError(503, "unavailable")) }
        val e = expectError { api.client.context(1.0, 2.0) }
        assertEquals(503, e.status)
        assertEquals(4, server.requestCount) // 1 + 3 retries
        assertEquals(3, api.sleeps.size)
        val bounds = listOf(500L, 1_000L, 2_000L)
        api.sleeps.forEachIndexed { i, d -> assertTrue("sleep $d out of range", d in bounds[i] / 2..bounds[i]) }
    }

    @Test fun recoversAfterOne502() = runTest {
        server.enqueue(json("", 502))
        server.enqueue(json("""{"geofences":[]}"""))
        api.client.context(1.0, 2.0)
        assertEquals(2, server.requestCount)
    }

    @Test fun monthlyQuotaIsNotRetried() = runTest {
        server.enqueue(apiError(429, "monthly_quota_exceeded"))
        val e = expectError { api.client.context(1.0, 2.0) }
        assertEquals("monthly_quota_exceeded", e.code)
        assertEquals(1, server.requestCount)
    }

    @Test fun validationErrorIsNotRetried() = runTest {
        server.enqueue(apiError(400, "invalid_request"))
        expectError { api.client.track(JSONObject()) }
        assertEquals(1, server.requestCount)
    }

    @Test fun networkErrorsAreRetriedAndMapped() = runTest {
        repeat(4) { server.enqueue(json("").setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        val e = expectError { api.client.context(1.0, 2.0) }
        assertEquals(0, e.status)
        assertEquals(MapSocketError.NETWORK_ERROR, e.code)
        assertEquals(3, api.sleeps.size)
    }

    @Test fun longRetryAfterIsReturnedNotWaited() = runTest {
        server.enqueue(apiError(429, "rate_limited").setHeader("Retry-After", "3600"))
        val e = expectError { api.client.context(1.0, 2.0) }
        assertEquals(3600L, e.retryAfter)
        assertTrue(api.sleeps.isEmpty())
    }

    @Test fun retryPolicyDelaysAreCappedAndJittered() {
        val p = RetryPolicy(maxRetries = 10, baseDelayMillis = 500, maxDelayMillis = 8_000)
        val err = MapSocketError(503, "x", "x")
        val r = kotlin.random.Random(1)
        for (attempt in 0 until 10) {
            val d = p.delayFor(attempt, err, r)!!
            val cap = minOf(8_000L, 500L shl attempt)
            assertTrue(d in cap / 2..cap)
        }
        assertNull(p.delayFor(10, err, r))
        assertNull(RetryPolicy().delayFor(0, MapSocketError(404, "not_found", "x"), r))
    }

    // ---------- sk refusal ----------

    @Test fun refusesSecretKeys() {
        try {
            TestApi(server, StandardTestDispatcher(), key = "sk_live_example")
            fail("sk key accepted")
        } catch (e: MapSocketError) {
            assertEquals(MapSocketError.SECRET_KEY_NOT_ALLOWED, e.code)
            assertEquals("Secret keys must never ship in apps; use a publishable key (pk_live_…)", e.message)
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun refusesNonMapSocketKeys() {
        try {
            KeyValidator.requirePublishable("hello")
            fail()
        } catch (e: MapSocketError) {
            assertEquals(MapSocketError.INVALID_KEY, e.code)
        }
        KeyValidator.requirePublishable("pk_live_example")
    }
}
