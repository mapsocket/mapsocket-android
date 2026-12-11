package com.mapsocket.internal

import com.mapsocket.Coordinate
import com.mapsocket.ElevationUnits
import com.mapsocket.LocationFix
import com.mapsocket.TripOptions
import com.mapsocket.TripStatus
import com.mapsocket.TripUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs against the real API only when MAPSOCKET_LIVE_PK is set (a publishable key for a test project that has a
 * 150 m circle geofence tagged "sdk-test" at 38.7101, -9.1405). Skipped otherwise.
 */
class LiveApiTest {
    @Test fun trackContextElevationPlacesTrips() = runBlocking {
        val pk = System.getenv("MAPSOCKET_LIVE_PK")
        assumeTrue("MAPSOCKET_LIVE_PK not set", !pk.isNullOrEmpty())
        val base = System.getenv("MAPSOCKET_BASE_URL") ?: "https://api.mapsocket.com"
        val api = ApiClient(
            ApiConfig(pk!!, baseUrl = base, timeoutMillis = 10_000, userAgent = "mapsocket-android/0.1.0"),
            transport = UrlConnectionTransport(),
            retry = RetryPolicy(),
            ioDispatcher = Dispatchers.IO,
        )
        val user = "sdk-android-${System.currentTimeMillis() / 1000}"
        val store = InMemoryStateStore().apply { userId = user }
        val engine = TrackEngine(api, store, TrackQueue(InMemoryQueueStorage()), DeviceInfo(deviceOS = "Android 15", deviceMake = "Google", deviceModel = "Pixel 9"))
        val now = System.currentTimeMillis()
        engine.process(LocationFix(38.7300, -9.1405, 10.0, now, null, false), foreground = true)
        val inside = engine.process(LocationFix(38.7102, -9.1404, 10.0, now + 1, null, false), foreground = true)
        assertTrue("expected Sent, got $inside", inside is TrackOutcome.Sent)
        val events = (inside as TrackOutcome.Sent).result.events.map { it.rawType }
        assertTrue("expected an entry event, got $events", "user.entered_geofence" in events)

        assertTrue(api.context(38.7102, -9.1404).geofences.isNotEmpty())
        val el = api.elevation(listOf(Coordinate(27.9881, 86.925)), ElevationUnits.METERS)
        assertTrue((el.elevations.first().elevation ?: 0.0) > 8000)
        api.searchPlaces(38.7102, -9.1404, radius = 1000.0, limit = 3)
        api.createTrip(user, TripOptions("trip-$user", destinationGeofenceTag = "sdk-test", destinationGeofenceExternalId = "android"))
        api.updateTrip("trip-$user", TripUpdate(TripStatus.COMPLETED))
        Unit
    }
}
