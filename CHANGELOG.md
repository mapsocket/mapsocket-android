# Changelog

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
