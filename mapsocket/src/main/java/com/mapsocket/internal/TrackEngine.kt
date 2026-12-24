package com.mapsocket.internal

import com.mapsocket.LocationFix
import com.mapsocket.MapSocketError
import com.mapsocket.TrackResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Filled in automatically on every track call. */
internal data class DeviceInfo(
    val deviceType: String = "Android",
    val deviceOS: String,
    val deviceMake: String,
    val deviceModel: String,
    /** `Build` fields look like an emulator; null when not checked. */
    val emulator: Boolean? = null,
    /** Best-effort root check; touches the file system, so it runs once, on first use. Null when not checked. */
    private val rootedCheck: (() -> Boolean)? = null,
) {
    val rooted: Boolean? by lazy { rootedCheck?.let { runCatching(it).getOrNull() } }
}

internal object IsoTime {
    /** ISO-8601 UTC with milliseconds, e.g. `2026-12-11T09:30:00.000Z`. (java.time needs API 26; minSdk is 23.) */
    fun format(millis: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date(millis))
    }
}

/** The device's time zone for the track body's `timeZone`. */
internal object TimeZones {
    /** Android's ids come from the IANA database; `GMT+05:30`-style custom zones aren't IANA names, so they're left out. */
    fun deviceDefault(): String? = runCatching { TimeZone.getDefault().id }.getOrNull()?.takeIf(::isSendable)

    fun isSendable(id: String): Boolean =
        id.isNotBlank() && id.length <= 64 && !id.startsWith("GMT+") && !id.startsWith("GMT-")

    /**
     * The API refused the `timeZone` it was sent: `400 invalid_input` with the message naming the field (the API
     * writes validation messages as "path: message").
     */
    fun isRejection(e: MapSocketError): Boolean = e.status == 400 && e.message.contains("timeZone")
}

internal object TrackBody {
    const val MAX_METADATA_KEYS = 32

    fun build(
        userId: String,
        fix: LocationFix,
        stopped: Boolean,
        foreground: Boolean,
        deviceId: String,
        device: DeviceInfo,
        description: String?,
        metadata: Map<String, Any?>?,
        timeZone: String? = null,
    ): JSONObject {
        val o = JSONObject()
            .put("userId", userId)
            .put("deviceId", deviceId)
            .put("latitude", fix.latitude)
            .put("longitude", fix.longitude)
        fix.accuracy?.let { o.put("accuracy", it) }
        fix.speed?.takeIf { it.isFinite() && it >= 0.0 }?.let { o.put("speed", it) }
        fix.course?.takeIf { it.isFinite() && it in 0.0..360.0 }?.let { o.put("course", it) }
        o.put("stopped", stopped)
            .put("foreground", foreground)
            .put("mocked", fix.mocked)
            .put("deviceType", device.deviceType)
            .put("deviceOS", device.deviceOS.take(64))
            .put("deviceMake", device.deviceMake.take(64))
            .put("deviceModel", device.deviceModel.take(64))
            .put("recordedAt", IsoTime.format(fix.recordedAtMillis))
        timeZone?.let { o.put("timeZone", it) }
        // Weak signals for the server-side fraud score; never acted on here.
        device.emulator?.let { o.put("emulator", it) }
        device.rooted?.let { o.put("rooted", it) }
        description?.let { o.put("description", it) }
        metadata?.let { o.put("metadata", kotlinToJson(it)) }
        return o
    }
}

internal sealed class TrackOutcome {
    /** Results for queued fixes that were replayed before this one, oldest first. */
    abstract val replayed: List<TrackResult>

    data class Sent(val result: TrackResult, override val replayed: List<TrackResult>) : TrackOutcome()
    data class Skipped(val reason: SkipReason, override val replayed: List<TrackResult> = emptyList()) : TrackOutcome()

    /** The call failed in a way worth retrying later; the fix is in the offline queue. */
    data class Queued(val error: MapSocketError, override val replayed: List<TrackResult>) : TrackOutcome()

    /** The call failed for good (bad request, bad key, plan limit…); nothing was queued. */
    data class Failed(val error: MapSocketError, override val replayed: List<TrackResult>) : TrackOutcome()
}

/**
 * The decision path from a location fix to `POST /v1/track`: skip rules, stationary detection, the offline queue and
 * replay. Pure Kotlin so it runs in JVM unit tests; the Android layer only turns `Location`s into [LocationFix]es.
 */
