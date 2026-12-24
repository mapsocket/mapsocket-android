package com.mapsocket

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * Receives MapSocket results even when the app was started in the background just to handle a location.
 * Subclass it, override what you need, and declare it in your manifest:
 *
 * ```xml
 * <receiver android:name=".MyMapSocketReceiver" android:exported="false">
 *     <intent-filter>
 *         <action android:name="com.mapsocket.action.EVENTS" />
 *         <action android:name="com.mapsocket.action.LOCATION" />
 *         <action android:name="com.mapsocket.action.ERROR" />
 *     </intent-filter>
 * </receiver>
 * ```
 *
 * The SDK sends these broadcasts to your own package only. Callbacks run on the main thread; keep them short.
 */
public abstract class MapSocketReceiver : BroadcastReceiver() {

    /** Events (geofence entries, trip arrivals…) from one track call, with the user after it. */
    public open fun onEventsReceived(context: Context, events: List<GeoEvent>, user: TrackedUser?) {}

    /** Every fix the SDK handled, sent or not. */
    public open fun onLocationUpdated(context: Context, update: LocationUpdate) {}

    /** A background tracking error. */
    public open fun onError(context: Context, error: MapSocketError) {}

    final override fun onReceive(context: Context, intent: Intent) {
        try {
            when (intent.action) {
                ACTION_EVENTS -> {
                    val result = TrackResult.fromJson(intent.getStringExtra(EXTRA_RESULT) ?: return)
                    onEventsReceived(context, result.events, result.user)
                }
                ACTION_LOCATION -> {
                    val update = locationUpdateFromJson(intent.getStringExtra(EXTRA_LOCATION) ?: return)
                    onLocationUpdated(context, update)
                }
                ACTION_ERROR -> {
                    val retryAfter = intent.getLongExtra(EXTRA_RETRY_AFTER, -1L)
                    onError(
                        context,
                        MapSocketError(
                            status = intent.getIntExtra(EXTRA_STATUS, 0),
                            code = intent.getStringExtra(EXTRA_CODE) ?: "unknown",
                            message = intent.getStringExtra(EXTRA_MESSAGE).orEmpty(),
                            retryAfter = if (retryAfter >= 0) retryAfter else null,
                        ),
                    )
                }
            }
        } catch (_: org.json.JSONException) {
            // A malformed broadcast isn't worth crashing the app over.
        }
    }

    public companion object {
        public const val ACTION_EVENTS: String = "com.mapsocket.action.EVENTS"
        public const val ACTION_LOCATION: String = "com.mapsocket.action.LOCATION"
        public const val ACTION_ERROR: String = "com.mapsocket.action.ERROR"

        /** The `POST /v1/track` response JSON (see [TrackResult.fromJson]). */
        public const val EXTRA_RESULT: String = "com.mapsocket.extra.RESULT"

        /** A [LocationUpdate] as JSON. */
        public const val EXTRA_LOCATION: String = "com.mapsocket.extra.LOCATION"
        public const val EXTRA_STATUS: String = "com.mapsocket.extra.STATUS"
        public const val EXTRA_CODE: String = "com.mapsocket.extra.CODE"
        public const val EXTRA_MESSAGE: String = "com.mapsocket.extra.MESSAGE"
        public const val EXTRA_RETRY_AFTER: String = "com.mapsocket.extra.RETRY_AFTER"

        internal fun locationUpdateToJson(u: LocationUpdate): String = JSONObject()
            .put("latitude", u.location.latitude)
            .put("longitude", u.location.longitude)
            .put("accuracy", u.location.accuracy ?: JSONObject.NULL)
            .put("recordedAtMillis", u.location.recordedAtMillis)
            .put("speed", u.location.speed ?: JSONObject.NULL)
            .put("mocked", u.location.mocked)
            .put("course", u.location.course ?: JSONObject.NULL)
            .put("stopped", u.stopped)
            .put("status", u.status.name)
            .put("skipReason", u.skipReason ?: JSONObject.NULL)
            .toString()

        internal fun locationUpdateFromJson(json: String): LocationUpdate {
            val o = JSONObject(json)
            val fix = LocationFix(
                latitude = o.getDouble("latitude"),
                longitude = o.getDouble("longitude"),
                accuracy = if (o.isNull("accuracy")) null else o.getDouble("accuracy"),
                recordedAtMillis = o.getLong("recordedAtMillis"),
                speed = if (o.isNull("speed")) null else o.getDouble("speed"),
                mocked = o.optBoolean("mocked"),
                course = if (o.isNull("course")) null else o.getDouble("course"),
            )
            return LocationUpdate(
                location = fix,
                stopped = o.optBoolean("stopped"),
                status = runCatching { LocationUpdateStatus.valueOf(o.getString("status")) }
                    .getOrDefault(LocationUpdateStatus.SENT),
                skipReason = if (o.isNull("skipReason")) null else o.getString("skipReason"),
            )
        }
    }
}
