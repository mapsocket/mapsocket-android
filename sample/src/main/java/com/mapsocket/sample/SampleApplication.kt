package com.mapsocket.sample

import android.app.Application
import com.mapsocket.LogLevel
import com.mapsocket.MapSocket
import com.mapsocket.MapSocketOptions

class SampleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Replace with your project's publishable key from the MapSocket dashboard. Never put an sk_ key in an app.
        MapSocket.initialize(this, PUBLISHABLE_KEY, MapSocketOptions(logLevel = LogLevel.DEBUG))
    }

    companion object {
        const val PUBLISHABLE_KEY = "pk_live_example"
    }
}
