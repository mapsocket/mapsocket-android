package com.mapsocket

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.mapsocket.internal.AndroidLocation
import com.mapsocket.internal.ApiClient
import com.mapsocket.internal.ApiConfig
import com.mapsocket.internal.AttestationGate
import com.mapsocket.internal.AttestationSchedule
import com.mapsocket.internal.Attestor
import com.mapsocket.internal.DEFAULT_BASE_URL
import com.mapsocket.internal.DEFAULT_TIMEOUT_MILLIS
import com.mapsocket.internal.DeviceInfo
import com.mapsocket.internal.EmulatorCheck
import com.mapsocket.internal.FileQueueStorage
import com.mapsocket.internal.KeyValidator
import com.mapsocket.internal.Logger
import com.mapsocket.internal.MapSocketForegroundService
import com.mapsocket.internal.PlayIntegrityProvider
import com.mapsocket.internal.PrefsStateStore
import com.mapsocket.internal.RootCheck
import com.mapsocket.internal.SkipReason
import com.mapsocket.internal.StateStore
import com.mapsocket.internal.TrackBody
import com.mapsocket.internal.TrackEngine
import com.mapsocket.internal.TrackOutcome
import com.mapsocket.internal.TrackQueue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * The MapSocket Android SDK.
 *
 * ```kotlin
 * MapSocket.initialize(context, "pk_live_example")
 * MapSocket.setUserId("courier-118")
 * val result = MapSocket.trackOnce()
 * MapSocket.startTracking(TrackingOptions.RESPONSIVE)
 * ```
 *
 * Results arrive as Flows ([events], [locations], [errors]), through [addListener], and — when the app was started in
 * the background — through a [MapSocketReceiver] subclass declared in the manifest.
 */
public object MapSocket {
    /** The SDK version, also sent in the `User-Agent`. */
    public const val VERSION: String = BuildConfig.SDK_VERSION

