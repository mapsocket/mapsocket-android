package com.mapsocket.internal

import com.mapsocket.GeoEventType
import com.mapsocket.TrackResult
import com.mapsocket.TrackingOptions
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    @Test fun unknownEventTypesAreTolerated() {
        val r = TrackResult.fromJson("""{"events":[{"id":"e","type":"user.teleported","userId":"u","createdAt":"x"}]}""")
        assertEquals(GeoEventType.UNKNOWN, r.events.single().type)
        assertEquals("user.teleported", r.events.single().rawType)
        assertNull(r.user)
    }

    @Test fun allSpecEventTypesAreKnown() {
        val spec = listOf(
            "user.entered_geofence", "user.exited_geofence", "user.dwelled_in_geofence", "user.entered_place",
            "user.exited_place", "user.entered_region_country", "user.exited_region_country",
            "user.entered_region_state", "user.exited_region_state", "user.entered_beacon", "user.exited_beacon",
            "user.started_trip", "user.updated_trip", "user.approaching_trip_destination",
            "user.arrived_at_trip_destination", "user.arrived_at_wrong_trip_destination", "user.stopped_trip",
        )
        spec.forEach { assertEquals(it, GeoEventType.fromValue(it).value) }
    }

    @Test fun nullsAreNullNotTheStringNull() {
        val r = TrackResult.fromJson(TRACK_OK)
        assertNull(r.place)
        assertNull(r.country!!.flag)
        assertEquals(listOf("g1"), r.user!!.geofenceIds)
    }

    @Test fun metadataRoundTrip() {
        val m = mapOf("a" to 1, "b" to listOf(true, "x"), "c" to mapOf("d" to null))
        val o = kotlinToJson(m) as JSONObject
        assertEquals(mapOf("a" to 1L, "b" to listOf(true, "x"), "c" to mapOf("d" to null)), o.toMap())
    }

    @Test fun trackingPresetsAndPersistence() {
        assertEquals(900L, TrackingOptions.EFFICIENT.desiredIntervalSeconds)
        assertTrue(TrackingOptions.RESPONSIVE.stopWhenStationary)
        assertTrue(TrackingOptions.CONTINUOUS.foregroundService)
        assertEquals(30L, TrackingOptions.CONTINUOUS.desiredIntervalSeconds)
        assertEquals(TrackingOptions.RESPONSIVE, TrackingOptions.fromPreset("Responsive"))
        val custom = TrackingOptions.CONTINUOUS.copy(notificationTitle = "Delivering", preset = TrackingOptions.CUSTOM)
        assertEquals(custom, TrackingOptions.fromJson(custom.toJson().toString()))
        assertEquals(TrackingOptions.EFFICIENT, TrackingOptions.fromJson(TrackingOptions.EFFICIENT.toJson().toString()))
    }
}
