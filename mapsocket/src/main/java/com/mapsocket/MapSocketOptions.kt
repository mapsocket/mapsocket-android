package com.mapsocket

import com.mapsocket.internal.DEFAULT_BASE_URL
import com.mapsocket.internal.DEFAULT_TIMEOUT_MILLIS

/** How much the SDK writes to Logcat (tag `MapSocket`). */
public enum class LogLevel { NONE, ERROR, WARNING, INFO, DEBUG }

/**
 * Options for [MapSocket.initialize].
 *
 * @property baseUrl the API origin, without `/v1`.
 * @property logLevel Logcat verbosity.
 * @property timeoutMillis per-request timeout.
 * @property attestation device attestation with Google Play Integrity, for MapSocket's fraud checks. Off by default.
 *   When on, the SDK asks MapSocket for a challenge, gets a Play Integrity token for it and sends it back, off the main
 *   thread: at start-up, again shortly before the verdict expires, and with backoff after errors. Tracking never
 *   waits for it.
 *   Needs pay as you go (not the free Sandbox), the setup in the README (Google Cloud project, service account,
 *   package name in the dashboard) and Android 7.0 (API 24) or later; on older devices it does nothing.
 * @property cloudProjectNumber the Google Cloud project number with the Play Integrity API, sent with each token
 *   request. Google requires it for apps distributed only outside Google Play; apps on Google Play use the project
 *   linked in the Play Console and can leave it null.
 */
public data class MapSocketOptions @JvmOverloads constructor(
    val baseUrl: String = DEFAULT_BASE_URL,
    val logLevel: LogLevel = LogLevel.WARNING,
    val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    val attestation: Boolean = false,
    val cloudProjectNumber: Long? = null,
)

/** What happened to one location fix. */
public enum class LocationUpdateStatus {
    /** Sent to MapSocket. */
    SENT,

    /** Couldn't be sent (offline, rate limited, server error); queued and replayed later in order. */
    QUEUED,

    /** Not sent: too old, too inaccurate, or stationary with `stopWhenStationary`. */
    SKIPPED,

    /** Rejected for good (bad request, bad key, plan limit); not queued. */
    FAILED,
}

/**
 * One location fix and what the SDK did with it.
 *
 * @property stopped the SDK judged the device stationary (`stopped=true` was or would have been sent).
 * @property skipReason why it was skipped, when [status] is [LocationUpdateStatus.SKIPPED].
 */
public data class LocationUpdate(
    val location: LocationFix,
    val stopped: Boolean,
    val status: LocationUpdateStatus,
    val skipReason: String? = null,
)

/** Callback for [MapSocket.trackOnce]: exactly one of [result] and [error] is non-null. Runs on the main thread. */
public fun interface TrackCallback {
    public fun onComplete(result: TrackResult?, error: MapSocketError?)
}

/**
 * Plain callbacks for apps (and React Native / Flutter bridges) that don't collect Flows. Called on the main thread
 * while the process is alive; for events delivered while the app is closed use [MapSocketReceiver].
 */
public interface MapSocketListener {
    /** Events (geofence entries, trip arrivals…) from one track call. */
    public fun onEvents(events: List<GeoEvent>, user: TrackedUser?) {}

    /** Every fix the SDK handled, sent or not. */
    public fun onLocationUpdated(update: LocationUpdate) {}

    /** Background tracking errors. Errors from calls you make are thrown to you instead. */
    public fun onError(error: MapSocketError) {}
}
