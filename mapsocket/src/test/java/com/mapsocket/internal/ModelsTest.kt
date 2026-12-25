package com.mapsocket.internal

import com.mapsocket.AttestationVerdict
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
    @Test fun userFraudDeviceIsParsed() {
        val r = TrackResult.fromJson(
            """{"user":{"userId":"u","fraud":{"passed":true,"score":0,"device":{"platform":"android","verdict":"passed","attestedAt":"2026-12-22T09:00:00.000Z","expiresAt":"2026-12-23T09:00:00.000Z"}}},"events":[]}""",
        )
        val fraud = r.user!!.fraud!!
        assertEquals(true, fraud.passed)
        val d = fraud.device!!
        assertEquals("android", d.platform)
        assertEquals(AttestationVerdict.PASSED, d.verdict)
        assertEquals("2026-12-22T09:00:00.000Z", d.attestedAt)
        assertEquals("2026-12-23T09:00:00.000Z", d.expiresAt)
        assertTrue(fraud.rawJson.contains("\"score\":0"))
    }

    @Test fun noDeviceOrNoFraudIsNull() {
        assertNull(TrackResult.fromJson("""{"user":{"userId":"u","fraud":{"passed":false,"device":null}}}""").user!!.fraud!!.device)
        assertNull(TrackResult.fromJson(TRACK_OK).user!!.fraud)
        val odd = TrackResult.fromJson("""{"user":{"userId":"u","fraud":{"device":{"platform":"ios","verdict":"maybe","attestedAt":null,"expiresAt":null}}}}""")
        assertEquals(AttestationVerdict.UNKNOWN, odd.user!!.fraud!!.device!!.verdict)
        assertNull(odd.user!!.fraud!!.device!!.expiresAt)
    }

    /** A track response to a publishable key: `user.fraud` is only `{ passed, device }`, and the user has `recordedAt`. */
    @Test fun thePublishableKeyFraudObjectIsParsed() {
        val r = TrackResult.fromJson(
            """{"user":{"userId":"u","recordedAt":"2026-12-25T09:59:58.000Z","lastSeenAt":"2026-12-25T10:00:00.000Z","fraud":{"passed":false,"device":null}},"events":[{"id":"e","type":"user.failed_fraud_check","userId":"u","createdAt":"x"}],"geofences":[]}""",
        )
        val user = r.user!!
        assertEquals(false, user.fraud!!.passed)
        assertNull(user.fraud!!.device)
        assertEquals("2026-12-25T09:59:58.000Z", user.recordedAt)
        assertEquals("2026-12-25T10:00:00.000Z", user.lastSeenAt)
        assertEquals(1, r.events.size)
        val passedOnly = TrackResult.fromJson("""{"user":{"userId":"u","fraud":{"passed":true}}}""").user!!
        assertEquals(true, passedOnly.fraud!!.passed)
        assertNull(passedOnly.fraud!!.device)
        assertNull(passedOnly.recordedAt)
        assertNull(TrackResult.fromJson("""{"user":{"userId":"u","fraud":{}}}""").user!!.fraud!!.passed)
    }
}
