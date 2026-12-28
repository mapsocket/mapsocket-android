# MapSocket Android SDK

Location tracking, geofencing events, place and region context, elevation and trips for Android apps, backed by the
[MapSocket API](https://mapsocket.com/docs/api/).

- Kotlin, coroutines, minSdk 23, compile/target SDK 35
- Depends only on AndroidX Core, Google Play Services Location and kotlinx-coroutines (HTTP is `HttpURLConnection`,
  JSON is `org.json`)
- Version 0.2.0. MIT licence.

## Install

The SDK isn't on Maven Central yet. JitPack builds it from the release tags:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.mapsocket:mapsocket-android:v0.2.0")
}
```

Or build it and publish it to your local Maven repository:

```sh
./gradlew :mapsocket:publishToMavenLocal
```

Then in your app:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        mavenLocal()
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.mapsocket:mapsocket-android:0.2.0")
}
```

## Manifest permissions

The SDK's manifest already declares:

| Permission | Why |
|---|---|
| `INTERNET` | API calls |
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | location |
| `RECEIVE_BOOT_COMPLETED` | resume tracking after a reboot |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION` | the `continuous` preset's foreground service |

Add these to **your app's** manifest only if you need them:

```xml
<!-- Tracking while the app is closed (Google Play reviews apps that ask for it). -->
<uses-permission android:name="android.permission.ACCESS_BACKGROUND_LOCATION" />
<!-- Shows the continuous preset's notification on Android 13+. -->
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
```

## Quick start

Use your project's **publishable** key (`pk_live_…`). Secret keys (`sk_live_…`) are refused: they must never ship in
apps.

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        MapSocket.initialize(this, "pk_live_example")
    }
}
```

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        MapSocket.setUserId("courier-118")              // required before tracking; kept across launches
        MapSocket.setDescription("Courier 118")
        MapSocket.setMetadata(mapOf("shift" to "morning"))

        // Asks for the next step: foreground location (+ notifications), then "Allow all the time".
        MapSocket.requestPermissions(this, background = true)

        lifecycleScope.launch {
            MapSocket.events.collect { event ->
                if (event.type == GeoEventType.ENTERED_GEOFENCE) {
                    Log.i("App", "Entered ${event.geofence?.description}")
                }
            }
        }
    }

    fun checkIn() = lifecycleScope.launch {
        try {
            val result = MapSocket.trackOnce()
            Log.i("App", "In ${result.geofences.size} geofences, ${result.events.size} new events")
        } catch (e: MapSocketError) {
            Log.w("App", "Couldn't track: ${e.code} ${e.message}")
        }
    }

    fun startShift() = MapSocket.startTracking(TrackingOptions.RESPONSIVE)
    fun endShift() = MapSocket.stopTracking()
}
```

Without coroutines: `MapSocket.trackOnce { result, error -> … }` (runs on the main thread) and
`MapSocket.addListener(object : MapSocketListener { … })`.

### Tracking presets

| Preset | Rate | Notes |
|---|---|---|
| `TrackingOptions.EFFICIENT` | about every 15 min | Wi-Fi/cell accuracy, lowest battery |
| `TrackingOptions.RESPONSIVE` | about every 2.5 min while moving | GPS; sends one `stopped=true` location and then goes quiet while stationary |
| `TrackingOptions.CONTINUOUS` | about every 30 s | GPS, foreground service with an ongoing notification |

Custom: `TrackingOptions(desiredIntervalSeconds = 60, distanceFilterMeters = 25f, desiredAccuracy = DesiredAccuracy.HIGH)`,
or `TrackingOptions.CONTINUOUS.copy(notificationTitle = "Delivering", notificationText = "Sharing your location")`.

Tracking is remembered: after the app restarts, is updated, or the phone reboots, it resumes with the same options
(background updates need `ACCESS_BACKGROUND_LOCATION`; Android may refuse to start the foreground service from the
background, in which case the SDK falls back to background updates at the same rate).

### What the SDK does with each fix

- Skips fixes older than 2 minutes or less accurate than 1,000 m.
- Sends `stopped=true` once the device has stayed within ~75 m for 3 minutes.
- Sends `foreground` (app state), `mocked` (Android's mock-location flag), `deviceType/OS/Make/Model`, a per-install
  random `deviceId`, and `recordedAt`.
- Sends `speed` (m/s) and `course` (the fix's bearing, degrees 0–360) when the OS reports them (`hasSpeed()` /
  `hasBearing()`); left out otherwise.
- Sends `emulator` (checks on `Build` fingerprint, model, product and hardware, e.g. `ranchu`, `goldfish`,
  `sdk_gphone…`, Genymotion) and `rooted` (best effort: a `test-keys` build, `su` binaries in the usual places, or
  Superuser / SuperSU / Magisk files). Both only add to MapSocket's server-side fraud score: the SDK never blocks or
  behaves differently on the device because of them. They need no extra permissions: no package queries, nothing is
  executed, only file-existence checks, run once off the main thread.
- If a call fails because of the network, a rate limit or a server error, the fix is queued (up to 50, oldest
  dropped) and replayed in order, with its original `recordedAt`, before the next one.
- API calls retry up to 3 times with exponential backoff (honouring `Retry-After`) on 429 `rate_limited`,
  502/503/504 and network errors; never on other 4xx.

### Events while the app is closed

When Android starts your app in the background to deliver a location, Flows and listeners may have no collector.
Subclass `MapSocketReceiver` and declare it:

```kotlin
class GeofenceReceiver : MapSocketReceiver() {
    override fun onEventsReceived(context: Context, events: List<GeoEvent>, user: TrackedUser?) {
        events.forEach { Log.i("App", "${it.rawType} ${it.geofence?.externalId}") }
    }
    override fun onError(context: Context, error: MapSocketError) {
        Log.w("App", "MapSocket: ${error.code}")
    }
}
```

```xml
<receiver android:name=".GeofenceReceiver" android:exported="false">
    <intent-filter>
        <action android:name="com.mapsocket.action.EVENTS" />
        <action android:name="com.mapsocket.action.LOCATION" />
        <action android:name="com.mapsocket.action.ERROR" />
    </intent-filter>
