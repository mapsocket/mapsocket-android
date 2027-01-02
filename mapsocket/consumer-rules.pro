# MapSocket SDK: keep the receivers and the service the manifest names.
-keep class com.mapsocket.MapSocketReceiver { *; }
-keep class com.mapsocket.internal.LocationUpdatesReceiver { *; }
-keep class com.mapsocket.internal.BootReceiver { *; }
-keep class com.mapsocket.internal.MapSocketForegroundService { *; }

# Device attestation: the SDK checks for the Play Integrity library by this class's name (AttestationGate.LIBRARY_CLASS)
# before touching it. The library ships no keep rules, so without this R8 could rename the class in a minified app and
# attestation would switch itself off as if the library were missing.
-keepnames class com.google.android.play.core.integrity.IntegrityManagerFactory
