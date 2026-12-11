package com.mapsocket.sample

import android.content.Context
import android.util.Log
import com.mapsocket.GeoEvent
import com.mapsocket.MapSocketError
import com.mapsocket.MapSocketReceiver
import com.mapsocket.TrackedUser

/** Runs even when MapSocket woke the app in the background to handle a location. */
class SampleReceiver : MapSocketReceiver() {
    override fun onEventsReceived(context: Context, events: List<GeoEvent>, user: TrackedUser?) {
        events.forEach { Log.i("MapSocketSample", "${it.rawType} ${it.geofence?.description ?: ""}") }
    }

    override fun onError(context: Context, error: MapSocketError) {
        Log.w("MapSocketSample", "MapSocket error ${error.code}: ${error.message}")
    }
}