</receiver>
```

### Context, places, elevation

```kotlin
val here = MapSocket.getContext(38.7102, -9.1404)          // geofences, place, country, state
val cafes = MapSocket.searchPlaces(38.7102, -9.1404, radius = 500.0, categories = listOf("cafe"))
val heights = MapSocket.getElevation(listOf(Coordinate(38.7102, -9.1404)), ElevationUnits.METERS)

// Elevation along a line (2–1,000 points, or an encoded polyline): samples, length, min/max, ascent and descent.
val climb = MapSocket.getElevationProfile(
    listOf(Coordinate(38.7102, -9.1404), Coordinate(38.7139, -9.1334)),
    samples = 50,                                          // or spacing = 25.0 (meters); default 100 samples
)
val fromRoute = MapSocket.getElevationProfile(polyline = encodedPolyline, precision = 6)
```

### Geofence search and checks

None of these track anyone or fire events.

```kotlin
// The project's geofences near a point, nearest first, with distance (meters to the edge, 0 inside).
val nearby = MapSocket.searchGeofences(38.7102, -9.1404, radius = 2_000.0, tags = listOf("store"))

// Which enabled geofences each point is inside: up to 1,000 points in one call, results in input order.
val results = MapSocket.checkPoints(
    listOf(CheckPoint(38.7102, -9.1404, id = "stop-1"), CheckPoint(38.7223, -9.1393, id = "stop-2")),
    tag = "zone",
)

// One geofence: inside or not, and meters to its edge. A 404 MapSocketError if the project has no such geofence.
val check = MapSocket.checkGeofence("store", "lisbon-chiado", 38.7102, -9.1404)
if (!check.inside) Log.i("App", "${check.distance} m from the store")
```

### Trips

```kotlin
val started = MapSocket.startTrip(
    TripOptions(
        externalId = "order-5521",
        mode = TripMode.CAR,
        destinationGeofenceTag = "store",
        destinationGeofenceExternalId = "lisbon-chiado",
    ),
)
MapSocket.startTracking(TrackingOptions.CONTINUOUS)
// …
MapSocket.completeTrip()   // or cancelTrip(); both default to the trip started above
MapSocket.stopTracking()
```

The app starts single-destination trips. **Trips with stops** and trips **linked to your project and task ids**
(`externalProjectId`, `externalTaskId`) need a secret key, so your server starts them; the SDK has no inputs for them.
The app still sees them: `Trip.stops` (each `TripStop` with its `index`, `status`, `location`, geofence or `radius`,
times and the current stop's ETA), `Trip.currentStopIndex`, `Trip.externalProjectId` and `Trip.externalTaskId`, in
`updateTrip` results and in every track response as `TrackedUser.trip`. Stops are reached as the user tracks, with
`GeoEventType.APPROACHING_TRIP_STOP` and `ARRIVED_AT_TRIP_STOP` events; `event.tripStop` has the `stopIndex`,
`stopCount` and the `stop`. From the app, restarting such a trip or setting a trip with stops `ARRIVED` is a 403 `secret_key_required`;
completing and canceling work as usual. A publishable key never sees a stop's `metadata`.

```kotlin
MapSocket.addListener(object : MapSocketListener {
    override fun onEvents(events: List<GeoEvent>, user: TrackedUser?) {
        val arrived = events.firstOrNull { it.type == GeoEventType.ARRIVED_AT_TRIP_STOP }?.tripStop ?: return
        Log.i("App", "Stop ${arrived.stop.index + 1} of ${arrived.stopCount} (${arrived.stop.externalId})")
        val trip = user?.trip ?: return
        val next = trip.currentStopIndex?.let { trip.stops.getOrNull(it) }
        Log.i("App", if (next == null) "Last stop reached" else "Next stop: ${next.externalId}")
    }
})
```

### Errors

Everything throws or reports one type, `MapSocketError(status, code, message, retryAfter)`. `status` is the HTTP
status, or `0` for errors on the device (`network_error`, `secret_key_not_allowed`, `missing_user_id`,
`permission_denied`, `location_unavailable`, `location_skipped`, …).

## Sample app

`sample/` is a small app with buttons for permissions, `trackOnce`, the presets and a log of events. Put your
publishable key in `SampleApplication.kt` and run `./gradlew :sample:installDebug`.

## Development

```sh
./gradlew lint testDebugUnitTest assembleRelease
```

The networking, retry, queue and tracking-decision code is plain Kotlin in `com.mapsocket.internal`, tested on the JVM
against MockWebServer; no test calls the live API.

## Licence

MIT, see [LICENSE](LICENSE).
