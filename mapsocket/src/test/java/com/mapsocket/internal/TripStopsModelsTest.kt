package com.mapsocket.internal

import com.mapsocket.Coordinate
import com.mapsocket.GeoEventType
import com.mapsocket.TrackResult
import com.mapsocket.TripStatus
import com.mapsocket.TripStopStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Trips with stops and task ids, and the trip a track response carries on the user. */
class TripStopsModelsTest {
    private val stopsTrip = """{"id":"t1","externalId":"route-7","userId":"u1","mode":"car","status":"started",
        "externalProjectId":"proj-1","externalTaskId":"task-9",
        "destinationGeofenceTag":null,"destinationGeofenceExternalId":null,
        "destinationLocation":{"type":"Point","coordinates":[-9.2,38.8]},"metadata":{},
        "eta":{"duration":21.5,"distance":9000,"source":"estimate"},
        "stops":[
          {"index":0,"externalId":"drop-1","geofenceTag":"store","geofenceExternalId":"chiado",
           "location":{"type":"Point","coordinates":[-9.14,38.71]},"radius":null,"status":"arrived",
           "approachingAt":"2026-12-27T09:00:00.000Z","arrivedAt":"2026-12-27T09:05:00.000Z","skippedAt":null,"eta":null},
          {"index":1,"externalId":null,"geofenceTag":null,"geofenceExternalId":null,
           "location":{"type":"Point","coordinates":[-9.16,38.72]},"radius":150,"status":"approaching",
           "approachingAt":"2026-12-27T09:10:00.000Z","arrivedAt":null,"skippedAt":null,
           "eta":{"duration":4.2,"distance":1800,"source":"routing"}},
          {"index":2,"externalId":"drop-3","geofenceTag":null,"geofenceExternalId":null,
           "location":{"type":"Point","coordinates":[-9.2,38.8]},"radius":100,"status":"teleported",
           "approachingAt":null,"arrivedAt":null,"skippedAt":null,"eta":null}],
        "currentStopIndex":1}"""

    @Test fun tripWithStopsIsParsed() {
        val trip = JsonModels.trip(JSONObject(stopsTrip))
        assertEquals("proj-1", trip.externalProjectId)
        assertEquals("task-9", trip.externalTaskId)
        assertEquals(1, trip.currentStopIndex)
        assertEquals(3, trip.stops.size)

        val first = trip.stops[0]
        assertEquals(0, first.index)
        assertEquals("drop-1", first.externalId)
        assertEquals("store", first.geofenceTag)
        assertEquals("chiado", first.geofenceExternalId)
        assertEquals(Coordinate(38.71, -9.14), first.location)
        assertNull(first.radius)
        assertEquals(TripStopStatus.ARRIVED, first.status)
        assertEquals("2026-12-27T09:05:00.000Z", first.arrivedAt)
        assertNull(first.etaDuration)

        val current = trip.stops[trip.currentStopIndex!!]
        assertNull(current.externalId)
        assertNull(current.geofenceTag)
        assertEquals(150.0, current.radius!!, 0.0)
        assertEquals(TripStopStatus.APPROACHING, current.status)
        assertEquals(4.2, current.etaDuration!!, 0.0)
        assertEquals(1800.0, current.etaDistance!!, 0.0)

        // A status this SDK doesn't know is null, and still in the stop's JSON.
        assertNull(trip.stops[2].status)
        assertTrue(trip.stops[2].rawJson.contains("teleported"))
    }

    @Test fun singleDestinationTripHasNoStops() {
        // What an older API (or a trip without stops or a task) sends: none of the new keys.
        val trip = JsonModels.trip(
            JSONObject("""{"id":"t1","externalId":"order-1","userId":"u1","status":"started","destinationGeofenceTag":"store","destinationGeofenceExternalId":"chiado"}"""),
        )
        assertTrue(trip.stops.isEmpty())
        assertNull(trip.currentStopIndex)
        assertNull(trip.externalProjectId)
        assertNull(trip.externalTaskId)
        assertEquals(TripStatus.STARTED, trip.status)
    }

    @Test fun nullsForTheNewKeysAreTolerated() {
        val trip = JsonModels.trip(
            JSONObject("""{"id":"t1","externalId":"o","userId":"u","externalProjectId":null,"externalTaskId":null,"stops":null,"currentStopIndex":null}"""),
        )
        assertTrue(trip.stops.isEmpty())
        assertNull(trip.currentStopIndex)
        assertNull(trip.externalTaskId)
    }

    @Test fun allStopsDoneHasNoCurrentStop() {
        val trip = JsonModels.trip(JSONObject(stopsTrip.replace("\"currentStopIndex\":1", "\"currentStopIndex\":null")))
        assertEquals(3, trip.stops.size)
        assertNull(trip.currentStopIndex)
    }