    /** Background work. The handler logs anything that escapes a job instead of letting it crash the app. */
    internal val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Logger.e("Unexpected error in MapSocket background work", e) },
    )
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    /** One attestation run at a time, across rebuilds of the SDK in this process (the running run's token). */
    private val attestationRunning = AtomicReference<Any?>(null)

    @Volatile private var appContext: Context? = null
    @Volatile private var store: StateStore? = null
    @Volatile private var api: ApiClient? = null
    @Volatile private var engine: TrackEngine? = null
    @Volatile private var attestor: Attestor? = null

    private val listeners = CopyOnWriteArrayList<MapSocketListener>()

    private val _events = MutableSharedFlow<GeoEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _locations =
        MutableSharedFlow<LocationUpdate>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _errors =
        MutableSharedFlow<MapSocketError>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Every event from every track call (trackOnce, background tracking and replayed offline fixes). */
    @JvmStatic
    public val events: SharedFlow<GeoEvent> = _events.asSharedFlow()

    /** Every location fix the SDK handled, with what happened to it. */
    @JvmStatic
    public val locations: SharedFlow<LocationUpdate> = _locations.asSharedFlow()

    /** Background tracking errors. Errors from calls you make are thrown to you instead. */
    @JvmStatic
    public val errors: SharedFlow<MapSocketError> = _errors.asSharedFlow()

    /* ---------------- setup ---------------- */

    /**
     * Sets the SDK up. Call it once, early (e.g. in `Application.onCreate`). Secret (`sk_`) keys are refused.
     * If tracking was on before the app was closed, it resumes.
     *
     * @throws MapSocketError [MapSocketError.SECRET_KEY_NOT_ALLOWED] for an `sk_` key, [MapSocketError.INVALID_KEY]
     *   for anything that isn't a `pk_` key.
     */
    @JvmStatic
    @JvmOverloads
    public fun initialize(context: Context, publishableKey: String, options: MapSocketOptions = MapSocketOptions()) {
        KeyValidator.requirePublishable(publishableKey)
        options.cloudProjectNumber?.let { validate(it > 0, "cloudProjectNumber must be a positive Google Cloud project number.") }
        val ctx = context.applicationContext ?: context
        synchronized(lock) {
            // Before the reset below: a run from the old setup still going must not write its schedule over it.
            retireAttestor()
            val s = stateStore(ctx)
            val key = publishableKey.trim()
            AttestationSchedule.resetForSetup(s, key, options.baseUrl, options.cloudProjectNumber, options.attestation)
            s.publishableKey = key
            s.baseUrl = options.baseUrl
            s.timeoutMillis = options.timeoutMillis
            s.logLevel = options.logLevel.name
            s.attestationEnabled = options.attestation
            s.cloudProjectNumber = options.cloudProjectNumber
            build(ctx, s, startAttestation = true)
        }
        Logger.i("Initialized MapSocket $VERSION")
        resumeTrackingIfEnabled(ctx)
    }

    /** Whether [initialize] has run in this process (or the SDK restored itself for background work). */
    @JvmStatic
    public fun isInitialized(): Boolean = engine != null

    /* ---------------- user ---------------- */

    /**
     * The id MapSocket knows this user (or device) by, 1–128 characters. Required before tracking; kept across
     * launches. Pass null to clear it.
     */
    @JvmStatic
    public fun setUserId(userId: String?) {
        if (userId != null) validate(userId.isNotEmpty() && userId.length <= 128, "userId must be 1–128 characters.")
        val s = requireStore()
        if (s.userId != userId) s.stationary = null
        s.userId = userId
        if (userId != null) attestor?.maybeStart(scope)
    }

    @JvmStatic
    public fun getUserId(): String? = requireStore().userId

    /** A description stored with the user (≤ 256 characters). Null clears it. */
    @JvmStatic
    public fun setDescription(description: String?) {
        if (description != null) validate(description.length <= 256, "description can be at most 256 characters.")
        requireStore().description = description
    }

    @JvmStatic
    public fun getDescription(): String? = requireStore().description

    /** Custom data stored with the user (≤ 32 keys; JSON-compatible values). Null clears it. */
    @JvmStatic
    public fun setMetadata(metadata: Map<String, Any?>?) {
        if (metadata != null) {
            validate(metadata.size <= TrackBody.MAX_METADATA_KEYS, "metadata can have at most 32 keys.")
        }
        requireStore().metadata = metadata
    }

    @JvmStatic
    public fun getMetadata(): Map<String, Any?>? = requireStore().metadata

    /** A random id the SDK generated for this install, sent as `deviceId`. */
    @JvmStatic
    public fun getDeviceId(): String = requireStore().deviceId

    /* ---------------- permissions ---------------- */

    /**
     * Asks for the next step of location permissions (see [MapSocketPermissions]). Pass `background = true` to go on
     * to "Allow all the time" once foreground access is granted. Returns false when nothing needed asking.
     */
    @JvmStatic
    @JvmOverloads
    public fun requestPermissions(activity: Activity, background: Boolean = false): Boolean =
        MapSocketPermissions.request(activity, background)

    /* ---------------- tracking ---------------- */

    /**
     * Gets one fresh location and sends it (one `POST /v1/track`). Queued fixes from earlier failures are sent first,
     * in order.
     *
     * @throws MapSocketError on failure. When the failure was the network, a rate limit or a server error the fix is
     *   also queued and sent later; [MapSocketError.LOCATION_SKIPPED] when the fix was too inaccurate.
     */
    @JvmStatic
    public suspend fun trackOnce(): TrackResult {
        val ctx = requireContext()
        val engine = requireEngine()
        if (requireStore().userId == null) {
            throw MapSocketError(0, MapSocketError.MISSING_USER_ID, "Call MapSocket.setUserId() before tracking.")
        }
        if (!MapSocketPermissions.hasLocationPermission(ctx)) {
            throw MapSocketError(0, MapSocketError.PERMISSION_DENIED, "Location permission isn't granted.")
        }
        val location = try {
            AndroidLocation.currentLocation(ctx, DesiredAccuracy.HIGH)
        } catch (e: SecurityException) {
            throw MapSocketError(0, MapSocketError.PERMISSION_DENIED, "Location permission isn't granted.", cause = e)
        } ?: throw MapSocketError(0, MapSocketError.LOCATION_UNAVAILABLE, "The device couldn't get a location.")
        val fix = AndroidLocation.toFix(location)
        val outcome = engine.process(fix, AndroidLocation.isAppInForeground(), force = true)
        attestor?.maybeStart(scope)
        deliver(ctx, fix, outcome, reportErrors = false)
        return when (outcome) {
            is TrackOutcome.Sent -> outcome.result
            is TrackOutcome.Skipped ->
                throw MapSocketError(0, MapSocketError.LOCATION_SKIPPED, outcome.reason.message)
            is TrackOutcome.Queued -> throw outcome.error
            is TrackOutcome.Failed -> throw outcome.error
        }
    }

    /** [trackOnce] for callers without coroutines. [callback] runs on the main thread. */
    @JvmStatic
    public fun trackOnce(callback: TrackCallback) {
        scope.launch {
            val (result, error) = try {
                trackOnce() to null
            } catch (e: MapSocketError) {
                null to e
            } catch (e: Exception) {
                null to MapSocketError(0, "unknown", e.message ?: e.javaClass.simpleName, cause = e)
            }
            main.post { callback.onComplete(result, error) }
        }
    }

    /**
     * Starts background tracking with a preset ([TrackingOptions.EFFICIENT], [TrackingOptions.RESPONSIVE],
     * [TrackingOptions.CONTINUOUS]) or custom options. The choice is kept, and tracking resumes after the app restarts
     * and after a reboot. Background updates while the app is closed need
     * [ACCESS_BACKGROUND_LOCATION][MapSocketPermissions.hasBackgroundLocationPermission] — or `continuous`, whose
     * foreground service keeps the app running.
     *
     * @throws MapSocketError [MapSocketError.MISSING_USER_ID] or [MapSocketError.PERMISSION_DENIED].
     */
    @JvmStatic
    @JvmOverloads
    public fun startTracking(options: TrackingOptions = TrackingOptions.RESPONSIVE) {
        val ctx = requireContext()
        val s = requireStore()
        if (s.userId == null) {
            throw MapSocketError(0, MapSocketError.MISSING_USER_ID, "Call MapSocket.setUserId() before tracking.")
        }
        if (!MapSocketPermissions.hasLocationPermission(ctx)) {
            throw MapSocketError(0, MapSocketError.PERMISSION_DENIED, "Location permission isn't granted.")
        }
        s.trackingOptions = options.toJson().toString()
        s.trackingEnabled = true
        startUpdates(ctx, options)
        Logger.i("Tracking started (${options.preset}).")
    }

    /** Stops background tracking and forgets that it was on. */
    @JvmStatic
    public fun stopTracking() {
        val ctx = requireContext()
        requireStore().trackingEnabled = false
        stopUpdates(ctx)
        Logger.i("Tracking stopped.")
    }

    /** Whether background tracking is on (kept across launches). */
    @JvmStatic
    public fun isTracking(): Boolean = store?.trackingEnabled ?: false

    /** The options tracking runs with, or null when it has never been started. */
    @JvmStatic
    public fun getTrackingOptions(): TrackingOptions? = TrackingOptions.fromJson(store?.trackingOptions)

    /* ---------------- listeners ---------------- */

    @JvmStatic
    public fun addListener(listener: MapSocketListener) {
        listeners.addIfAbsent(listener)
    }

    @JvmStatic
    public fun removeListener(listener: MapSocketListener) {
        listeners.remove(listener)
    }

    /* ---------------- context, places, elevation ---------------- */

    /** What is at a point (geofences, place, country, state) without tracking anyone. `GET /v1/context`. */
    @JvmStatic
    public suspend fun getContext(latitude: Double, longitude: Double): ContextResult =
        requireApi().context(latitude, longitude)

    /**
     * Places near a point. `GET /v1/search/places`.
     *
     * @param radius meters, up to 10,000.
     * @param limit 1–100.
     * @param chains chain slugs to filter on.
     * @param categories categories to filter on.
     */
    @JvmStatic
    public suspend fun searchPlaces(
        latitude: Double,
        longitude: Double,
        radius: Double? = null,
        limit: Int? = null,
        chains: List<String>? = null,
        categories: List<String>? = null,
    ): List<Place> = requireApi().searchPlaces(latitude, longitude, radius, limit, chains, categories)

    /** Ground elevation for 1–100 points. `GET /v1/elevation`. */
    @JvmStatic
    public suspend fun getElevation(
        points: List<Coordinate>,
        units: ElevationUnits = ElevationUnits.METERS,
    ): ElevationResult = requireApi().elevation(points, units)

    /**
     * The elevation profile along a line: evenly spaced samples, the line's length, the lowest and highest point, and
     * the total ascent and descent. `POST /v1/elevation/profile`; one API call, whatever the line's length.
     *
     * @param line 2–1,000 points, in order.
     * @param samples how many samples (2–100, the first at the start and the last at the end). Give at most one of
     *   [samples] and [spacing]; with neither, the API takes 100 samples.
     * @param spacing meters between samples (at least 1), plus one at the end; more than 100 samples that way is a 400
     *   that names the smallest spacing that fits.
     * @param units for the elevations and totals; distances and [ElevationProfile.length] are always meters.
     * @throws MapSocketError [MapSocketError.INVALID_REQUEST] for a line of the wrong size, both [samples] and
     *   [spacing], or values out of range, before anything is sent.
     */
    @JvmStatic
    public suspend fun getElevationProfile(
        line: List<Coordinate>,
        samples: Int? = null,
        spacing: Double? = null,
        units: ElevationUnits = ElevationUnits.METERS,
    ): ElevationProfile = requireApi().elevationProfile(line, null, null, samples, spacing, units)

    /**
     * [getElevationProfile] for a line as an encoded polyline (Google's encoding), such as a routing engine returns.
     *
     * @param polyline 2–1,000 points, at most 20,000 characters.
     * @param precision the decimal places it was encoded with: 5 (the API's default) or 6.
     */
    @JvmStatic
    public suspend fun getElevationProfile(
        polyline: String,
        precision: Int? = null,
        samples: Int? = null,
        spacing: Double? = null,
        units: ElevationUnits = ElevationUnits.METERS,
    ): ElevationProfile = requireApi().elevationProfile(null, polyline, precision, samples, spacing, units)

    /* ---------------- geofences ---------------- */

    /**
     * The project's geofences near a point, nearest first, each with its [Geofence.distance] (meters to its edge, 0
     * inside). `GET /v1/search/geofences`.
     *
     * @param radius meters, 1–50,000 (default 1,000).
     * @param tags only geofences with one of these tags.
     * @param limit 1–100 (default 50).
     */
    @JvmStatic
    public suspend fun searchGeofences(
        latitude: Double,
        longitude: Double,
        radius: Double? = null,
        tags: List<String>? = null,
        limit: Int? = null,
    ): List<Geofence> = requireApi().searchGeofences(latitude, longitude, radius, tags, limit)

    /**
     * Which of the project's enabled geofences each point is inside, without tracking anyone or firing events.
     * `POST /v1/geofences/check`; one API call for up to 1,000 points. Results come in the order of [points].
     *
     * @param tag only geofences with this tag.
     * @throws MapSocketError [MapSocketError.INVALID_REQUEST] for no points, more than 1,000, or a coordinate off
     *   the globe, before anything is sent.
     */
    @JvmStatic
    public suspend fun checkPoints(points: List<CheckPoint>, tag: String? = null): List<PointCheckResult> =
        requireApi().checkPoints(points, tag)

    /**
     * Whether a point is inside one geofence, and how far it is from its edge, without tracking anyone or firing
     * events. `GET /v1/geofences/{tag}/{externalId}/check`. It checks a disabled geofence too.
     *
     * @throws MapSocketError 404 `not_found` when the project has no such geofence.
     */
    @JvmStatic
    public suspend fun checkGeofence(
        tag: String,
        externalId: String,
        latitude: Double,
        longitude: Double,
    ): GeofenceCheckResult = requireApi().checkGeofence(tag, externalId, latitude, longitude)

    /* ---------------- trips ---------------- */

    /**
     * Starts a single-destination trip for the current user. `POST /v1/trips`. The trip becomes the active one.
     *
     * Trips with stops, and trips linked to your project and task ids, need a secret key: start those from your
     * server. The app sees their stops and ids in [Trip] (from [updateTrip] and in [TrackedUser.trip]). Starting
     * again, from the app, a trip that has stops or is linked to a task (same `externalId`) is a 403
     * `secret_key_required`.
     */
    @JvmStatic
    public suspend fun startTrip(options: TripOptions): TripResult {
        val s = requireStore()
        val userId = s.userId
            ?: throw MapSocketError(0, MapSocketError.MISSING_USER_ID, "Call MapSocket.setUserId() before starting a trip.")
        val result = requireApi().createTrip(userId, options)
        s.activeTripId = result.trip.id
        deliverEvents(requireContext(), result.events, null, null)
        return result
    }

    /**
     * Updates a trip. `PATCH /v1/trips/{id}`; [tripId] is the trip's id or your externalId, defaulting to the active
     * trip.
     *
     * For a trip with stops, setting [TripStatus.ARRIVED] from the app is a 403 `secret_key_required` (it would skip
     * the stops not yet reached), and changing its destination is a 400 (the destination is its last stop). The
     * stops are reached as the user tracks; completing or canceling works as usual.
     */
    @JvmStatic
    @JvmOverloads
    public suspend fun updateTrip(update: TripUpdate, tripId: String? = null): TripResult {
        val s = requireStore()
        val id = tripId ?: s.activeTripId
            ?: throw MapSocketError(0, MapSocketError.INVALID_REQUEST, "No active trip; pass a trip id.")
        val result = requireApi().updateTrip(id, update)
        val status = result.trip.status
        if (status == TripStatus.COMPLETED || status == TripStatus.CANCELED || status == TripStatus.EXPIRED) {
            if (s.activeTripId == result.trip.id || s.activeTripId == id) s.activeTripId = null
        }
        deliverEvents(requireContext(), result.events, null, null)
        return result
    }

    /** Marks a trip completed (default: the active trip). */
    @JvmStatic
    @JvmOverloads
    public suspend fun completeTrip(tripId: String? = null): TripResult =
        updateTrip(TripUpdate(TripStatus.COMPLETED), tripId)

    /** Cancels a trip (default: the active trip). */
    @JvmStatic
    @JvmOverloads
    public suspend fun cancelTrip(tripId: String? = null): TripResult =
        updateTrip(TripUpdate(TripStatus.CANCELED), tripId)

    /** The id of the trip started with [startTrip] and not yet completed or canceled. */
    @JvmStatic
    public fun getActiveTripId(): String? = store?.activeTripId

    /* ---------------- internals ---------------- */

    private fun validate(ok: Boolean, message: String) {
        if (!ok) throw MapSocketError(0, MapSocketError.INVALID_REQUEST, message)
    }

    private fun stateStore(ctx: Context): StateStore =
        store ?: PrefsStateStore(ctx.getSharedPreferences(PrefsStateStore.FILE, Context.MODE_PRIVATE)).also { store = it }

    private fun build(ctx: Context, s: StateStore, startAttestation: Boolean) {
        val key = s.publishableKey ?: return
        Logger.level = runCatching { LogLevel.valueOf(s.logLevel ?: "") }.getOrDefault(LogLevel.WARNING)
        val client = ApiClient(
            ApiConfig(
                publishableKey = key,
                baseUrl = s.baseUrl ?: DEFAULT_BASE_URL,
                timeoutMillis = s.timeoutMillis.takeIf { it > 0 } ?: DEFAULT_TIMEOUT_MILLIS,
                userAgent = "mapsocket-android/$VERSION",
            ),
        )
        val device = DeviceInfo(
            deviceOS = "Android ${Build.VERSION.RELEASE}",
            deviceMake = Build.MANUFACTURER ?: "unknown",
            deviceModel = Build.MODEL ?: "unknown",
            emulator = runCatching { EmulatorCheck.fromBuild() }.getOrNull(),
            rootedCheck = RootCheck::fromDevice,
        )
        // The root check stats a few files: run it off the caller's thread now so no track call waits for it.
        scope.launch { device.rooted }
        val queue = TrackQueue(FileQueueStorage(File(ctx.filesDir, "mapsocket/track-queue.json")))
        appContext = ctx
        api = client
        engine = TrackEngine(client, s, queue, device)
        retireAttestor()
        attestor = attestorFor(ctx, s, client)
        // Start-up: attest now if due. Off the caller's thread; tracking never waits for it.
        if (startAttestation) attestor?.maybeStart(scope)
    }

    /** Cancels the current Attestor's run, frees the one-run slot, and makes anything it would still save a no-op. */
    private fun retireAttestor() {
        attestor?.retire()
        attestor = null
    }

    /**
     * Only with the `attestation` option on, and on API 24+ (the Play Integrity library's minSdk; the SDK's manifest
     * overrides it so apps can keep minSdk 23). Otherwise the Play Integrity library is never loaded.
     */
    private fun attestorFor(ctx: Context, s: StateStore, client: ApiClient): Attestor? {
        if (!s.attestationEnabled) return null
        if (Build.VERSION.SDK_INT < AttestationGate.MIN_SDK) {
            Logger.i("Device attestation needs Android 7.0 (API 24) or later; off on this device.")
            return null
        }
        if (!AttestationGate.libraryPresent()) {
            Logger.w("Device attestation is on but the Play Integrity library isn't in this app; attestation is off.")
            return null
        }
        return runCatching {
            AttestationGate.ifAllowed(s.attestationEnabled, Build.VERSION.SDK_INT) {
                Attestor(client, s, PlayIntegrityProvider(ctx), s.cloudProjectNumber, running = attestationRunning)
            }
        }.onFailure { Logger.e("Couldn't set up device attestation", it) }.getOrNull()
    }

    /** Rebuilds the SDK from saved settings when the process was started for background work. */
    internal fun restore(context: Context): Boolean {
        if (engine != null) return true
        val ctx = context.applicationContext ?: context
        synchronized(lock) {
            if (engine != null) return true
            val s = stateStore(ctx)
            if (s.publishableKey == null) return false
            // Started for background work (a location wake-up, boot): no attestation run here; see handleBackgroundLocation.
            runCatching { build(ctx, s, startAttestation = false) }.onFailure { Logger.e("Couldn't restore MapSocket", it) }
        }
        return engine != null
    }

    internal fun savedTrackingOptions(context: Context): TrackingOptions? {
        restore(context)
        return TrackingOptions.fromJson(store?.trackingOptions)
    }

    internal fun resumeTrackingIfEnabled(context: Context) {
        if (!restore(context)) return
        val s = store ?: return
        if (!s.trackingEnabled) return
        if (!MapSocketPermissions.hasLocationPermission(context)) {
            Logger.w("Tracking was on but location permission is gone; not resuming.")
            return
        }
        val options = TrackingOptions.fromJson(s.trackingOptions) ?: TrackingOptions.RESPONSIVE
        if (options.foregroundService && MapSocketForegroundService.running) return
        runCatching { startUpdates(context, options) }.onFailure { Logger.e("Couldn't resume tracking", it) }
    }

    private fun startUpdates(ctx: Context, options: TrackingOptions) {
        if (options.foregroundService) {
            AndroidLocation.removeBackgroundUpdates(ctx)
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, MapSocketForegroundService::class.java))
            } catch (e: RuntimeException) {
                // ForegroundServiceStartNotAllowedException (Android 12+) when started from the background.
                Logger.w("Couldn't start the foreground service (${e.javaClass.simpleName}); using background updates.")
                fallBackToBackgroundUpdates(ctx, options)
            }
        } else {
            ctx.stopService(Intent(ctx, MapSocketForegroundService::class.java))
            AndroidLocation.requestBackgroundUpdates(ctx, options)
        }
    }

    internal fun fallBackToBackgroundUpdates(ctx: Context, options: TrackingOptions) {
        try {
            AndroidLocation.requestBackgroundUpdates(ctx, options)
        } catch (e: SecurityException) {
            Logger.e("Location permission missing; can't track.", e)
            emitError(ctx, MapSocketError(0, MapSocketError.PERMISSION_DENIED, "Location permission isn't granted."))
        }
    }

    private fun stopUpdates(ctx: Context) {
        AndroidLocation.removeBackgroundUpdates(ctx)
        ctx.stopService(Intent(ctx, MapSocketForegroundService::class.java))
    }

    /** A fix from the PendingIntent receiver or the foreground service. */
    internal suspend fun handleBackgroundLocation(context: Context, location: Location) {
        if (!restore(context)) {
            Logger.w("Got a location but MapSocket was never initialized; stopping updates.")
            AndroidLocation.removeBackgroundUpdates(context)
            return
        }
        val s = store ?: return
        if (!s.trackingEnabled) {
            // A stale registration (e.g. stopTracking from another process); clean it up.
            stopUpdates(context)
            return
        }
        val options = TrackingOptions.fromJson(s.trackingOptions) ?: TrackingOptions.RESPONSIVE
        val fix = AndroidLocation.toFix(location)
        val foreground = AndroidLocation.isAppInForeground()
        val outcome = requireEngine().process(fix, foreground, options.stopWhenStationary)
        // Only while the process is sure to live long enough to save the result: the app is in the foreground or the
        // foreground service keeps it running. A PendingIntent wake-up may be killed seconds later, mid-run.
        if (foreground || MapSocketForegroundService.running) attestor?.maybeStart(scope)
        deliver(context, fix, outcome, reportErrors = true)
    }

    private fun deliver(ctx: Context, fix: LocationFix, outcome: TrackOutcome, reportErrors: Boolean) {
        outcome.replayed.forEach { deliverEvents(ctx, it.events, it.user, it.rawJson) }
        val update = when (outcome) {
            is TrackOutcome.Sent -> LocationUpdate(fix, outcome.result.stopped, LocationUpdateStatus.SENT)
            is TrackOutcome.Queued -> LocationUpdate(fix, false, LocationUpdateStatus.QUEUED)
            is TrackOutcome.Failed -> LocationUpdate(fix, false, LocationUpdateStatus.FAILED)
            is TrackOutcome.Skipped -> LocationUpdate(
                fix, outcome.reason == SkipReason.STATIONARY, LocationUpdateStatus.SKIPPED, outcome.reason.name.lowercase(),
            )
        }
        _locations.tryEmit(update)
        main.post { listeners.forEach { it.onLocationUpdated(update) } }
        broadcast(ctx, MapSocketReceiver.ACTION_LOCATION) {
            putExtra(MapSocketReceiver.EXTRA_LOCATION, MapSocketReceiver.locationUpdateToJson(update))
        }
        when (outcome) {
            is TrackOutcome.Sent -> deliverEvents(ctx, outcome.result.events, outcome.result.user, outcome.result.rawJson)
            is TrackOutcome.Queued -> {
                Logger.w("Track call queued: ${outcome.error.message}")
                if (reportErrors) emitError(ctx, outcome.error)
            }
            is TrackOutcome.Failed -> {
                Logger.e("Track call failed: ${outcome.error.message}")
                if (reportErrors) emitError(ctx, outcome.error)
            }
            is TrackOutcome.Skipped -> Logger.d("Location skipped: ${outcome.reason.message}")
        }
    }

    private fun deliverEvents(ctx: Context, events: List<GeoEvent>, user: TrackedUser?, rawJson: String?) {
        if (events.isEmpty()) return
        events.forEach { _events.tryEmit(it) }
        main.post { listeners.forEach { it.onEvents(events, user) } }
        if (rawJson != null) {
            broadcast(ctx, MapSocketReceiver.ACTION_EVENTS) { putExtra(MapSocketReceiver.EXTRA_RESULT, rawJson) }
        }
    }

    private fun emitError(ctx: Context, error: MapSocketError) {
        _errors.tryEmit(error)
        main.post { listeners.forEach { it.onError(error) } }
        broadcast(ctx, MapSocketReceiver.ACTION_ERROR) {
            putExtra(MapSocketReceiver.EXTRA_STATUS, error.status)
            putExtra(MapSocketReceiver.EXTRA_CODE, error.code)
            putExtra(MapSocketReceiver.EXTRA_MESSAGE, error.message)
            error.retryAfter?.let { putExtra(MapSocketReceiver.EXTRA_RETRY_AFTER, it) }
        }
    }

    /** Sent to this app's own package only, so manifest-declared receivers get it on Android 8+. */
    private inline fun broadcast(ctx: Context, action: String, extras: Intent.() -> Unit) {
        val intent = Intent(action).setPackage(ctx.packageName).apply(extras)
        runCatching { ctx.sendBroadcast(intent) }
    }

    private fun requireContext(): Context = appContext ?: throw notInitialized()
    private fun requireStore(): StateStore = store ?: throw notInitialized()
    private fun requireApi(): ApiClient = api ?: throw notInitialized()
    private fun requireEngine(): TrackEngine = engine ?: throw notInitialized()

    private fun notInitialized() =
        MapSocketError(0, MapSocketError.NOT_INITIALIZED, "Call MapSocket.initialize(context, publishableKey) first.")
}
