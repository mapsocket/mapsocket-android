# Changelog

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
