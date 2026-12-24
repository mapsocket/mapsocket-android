package com.mapsocket

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MapSocketReceiverTest {
    private fun roundTrip(fix: LocationFix): LocationFix {
        val u = LocationUpdate(location = fix, stopped = false, status = LocationUpdateStatus.SENT)
        return MapSocketReceiver.locationUpdateFromJson(MapSocketReceiver.locationUpdateToJson(u)).location
    }

    @Test fun courseSurvivesTheBroadcast() {
        val fix = LocationFix(38.7, -9.1, 10.0, 1_765_440_000_000L, speed = 4.5, mocked = false, course = 182.0)
        assertEquals(fix, roundTrip(fix))
    }

    @Test fun missingCourseStaysNull() {
        assertNull(roundTrip(LocationFix(38.7, -9.1, recordedAtMillis = 1_765_440_000_000L)).course)
    }
}
