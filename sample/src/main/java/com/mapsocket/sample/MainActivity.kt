package com.mapsocket.sample

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.mapsocket.MapSocket
import com.mapsocket.MapSocketError
import com.mapsocket.TrackingOptions
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var log: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val userId = EditText(this).apply {
            hint = "User id"
            setText(MapSocket.getUserId() ?: "sample-user")
        }
        column.addView(userId, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        fun button(label: String, action: () -> Unit) {
            column.addView(
                Button(this).apply {
                    text = label
                    setOnClickListener { action() }
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
            )
        }
        button("Request permissions") {
            if (!MapSocket.requestPermissions(this, background = true)) append("All permissions granted.")
        }
        button("Set user id") {
            MapSocket.setUserId(userId.text.toString().trim())
            append("User id set to ${MapSocket.getUserId()}")
        }
        button("Track once") {
            scope.launch {
                try {
                    val result = MapSocket.trackOnce()
                    append("Tracked: ${result.events.size} events, in ${result.geofences.size} geofences")
                } catch (e: MapSocketError) {
                    append("trackOnce failed: ${e.code} ${e.message}")
                }
            }
        }
        button("Start tracking (responsive)") { start(TrackingOptions.RESPONSIVE) }
        button("Start tracking (continuous)") { start(TrackingOptions.CONTINUOUS) }
        button("Stop tracking") {
            MapSocket.stopTracking()
            append("Tracking stopped")
        }
        log = TextView(this)
        column.addView(log)
        setContentView(ScrollView(this).apply { addView(column) })

        append("Tracking: ${MapSocket.isTracking()}")
        scope.launch { MapSocket.events.collect { append("Event: ${it.rawType} ${it.geofence?.description ?: ""}") } }
        scope.launch {
            MapSocket.locations.collect {
                append("Location ${it.location.latitude}, ${it.location.longitude}: ${it.status}, stopped=${it.stopped}")
            }
        }
        scope.launch { MapSocket.errors.collect { append("Error: ${it.code} ${it.message}") } }
    }

    private fun start(options: TrackingOptions) {
        try {
            MapSocket.startTracking(options)
            append("Tracking started (${options.preset})")
        } catch (e: MapSocketError) {
            append("startTracking failed: ${e.code} ${e.message}")
        }
    }

    private fun append(line: String) {
        log.append(line + "\n")
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
