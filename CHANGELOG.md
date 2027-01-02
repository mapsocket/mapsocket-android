# Changelog

## 0.3.0 — 2027-01-02

- **Device attestation (Play Integrity), opt-in.** New `MapSocketOptions(attestation = true)` and an optional
  `cloudProjectNumber` (for apps distributed only outside Google Play). When on, the SDK gets a challenge from
  `POST /v1/fraud/challenge`, a Play Integrity classic token for its nonce, and sends it to `POST /v1/fraud/attest`:
  at start-up, again shortly before the verdict expires (10% of its lifetime, at least 10 minutes, early; the lifetime
  is measured on the server's clock), and with backoff (1 h doubling to 24 h) after an `unknown` verdict or a
  temporary error. Play Integrity's error codes are mapped to retry later, skip for 24 h, or stop and log. A new user
  id (a shared device's next user) is attested at once rather than when the last user's verdict is due, starting its
  own backoff from 1 h; a run that ends after the user changed isn't saved, and the new user's run follows it.
  Calling `initialize` again cancels the old setup's run, drops anything it would still save, and lets the new setup's
  run start straight away; a different publishable key or `baseUrl` starts the schedule afresh. A run holds off
  others for an hour in saved state while it goes, so a process killed mid-run doesn't ask Play Integrity again on
  the next wake-up. Runs start at `initialize`, `setUserId`, `trackOnce`, and on background fixes only while the app
  is in the foreground or the foreground service is running (not from a bare PendingIntent wake-up). It runs off the
  main thread and track calls never wait for it. Needs pay as you go (not the free Sandbox), the setup in the
  README, and Android 7.0+; it does nothing on older devices. Adds no permissions. Apps that leave it off never call
  Play Integrity.
- New dependency `com.google.android.play:integrity:1.7.0` (minSdk 24). The SDK's manifest sets
  `tools:overrideLibrary` for it so apps on minSdk 23 still build; the SDK never calls it below API 24.
  The SDK checks the library is in the app by loading `IntegrityManagerFactory` directly (no lookup by name), and its
  consumer ProGuard rules keep that class, so attestation still works in R8-minified release builds.
- Track responses: `TrackedUser.fraud` (`UserFraud`: `passed`, `device`, `rawJson`), with `device` the device's last
  attestation (`DeviceAttestation`: `platform`, `verdict` as `AttestationVerdict`, `attestedAt`, `expiresAt`) or null.
- With the SDK's publishable key, `user.fraud` now holds only `passed` and `device` (the server leaves out the score,
  signals, reasons, block state and network). `UserFraud` already parsed that (missing fields are null); its doc no
  longer promises the rest in `rawJson`.
- `TrackedUser.recordedAt` (ISO-8601, null when not sent): the stored location's own time.
  `lastSeenAt` is documented as the server's clock when the fix arrived.
- Attestation: a `429 rate_limited` from `POST /v1/fraud/challenge` or `/attest` is no longer retried by the HTTP
  client (3 retries within a few seconds, against limits counted per minute: 10 per device, 60 per client address);
  it goes straight to the attestor's backoff (1 h doubling to 24 h, or a longer `Retry-After`). Other calls still
  retry a 429.
- `TrackedUser` gains two last constructor parameters (`fraud`, `recordedAt`, with defaults) and `MapSocketOptions`
  two (with defaults). Source-compatible; code compiled against 0.2.x that calls `TrackedUser`'s constructor or either
  class's `copy()` needs recompiling.
- Track calls send `timeZone`, the device's IANA time zone (`TimeZone.getDefault().id`). It is left out when empty,
  over 64 characters, or a custom `GMT+hh:mm` id; the API ignores a name it doesn't know.
- **Tested with fakes only.** Play Integrity is behind an interface; the unit tests use a fake provider and a mock
  API, and cover the order of calls, every error code's handling, the backoff, that tracking is never blocked, and the
  `timeZone` field. The real `PlayIntegrityProvider` has not been run on a device: before releasing, check it on a real
  device with an app installed from Google Play against a project with
  attestation set up, and once with `cloudProjectNumber` for an app installed from outside Play.

## 0.2.0 — 2026-12-28

- `getElevationProfile(line, samples, spacing, units)` and `getElevationProfile(polyline, precision, samples, spacing,
  units)`: `POST /v1/elevation/profile`, returning an `ElevationProfile` (length, min/max elevation, ascent, descent
  and `ElevationProfilePoint`s with their distance along the line).
- `searchGeofences(latitude, longitude, radius, tags, limit)`: `GET /v1/search/geofences`, nearest first.
  `Geofence` gains `distance` (search results only).
- `checkPoints(points, tag)`: `POST /v1/geofences/check` for up to 1,000 `CheckPoint`s, returning a
  `PointCheckResult` per point in input order.
- `checkGeofence(tag, externalId, latitude, longitude)`: `GET /v1/geofences/{tag}/{externalId}/check`, returning a
  `GeofenceCheckResult` (`inside`, `distance` to the edge, `geofence`).
- `Trip` gains `stops` (`TripStop`, with `TripStopStatus`), `currentStopIndex`, `externalProjectId` and
  `externalTaskId`. A single-destination trip, or an API that leaves the keys out, gives an empty `stops` and nulls.
  Trips with stops or task ids need a secret key to start, so `TripOptions` has no inputs for them: start them from
  your server.
- `TrackedUser` gains `trip`, the user's active trip as the track response carries it.
- `GeofenceRef` and `Geofence` gain `externalProjectId` and `externalTaskId` (null when the geofence has no task).
- `GeoEventType` gains `APPROACHING_TRIP_STOP`, `ARRIVED_AT_TRIP_STOP` and `FAILED_FRAUD_CHECK` (they were
  `UNKNOWN` before).
- `GeoEvent` gains `data` (the event's extra facts as plain Kotlin values, null for most types) and `tripStop`, a
  typed `TripStopEventData` (`stopIndex`, `stopCount`, `stop`) on trip stop events and on the `UPDATED_TRIP` a skipped
  stop sends.
- The new fields are last in their constructors, with defaults, so existing code that builds these models still
  compiles.

## 0.1.1 — 2026-12-24

- Track calls now send `speed` (m/s) and `course` (bearing, degrees) when the OS reports them, and leave them out
  otherwise. `speed` was already read from the fix but not sent. `LocationFix` gains `course` (a new last parameter
  with a default, so existing calls still compile), and `MapSocketReceiver`'s location JSON carries it.
- Track calls send `emulator` (`Build` fingerprint/model/hardware checks) and `rooted` (best-effort: `test-keys`, `su`
  binaries, root-manager files) for MapSocket's fraud score. They never block or change anything on the device and
  need no new permissions.

## 0.1.0

First release.

- `MapSocket.initialize` with a publishable key; secret (`sk_`) keys are refused.
- `trackOnce()` (suspend and callback), background tracking with the `efficient`, `responsive` and `continuous`
  presets or custom options; the `continuous` preset runs a foreground service.
- Skip rules (fixes older than 2 min or less accurate than 1,000 m), stationary detection (`stopped`), mock-location
  flag, automatic device fields.
- Offline queue: failed track calls (network, rate limit, 5xx) are kept (up to 50, oldest dropped) and replayed in
  order with their original `recordedAt`.
- Tracking resumes after app restart, app update and reboot.
- Events as `SharedFlow`s, `MapSocketListener`, and `MapSocketReceiver` for background delivery.
- `getContext`, `searchPlaces`, `getElevation`, `startTrip`, `updateTrip`, `completeTrip`, `cancelTrip`.
- Automatic retries with exponential backoff and `Retry-After` for 429 `rate_limited`, 502/503/504 and network errors.
