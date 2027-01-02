# MapSocket SDK: keep the receivers and the service the manifest names.
-keep class com.mapsocket.MapSocketReceiver { *; }
-keep class com.mapsocket.internal.LocationUpdatesReceiver { *; }
-keep class com.mapsocket.internal.BootReceiver { *; }
-keep class com.mapsocket.internal.MapSocketForegroundService { *; }

# Device attestation: the SDK checks the Play Integrity library is there by loading this class (a direct reference,
# PlayIntegrityProvider.probe) before using it. The library ships no keep rules; keep the class itself so R8 can't
# merge it away after inlining create().
-keep class com.google.android.play.core.integrity.IntegrityManagerFactory
