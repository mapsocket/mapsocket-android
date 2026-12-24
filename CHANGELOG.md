# Changelog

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