internal class TrackEngine(
    private val api: ApiClient,
    private val store: StateStore,
    private val queue: TrackQueue,
    private val device: DeviceInfo,
    private val detector: StationaryDetector = StationaryDetector(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val retry: RetryPolicy = RetryPolicy(),
    private val timeZone: () -> String? = TimeZones::deviceDefault,
) {
    private val mutex = Mutex()

    /** The API refused this device's `timeZone` once; leave it out for the rest of the process. */
    @Volatile
    internal var timeZoneRejected: Boolean = false
        private set

    /**
     * Handles one fix. [stopWhenStationary] comes from the tracking options; [force] (used by trackOnce) sends even
     * while stationary.
     */
    suspend fun process(
        fix: LocationFix,
        foreground: Boolean,
        stopWhenStationary: Boolean = false,
        force: Boolean = false,
    ): TrackOutcome = mutex.withLock {
        val userId = store.userId
            ?: return@withLock TrackOutcome.Failed(
                MapSocketError(0, MapSocketError.MISSING_USER_ID, "Call MapSocket.setUserId() before tracking."),
                emptyList(),
            )
        TrackRules.skipReason(fix, clock())?.let { return@withLock TrackOutcome.Skipped(it) }

        val previous = store.stationary
        val st = detector.update(previous, fix)
        if (!force && stopWhenStationary && st.stopped && !st.newAnchor && previous?.stoppedSent == true) {
            return@withLock TrackOutcome.Skipped(SkipReason.STATIONARY)
        }

        val body = TrackBody.build(
            userId = userId,
            fix = fix,
            stopped = st.stopped,
            foreground = foreground,
            deviceId = store.deviceId,
            device = device,
            description = store.description,
            metadata = store.metadata,
            timeZone = if (timeZoneRejected) null else timeZone(),
        )

        val replayed = mutableListOf<TrackResult>()
        val replayError = replayQueue(replayed)
        if (replayError != null) {
            // Keep the order: this fix goes behind the ones still waiting.
            queue.add(body)
            store.stationary = st.state.copy(stoppedSent = st.stopped)
            return@withLock TrackOutcome.Queued(replayError, replayed)
        }

        try {
            val json = sendTrack(body)
            store.stationary = st.state.copy(stoppedSent = st.stopped)
            TrackOutcome.Sent(JsonModels.trackResult(json, fix, st.stopped), replayed)
        } catch (e: MapSocketError) {
            if (retry.isRetryable(e)) {
                queue.add(body)
                store.stationary = st.state.copy(stoppedSent = st.stopped)
                TrackOutcome.Queued(e, replayed)
            } else {
                store.stationary = st.state
                TrackOutcome.Failed(e, replayed)
            }
        }
    }

    /** Sends whatever is queued, oldest first. Public for "replay now" triggers (e.g. connectivity coming back). */
    suspend fun flush(): Pair<List<TrackResult>, MapSocketError?> = mutex.withLock {
        val replayed = mutableListOf<TrackResult>()
        val error = replayQueue(replayed)
        replayed to error
    }

    /** Returns the retryable error that stopped the replay, or null when the queue is empty. */
    private suspend fun replayQueue(into: MutableList<TrackResult>): MapSocketError? {
        while (true) {
            val body = queue.peek() ?: return null
            try {
                val json = sendTrack(body)
                queue.removeFirst()
                into += JsonModels.trackResult(json, fixOf(body), body.optBoolean("stopped"))
            } catch (e: MapSocketError) {
                if (retry.isRetryable(e)) return e
                // The API rejected it for good; it will never succeed, so drop it and go on.
                queue.removeFirst()
            }
        }
    }

    /**
     * `POST /v1/track`. If the API refuses the `timeZone` (an id its time zone database doesn't know), the field is
     * dropped: this call is sent once more without it, and later calls leave it out. The same value would only be
     * refused again, so it is never retried as is.
     */
    private suspend fun sendTrack(body: JSONObject): JSONObject {
        if (timeZoneRejected) body.remove("timeZone")
        return try {
            api.track(body)
        } catch (e: MapSocketError) {
            if (!body.has("timeZone") || !TimeZones.isRejection(e)) throw e
            Logger.w("The API refused timeZone \"${body.opt("timeZone")}\"; sending track calls without it.")
            timeZoneRejected = true
            body.remove("timeZone")
            api.track(body)
        }
    }

    private fun fixOf(body: JSONObject): LocationFix? = runCatching {
        LocationFix(
            latitude = body.getDouble("latitude"),
            longitude = body.getDouble("longitude"),
            accuracy = body.dbl("accuracy"),
            recordedAtMillis = parseIso(body.optString("recordedAt")) ?: 0L,
            speed = body.dbl("speed"),
            mocked = body.optBoolean("mocked"),
            course = body.dbl("course"),
        )
    }.getOrNull()

    private fun parseIso(s: String): Long? = runCatching {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        f.parse(s)?.time
    }.getOrNull()
}
