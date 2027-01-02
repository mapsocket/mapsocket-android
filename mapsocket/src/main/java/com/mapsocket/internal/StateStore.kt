package com.mapsocket.internal

import android.content.SharedPreferences
import org.json.JSONObject
import java.util.UUID

/** Everything the SDK keeps between launches. */
internal interface StateStore {
    var publishableKey: String?
    var baseUrl: String?
    var timeoutMillis: Int
    var logLevel: String?
    var userId: String?
    var description: String?
    var metadata: Map<String, Any?>?
    var trackingEnabled: Boolean
    var trackingOptions: String?
    var stationary: StationaryState?
    var activeTripId: String?

    /** Device attestation (Play Integrity) is on: the `attestation` initialize option. */
    var attestationEnabled: Boolean

    /** The `cloudProjectNumber` initialize option, for apps not distributed through Google Play. */
    var cloudProjectNumber: Long?

    /** Epoch millis before which no attestation is attempted (0: due now). */
    var attestationNextAt: Long

    /** Attestation runs in a row that ended in `unknown` or a retryable error; sets the backoff. */
    var attestationFailures: Int

    /** How long the last verdict lasts (millis, by the server's clock); 0 before the first one. */
    var attestationLifetime: Long

    /** The user id the attestation schedule above belongs to; a different current user is due at once. */
    var attestationUserId: String?

    /** A random id made once per install (not the hardware id), sent as `deviceId`. */
    val deviceId: String
}

internal class InMemoryStateStore : StateStore {
    override var publishableKey: String? = null
    override var baseUrl: String? = null
    override var timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS
    override var logLevel: String? = null
    override var userId: String? = null
    override var description: String? = null
    override var metadata: Map<String, Any?>? = null
    override var trackingEnabled: Boolean = false
    override var trackingOptions: String? = null
    override var stationary: StationaryState? = null
    override var activeTripId: String? = null
    override var attestationEnabled: Boolean = false
    override var cloudProjectNumber: Long? = null
    override var attestationNextAt: Long = 0
    override var attestationFailures: Int = 0
    override var attestationLifetime: Long = 0
    override var attestationUserId: String? = null
    override val deviceId: String = UUID.randomUUID().toString()
}

/** [StateStore] on SharedPreferences. SharedPreferences is an interface, so this runs on the JVM with a fake too. */
internal class PrefsStateStore(private val prefs: SharedPreferences) : StateStore {
    private fun str(key: String) = prefs.getString(key, null)
    private fun put(key: String, value: String?) {
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }

    override var publishableKey: String?
        get() = str(KEY)
        set(v) = put(KEY, v)
    override var baseUrl: String?
        get() = str(BASE_URL)
        set(v) = put(BASE_URL, v)
    override var timeoutMillis: Int
        get() = prefs.getInt(TIMEOUT, DEFAULT_TIMEOUT_MILLIS)
        set(v) = prefs.edit().putInt(TIMEOUT, v).apply()
    override var logLevel: String?
        get() = str(LOG_LEVEL)
        set(v) = put(LOG_LEVEL, v)
    override var userId: String?
        get() = str(USER_ID)
        set(v) = put(USER_ID, v)
    override var description: String?
        get() = str(DESCRIPTION)
        set(v) = put(DESCRIPTION, v)
    override var metadata: Map<String, Any?>?
        get() = str(METADATA)?.let { runCatching { JSONObject(it).toMap() }.getOrNull() }
        set(v) = put(METADATA, v?.let { (kotlinToJson(it) as JSONObject).toString() })
    override var trackingEnabled: Boolean
        get() = prefs.getBoolean(TRACKING, false)
        // commit(): the flag must be on disk before a reboot or process death.
        set(v) {
            prefs.edit().putBoolean(TRACKING, v).commit()
        }
    override var trackingOptions: String?
        get() = str(TRACKING_OPTIONS)
        set(v) = put(TRACKING_OPTIONS, v)
    override var stationary: StationaryState?
        get() = str(STATIONARY)?.let {
            runCatching {
                val o = JSONObject(it)
                StationaryState(o.getDouble("lat"), o.getDouble("lng"), o.getLong("since"), o.optBoolean("sent"))
            }.getOrNull()
        }
        set(v) = put(
            STATIONARY,
            v?.let {
                JSONObject().put("lat", it.latitude).put("lng", it.longitude).put("since", it.sinceMillis)
                    .put("sent", it.stoppedSent).toString()
            },
        )
    override var activeTripId: String?
        get() = str(ACTIVE_TRIP)
        set(v) = put(ACTIVE_TRIP, v)
    override var attestationEnabled: Boolean
        get() = prefs.getBoolean(ATTESTATION, false)
        set(v) = prefs.edit().putBoolean(ATTESTATION, v).apply()
    override var cloudProjectNumber: Long?
        get() = if (prefs.contains(CLOUD_PROJECT)) prefs.getLong(CLOUD_PROJECT, 0) else null
        set(v) = prefs.edit().apply { if (v == null) remove(CLOUD_PROJECT) else putLong(CLOUD_PROJECT, v) }.apply()
    override var attestationNextAt: Long
        get() = prefs.getLong(ATTESTATION_NEXT, 0)
        set(v) = prefs.edit().putLong(ATTESTATION_NEXT, v).apply()
    override var attestationFailures: Int
        get() = prefs.getInt(ATTESTATION_FAILURES, 0)
        set(v) = prefs.edit().putInt(ATTESTATION_FAILURES, v).apply()
    override var attestationLifetime: Long
        get() = prefs.getLong(ATTESTATION_LIFETIME, 0)
        set(v) = prefs.edit().putLong(ATTESTATION_LIFETIME, v).apply()
    override var attestationUserId: String?
        get() = str(ATTESTATION_USER)
        set(v) = put(ATTESTATION_USER, v)

    override val deviceId: String
        get() = synchronized(this) {
            str(DEVICE_ID) ?: UUID.randomUUID().toString().also { prefs.edit().putString(DEVICE_ID, it).apply() }
        }

    companion object {
        const val FILE = "com.mapsocket.sdk"
        private const val KEY = "publishableKey"
        private const val BASE_URL = "baseUrl"
        private const val TIMEOUT = "timeoutMillis"
        private const val LOG_LEVEL = "logLevel"
        private const val USER_ID = "userId"
        private const val DESCRIPTION = "description"
        private const val METADATA = "metadata"
        private const val TRACKING = "trackingEnabled"
        private const val TRACKING_OPTIONS = "trackingOptions"
        private const val STATIONARY = "stationary"
        private const val ACTIVE_TRIP = "activeTripId"
        private const val DEVICE_ID = "deviceId"
        private const val ATTESTATION = "attestationEnabled"
        private const val CLOUD_PROJECT = "cloudProjectNumber"
        private const val ATTESTATION_NEXT = "attestationNextAt"
        private const val ATTESTATION_FAILURES = "attestationFailures"
        private const val ATTESTATION_LIFETIME = "attestationLifetime"
        private const val ATTESTATION_USER = "attestationUserId"
    }
}
