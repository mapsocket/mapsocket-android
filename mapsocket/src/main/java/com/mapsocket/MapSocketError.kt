package com.mapsocket

/**
 * The one error type the SDK throws and reports.
 *
 * - [status] is the HTTP status, or `0` when the error happened on the device (no network, bad key, no permission…).
 * - [code] is the API's error code (`invalid_request`, `plan_limit`, `rate_limited`, …) or one of the SDK's own codes
 *   listed in the companion object.
 * - [retryAfter] is the `Retry-After` value in seconds when the API sent one.
 */
public class MapSocketError(
    public val status: Int,
    public val code: String,
    override val message: String,
    public val retryAfter: Long? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {

    override fun toString(): String =
        "MapSocketError(status=$status, code=$code, message=$message" +
            (if (retryAfter != null) ", retryAfter=$retryAfter" else "") + ")"

    public companion object {
        /** The request never got an HTTP response (offline, DNS, timeout, connection reset). */
        public const val NETWORK_ERROR: String = "network_error"

        /** The API answered with something that isn't the JSON the SDK expects. */
        public const val INVALID_RESPONSE: String = "invalid_response"

        /** [MapSocket.initialize] was given a secret (`sk_`) key. */
        public const val SECRET_KEY_NOT_ALLOWED: String = "secret_key_not_allowed"

        /** The key is empty or isn't a MapSocket key. */
        public const val INVALID_KEY: String = "invalid_key"

        /** A call was made before [MapSocket.initialize]. */
        public const val NOT_INITIALIZED: String = "not_initialized"

        /** Tracking needs a user id: call [MapSocket.setUserId] first. */
        public const val MISSING_USER_ID: String = "missing_user_id"

        /** The app doesn't hold the location permission the call needs. */
        public const val PERMISSION_DENIED: String = "permission_denied"

        /** The device couldn't produce a location fix. */
        public const val LOCATION_UNAVAILABLE: String = "location_unavailable"

        /** The fix was too old (over 2 min) or too inaccurate (over 1,000 m) to send. */
        public const val LOCATION_SKIPPED: String = "location_skipped"

        /** Arguments rejected on the device before any request was made. */
        public const val INVALID_REQUEST: String = "invalid_request"

        internal const val SECRET_KEY_MESSAGE: String =
            "Secret keys must never ship in apps; use a publishable key (pk_live_…)"
    }
}
