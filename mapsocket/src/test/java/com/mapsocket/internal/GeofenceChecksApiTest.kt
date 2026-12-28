package com.mapsocket.internal

import com.mapsocket.CheckPoint
import com.mapsocket.Coordinate
import com.mapsocket.ElevationUnits
import com.mapsocket.MapSocketError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Elevation profiles, geofence search and the stateless geofence checks. */
class GeofenceChecksApiTest {
    private lateinit var server: MockWebServer
    private lateinit var api: TestApi

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        api = TestApi(server, Dispatchers.IO)
    }

    @After fun tearDown() = server.shutdown()

    private suspend fun expectInvalid(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: MapSocketError) {
            assertEquals(MapSocketError.INVALID_REQUEST, e.code)
            assertEquals(0, e.status)
            return
        }
        fail("expected MapSocketError")
    }

    // ---------- elevation profile ----------

    private val profile = """{"units":"ft","length":1234.5,"minElevation":10.2,"maxElevation":80,"ascent":70.1,"descent":null,
        "elevations":[{"latitude":38.7,"longitude":-9.1,"distance":0,"elevation":10.2},{"latitude":38.71,"longitude":-9.14,"distance":1234.5,"elevation":null}]}"""

    @Test fun profilePostsALineStringAsLngLat() = runTest {
        server.enqueue(json(profile))
        val r = api.client.elevationProfile(
            listOf(Coordinate(38.7, -9.1), Coordinate(38.71, -9.14)), null, null, samples = 2, spacing = null,
            units = ElevationUnits.FEET,
        )
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/elevation/profile", req.path)
        val body = JSONObject(req.body.readUtf8())
        assertEquals("ft", body.getString("units"))
        assertEquals(2, body.getInt("samples"))
        assertFalse(body.has("spacing") || body.has("polyline") || body.has("precision"))
        val line = body.getJSONObject("line")
        assertEquals("LineString", line.getString("type"))
        val first = line.getJSONArray("coordinates").getJSONArray(0)
        assertEquals(-9.1, first.getDouble(0), 0.0)
        assertEquals(38.7, first.getDouble(1), 0.0)

        assertEquals(ElevationUnits.FEET, r.units)
        assertEquals(1234.5, r.length, 0.0)
        assertEquals(80.0, r.maxElevation!!, 0.0)
        assertNull(r.descent)
        assertEquals(1234.5, r.elevations[1].distance, 0.0)
        assertNull(r.elevations[1].elevation)
    }

    @Test fun profilePostsAPolylineWithPrecisionAndSpacing() = runTest {
        server.enqueue(json(profile))
        api.client.elevationProfile(null, "_p~iF~ps|U_ulLnnqC", 6, null, 250.0, ElevationUnits.METERS)
        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("_p~iF~ps|U_ulLnnqC", body.getString("polyline"))
        assertEquals(6, body.getInt("precision"))
        assertEquals(250.0, body.getDouble("spacing"), 0.0)
        assertEquals("m", body.getString("units"))
        assertFalse(body.has("line") || body.has("samples"))
    }

    @Test fun profileToleratesMissingTotals() = runTest {
        server.enqueue(json("""{"elevations":[]}"""))
        val r = api.client.elevationProfile(null, "_p~iF~ps|U_ulLnnqC", null, null, null, ElevationUnits.FEET)
        assertEquals(ElevationUnits.FEET, r.units)
        assertEquals(0.0, r.length, 0.0)
        assertNull(r.minElevation)
        assertTrue(r.elevations.isEmpty())
    }

    @Test fun profileRefusesBadInputWithoutARequest() = runTest {
        val two = listOf(Coordinate(0.0, 0.0), Coordinate(0.0, 1.0))
        val m = ElevationUnits.METERS
        expectInvalid { api.client.elevationProfile(null, null, null, null, null, m) }
        expectInvalid { api.client.elevationProfile(two, "abc", null, null, null, m) }
        expectInvalid { api.client.elevationProfile(two, null, null, 10, 100.0, m) }
        expectInvalid { api.client.elevationProfile(two, null, null, 1, null, m) }
        expectInvalid { api.client.elevationProfile(two, null, null, 101, null, m) }
        expectInvalid { api.client.elevationProfile(two, null, null, null, 0.5, m) }
        expectInvalid { api.client.elevationProfile(two.take(1), null, null, null, null, m) }
        expectInvalid { api.client.elevationProfile(List(1001) { Coordinate(0.0, 0.0) }, null, null, null, null, m) }
        expectInvalid { api.client.elevationProfile(listOf(Coordinate(0.0, 0.0), Coordinate(Double.NaN, 0.0)), null, null, null, null, m) }
        expectInvalid { api.client.elevationProfile(null, "", null, null, null, m) }
        expectInvalid { api.client.elevationProfile(null, "abc", 7, null, null, m) }
        assertEquals(0, server.requestCount)
    }

    @Test fun profileRetriesLikeEveryCall() = runTest {
        server.enqueue(apiError(503, "server_error"))
        server.enqueue(json(profile))
        api.client.elevationProfile(null, "abc", null, null, null, ElevationUnits.METERS)
        assertEquals(2, server.requestCount)
        assertEquals(1, api.sleeps.size)
    }

    // ---------- geofence search ----------

    @Test fun searchGeofencesBuildsTheQueryAndReadsDistance() = runTest {
        server.enqueue(json("""{"geofences":[{"id":"g1","type":"circle","tag":"store","externalId":"chiado","description":"Chiado",
            "metadata":{},"radius":50,"center":{"type":"Point","coordinates":[-9.14,38.71]},"enabled":true,
            "externalProjectId":"p-1","externalTaskId":"t-9","distance":42}]}"""))
        val found = api.client.searchGeofences(38.7102, -9.1404, radius = 2000.0, tags = listOf("store", "depot"), limit = 5)
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/v1/search/geofences?near=38.7102%2C-9.1404&radius=2000&tags=store%2Cdepot&limit=5", req.path)
        val g = found.single()
        assertEquals(42.0, g.distance!!, 0.0)
        assertEquals("p-1", g.externalProjectId)
        assertEquals("t-9", g.externalTaskId)
        assertEquals(Coordinate(38.71, -9.14), g.center)
    }

    @Test fun searchGeofencesWithDefaults() = runTest {
        server.enqueue(json("""{"geofences":[{"id":"g1","type":"polygon","tag":"zone","externalId":"a","description":null,"metadata":null}]}"""))
        val g = api.client.searchGeofences(1.0, 2.0, tags = emptyList()).single()
        assertEquals("/v1/search/geofences?near=1%2C2", server.takeRequest().path)
        assertNull(g.distance)
        assertNull(g.externalProjectId)
        assertTrue(g.metadata.isEmpty())
    }

    // ---------- batch check ----------

    @Test fun checkPointsPostsPointsAndTagAndKeepsOrder() = runTest {
        server.enqueue(json("""{"results":[
            {"id":"a","latitude":38.71,"longitude":-9.14,"inside":true,"geofences":[{"id":"g1","tag":"store","externalId":"chiado","description":"Chiado"},
              {"id":"g2","tag":"store","externalId":"job","externalProjectId":"p-1","externalTaskId":"t-9","description":"Job"}]},
            {"id":null,"latitude":0,"longitude":0,"inside":false,"geofences":[]}]}"""))
        val results = api.client.checkPoints(listOf(CheckPoint(38.71, -9.14, "a"), CheckPoint(0.0, 0.0)), tag = "store")
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/geofences/check", req.path)
        val body = JSONObject(req.body.readUtf8())
        assertEquals("store", body.getString("tag"))
        val points = body.getJSONArray("points")
        assertEquals(2, points.length())
        assertEquals("a", points.getJSONObject(0).getString("id"))
        assertEquals(-9.14, points.getJSONObject(0).getDouble("longitude"), 0.0)
        assertFalse(points.getJSONObject(1).has("id"))

        assertEquals("a", results[0].id)
        assertTrue(results[0].inside)
        assertEquals(listOf("chiado", "job"), results[0].geofences.map { it.externalId })
        assertNull(results[0].geofences[0].externalTaskId)
        assertEquals("p-1", results[0].geofences[1].externalProjectId)
        assertEquals("t-9", results[0].geofences[1].externalTaskId)
        assertNull(results[1].id)
        assertFalse(results[1].inside)
        assertTrue(results[1].geofences.isEmpty())
    }

    @Test fun checkPointsWithoutTagSendsNoTag() = runTest {
        server.enqueue(json("""{"results":[]}"""))
        api.client.checkPoints(listOf(CheckPoint(1.0, 2.0)))
        assertFalse(JSONObject(server.takeRequest().body.readUtf8()).has("tag"))
    }

    @Test fun checkPointsRefusesBadInputWithoutARequest() = runTest {
        expectInvalid { api.client.checkPoints(emptyList()) }
        expectInvalid { api.client.checkPoints(List(1001) { CheckPoint(0.0, 0.0) }) }
        expectInvalid { api.client.checkPoints(listOf(CheckPoint(91.0, 0.0))) }
        expectInvalid { api.client.checkPoints(listOf(CheckPoint(0.0, Double.POSITIVE_INFINITY))) }
        assertEquals(0, server.requestCount)
    }

    // ---------- single check ----------

    @Test fun checkGeofenceEncodesThePathAndReadsTheAnswer() = runTest {
        server.enqueue(json("""{"inside":false,"distance":120.5,"geofence":{"id":"g1","tag":"store","externalId":"lisbon/chiado 1","description":"Chiado"}}"""))
        val r = api.client.checkGeofence("store", "lisbon/chiado 1", 38.7102, -9.1404)
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/v1/geofences/store/lisbon%2Fchiado%201/check?coordinates=38.7102%2C-9.1404", req.path)
        assertFalse(r.inside)
        assertEquals(120.5, r.distance!!, 0.0)
        assertEquals("lisbon/chiado 1", r.geofence!!.externalId)
        assertNull(r.geofence!!.externalProjectId)
    }

    @Test fun checkGeofenceInsideWithATask() = runTest {
        server.enqueue(json("""{"inside":true,"distance":0,"geofence":{"id":"g1","tag":"job","externalId":"j1","externalProjectId":"p-1","externalTaskId":"t-9","description":"Job"}}"""))
        val r = api.client.checkGeofence("job", "j1", 1.0, 2.0)
        assertTrue(r.inside)
        assertEquals(0.0, r.distance!!, 0.0)
        assertEquals("t-9", r.geofence!!.externalTaskId)
    }

    @Test fun checkGeofenceNotFoundIsNotRetried() = runTest {
        server.enqueue(apiError(404, "not_found", "Geofence not found"))
        try {
            api.client.checkGeofence("store", "missing", 1.0, 2.0)
            fail("expected MapSocketError")
        } catch (e: MapSocketError) {
            assertEquals(404, e.status)
            assertEquals("not_found", e.code)
        }
        assertEquals(1, server.requestCount)
        assertTrue(api.sleeps.isEmpty())
    }
}