    @Test fun stopWithoutAnIndexTakesItsPosition() {
        val trip = JsonModels.trip(
            JSONObject("""{"id":"t","externalId":"o","userId":"u","stops":[{"status":"pending"},{"status":"pending"}]}"""),
        )
        assertEquals(listOf(0, 1), trip.stops.map { it.index })
        assertNull(trip.stops[0].location)
    }

    @Test fun trackResponseUserCarriesTheTrip() {
        val r = TrackResult.fromJson("""{"user":{"userId":"u1","trip":$stopsTrip},"events":[],"geofences":[]}""")
        val trip = r.user!!.trip!!
        assertEquals("t1", trip.id)
        assertEquals(1, trip.currentStopIndex)
        assertEquals(3, trip.stops.size)
    }

    @Test fun trackResponseUserWithoutATrip() {
        assertNull(TrackResult.fromJson("""{"user":{"userId":"u1","trip":null},"events":[]}""").user!!.trip)
        assertNull(TrackResult.fromJson("""{"user":{"userId":"u1"},"events":[]}""").user!!.trip)
    }

    @Test fun eventGeofenceCarriesTaskIds() {
        val r = TrackResult.fromJson(
            """{"events":[{"id":"e","type":"user.entered_geofence","userId":"u","createdAt":"x",
                "geofence":{"id":"g","tag":"job","externalId":"j1","externalProjectId":"p-1","externalTaskId":"t-9","description":"Job"}}]}""",
        )
        assertEquals("t-9", r.events.single().geofence!!.externalTaskId)
        assertEquals("p-1", r.events.single().geofence!!.externalProjectId)
    }

    @Test fun tripStopEventTypesAreKnown() {
        assertEquals(GeoEventType.APPROACHING_TRIP_STOP, GeoEventType.fromValue("user.approaching_trip_stop"))
        assertEquals(GeoEventType.ARRIVED_AT_TRIP_STOP, GeoEventType.fromValue("user.arrived_at_trip_stop"))
        assertEquals(GeoEventType.FAILED_FRAUD_CHECK, GeoEventType.fromValue("user.failed_fraud_check"))
    }

    @Test fun tripStopEventDataIsParsed() {
        val r = TrackResult.fromJson(
            """{"events":[{"id":"e","type":"user.arrived_at_trip_stop","userId":"u","createdAt":"x",
                "data":{"stopIndex":1,"stopCount":3,"stop":{"index":1,"externalId":"drop-2","geofenceTag":null,
                  "geofenceExternalId":null,"location":{"type":"Point","coordinates":[-9.16,38.72]},"radius":150,
                  "status":"arrived","approachingAt":null,"arrivedAt":"2026-12-27T09:20:00.000Z","skippedAt":null,"eta":null}}}]}""",
        )
        val e = r.events.single()
        assertEquals(GeoEventType.ARRIVED_AT_TRIP_STOP, e.type)
        assertEquals(3, (e.data!!["stopCount"] as Number).toInt())
        val ts = e.tripStop!!
        assertEquals(1, ts.stopIndex)
        assertEquals(3, ts.stopCount)
        assertEquals(1, ts.stop.index)
        assertEquals("drop-2", ts.stop.externalId)
        assertEquals(TripStopStatus.ARRIVED, ts.stop.status)
        assertEquals(Coordinate(38.72, -9.16), ts.stop.location)
        assertEquals(150.0, ts.stop.radius!!, 0.0)
        assertEquals("2026-12-27T09:20:00.000Z", ts.stop.arrivedAt)
    }

    @Test fun skippedStopOnUpdatedTripHasTripStop() {
        val r = TrackResult.fromJson(
            """{"events":[{"id":"e","type":"user.updated_trip","userId":"u","createdAt":"x",
                "data":{"stopIndex":0,"stopCount":2,"stop":{"status":"skipped","skippedAt":"2026-12-27T09:00:00.000Z"}}}]}""",
        )
        val ts = r.events.single().tripStop!!
        assertEquals(0, ts.stop.index)
        assertEquals(TripStopStatus.SKIPPED, ts.stop.status)
    }

    @Test fun eventsWithoutAStopHaveNoTripStop() {
        val r = TrackResult.fromJson(
            """{"events":[
                {"id":"a","type":"user.entered_geofence","userId":"u","createdAt":"x"},
                {"id":"b","type":"user.updated_trip","userId":"u","createdAt":"x","data":null},
                {"id":"c","type":"user.failed_fraud_check","userId":"u","createdAt":"x","data":{"reason":"mocked"}},
                {"id":"d","type":"user.arrived_at_trip_stop","userId":"u","createdAt":"x","data":{"stopIndex":1,"stop":"oops"}}]}""",
        )
        val (a, b, c, d) = r.events
        assertNull(a.data)
        assertNull(a.tripStop)
        assertNull(b.data)
        assertNull(b.tripStop)
        assertEquals(GeoEventType.FAILED_FRAUD_CHECK, c.type)
        assertEquals("mocked", c.data!!["reason"])
        assertNull(c.tripStop)
        assertNull(d.tripStop)
    }
}
