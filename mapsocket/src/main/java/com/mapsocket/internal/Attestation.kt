package com.mapsocket.internal

import com.mapsocket.AttestationVerdict
import com.mapsocket.MapSocketError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/**
 * Gets a Play Integrity token (a classic request) for a server nonce. An interface so the JVM tests use a fake; the
 * real one is [PlayIntegrityProvider].
 */
internal interface IntegrityProvider {
    /** The token, or throws [IntegrityProviderException] with a Play Integrity `IntegrityErrorCode`. */
    suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String
}

/** A failed token request. [errorCode] is Play Integrity's `IntegrityErrorCode`, or [PlayIntegrityCodes.OTHER]. */
internal class IntegrityProviderException(
    val errorCode: Int,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** What to do after a Play Integrity error. */
internal enum class IntegrityAction {
    /** This device can't attest now (no Play Store, outdated Play services…). Try again in a day. */
    SKIP,

    /** Transient (network, throttling, Google's servers). Try again with backoff. */
    RETRY_LATER,

    /** An integration problem a retry can't fix (bad Cloud project number, bad nonce). Log it and stop. */
    STOP,
}

/**
 * Play Integrity's classic-request error codes (`com.google.android.play.core.integrity.model.IntegrityErrorCode`,
 * library 1.7.0), copied as numbers so this file doesn't need the library. What each means and whether to retry:
 * https://developer.android.com/google/play/integrity/error-codes
 */
internal object PlayIntegrityCodes {
    const val API_NOT_AVAILABLE = -1
    const val PLAY_STORE_NOT_FOUND = -2
    const val NETWORK_ERROR = -3
    const val PLAY_STORE_ACCOUNT_NOT_FOUND = -4
    const val APP_NOT_INSTALLED = -5
    const val PLAY_SERVICES_NOT_FOUND = -6
    const val APP_UID_MISMATCH = -7
    const val TOO_MANY_REQUESTS = -8
    const val CANNOT_BIND_TO_SERVICE = -9
    const val NONCE_TOO_SHORT = -10
    const val NONCE_TOO_LONG = -11
    const val GOOGLE_SERVER_UNAVAILABLE = -12
    const val NONCE_IS_NOT_BASE64 = -13
    const val PLAY_STORE_VERSION_OUTDATED = -14
    const val PLAY_SERVICES_VERSION_OUTDATED = -15
    const val CLOUD_PROJECT_NUMBER_IS_INVALID = -16
    const val CLIENT_TRANSIENT_ERROR = -17
    const val INTERNAL_ERROR = -100

    /** Not one of Google's codes: the request failed with some other exception. */
    const val OTHER = Int.MIN_VALUE

    private val names = mapOf(
        API_NOT_AVAILABLE to "API_NOT_AVAILABLE",
        PLAY_STORE_NOT_FOUND to "PLAY_STORE_NOT_FOUND",
        NETWORK_ERROR to "NETWORK_ERROR",
        PLAY_STORE_ACCOUNT_NOT_FOUND to "PLAY_STORE_ACCOUNT_NOT_FOUND",
        APP_NOT_INSTALLED to "APP_NOT_INSTALLED",
        PLAY_SERVICES_NOT_FOUND to "PLAY_SERVICES_NOT_FOUND",
        APP_UID_MISMATCH to "APP_UID_MISMATCH",
        TOO_MANY_REQUESTS to "TOO_MANY_REQUESTS",
        CANNOT_BIND_TO_SERVICE to "CANNOT_BIND_TO_SERVICE",
        NONCE_TOO_SHORT to "NONCE_TOO_SHORT",
        NONCE_TOO_LONG to "NONCE_TOO_LONG",
        GOOGLE_SERVER_UNAVAILABLE to "GOOGLE_SERVER_UNAVAILABLE",
        NONCE_IS_NOT_BASE64 to "NONCE_IS_NOT_BASE64",
        PLAY_STORE_VERSION_OUTDATED to "PLAY_STORE_VERSION_OUTDATED",
        PLAY_SERVICES_VERSION_OUTDATED to "PLAY_SERVICES_VERSION_OUTDATED",
        CLOUD_PROJECT_NUMBER_IS_INVALID to "CLOUD_PROJECT_NUMBER_IS_INVALID",
        CLIENT_TRANSIENT_ERROR to "CLIENT_TRANSIENT_ERROR",
        INTERNAL_ERROR to "INTERNAL_ERROR",
    )

    fun name(code: Int): String = names[code] ?: if (code == OTHER) "exception" else "error $code"

    /**
     * Google's error-codes page splits them into "Error codes you can retry" (NETWORK_ERROR, TOO_MANY_REQUESTS,
     * GOOGLE_SERVER_UNAVAILABLE, CLIENT_TRANSIENT_ERROR, INTERNAL_ERROR) and "Error codes not to retry". Of the
     * latter, the ones the user can fix on their device (install or update the Play Store or Play services, sign in)
     * or that Google calls non-actionable are [IntegrityAction.SKIP]; the ones only the app's developer can fix (the
     * Cloud project number, the nonce) are [IntegrityAction.STOP]. API_NOT_AVAILABLE is both an old Play Store and
     * "Integrity API not enabled in Google Play Console"; it is a SKIP so a day later it is tried again.
     */
    fun action(code: Int): IntegrityAction = when (code) {
        NETWORK_ERROR, TOO_MANY_REQUESTS, GOOGLE_SERVER_UNAVAILABLE, CLIENT_TRANSIENT_ERROR, INTERNAL_ERROR, OTHER ->
            IntegrityAction.RETRY_LATER

        API_NOT_AVAILABLE, PLAY_STORE_NOT_FOUND, PLAY_STORE_ACCOUNT_NOT_FOUND, PLAY_SERVICES_NOT_FOUND,
        CANNOT_BIND_TO_SERVICE, PLAY_STORE_VERSION_OUTDATED, PLAY_SERVICES_VERSION_OUTDATED,
        APP_NOT_INSTALLED, APP_UID_MISMATCH,
        -> IntegrityAction.SKIP

        CLOUD_PROJECT_NUMBER_IS_INVALID, NONCE_TOO_SHORT, NONCE_TOO_LONG, NONCE_IS_NOT_BASE64 -> IntegrityAction.STOP

        // A code newer than this table: treat it as transient, with the same backoff.
        else -> IntegrityAction.RETRY_LATER
    }
}

/** Whether to set attestation up at all. Pure, so the tests can check the provider is never made when it's off. */
internal object AttestationGate {
    /** The Play Integrity library's minSdk. */
    const val MIN_SDK = 24

    /** [create] runs only when the app turned attestation on and the device is on [MIN_SDK]+. */
    fun <T> ifAllowed(enabled: Boolean, sdkInt: Int, create: () -> T): T? =
        if (enabled && sdkInt >= MIN_SDK) create() else null

    /**
     * Whether the Play Integrity library is in the app. [probe] touches one of its classes directly (not by name, so
     * R8's renaming or removing can't fool it); it throws a [LinkageError] such as NoClassDefFoundError when an app
     * excludes the library, for example in a build flavour without Google Play services.
     */
    fun libraryPresent(probe: () -> Unit = { PlayIntegrityProvider.probe() }): Boolean =
        try {
            probe()
            true
        } catch (e: LinkageError) {
            false
        } catch (e: ClassNotFoundException) {
            false
        }
}

/** Resetting the saved attestation schedule when [com.mapsocket.MapSocket.initialize] changes the setup. */
internal object AttestationSchedule {
    /**
     * Call before saving the new setup into [s]. Another project (publishable key or API address) starts from nothing:
     * the old project's verdict, backoff and user say nothing about this one. A changed Cloud project number, or
     * attestation just turned on, gets a fresh try instead of waiting out the old backoff.
     */
    fun resetForSetup(s: StateStore, key: String, baseUrl: String?, cloudProjectNumber: Long?, attestation: Boolean) {
        val otherProject = s.publishableKey != null && (s.publishableKey != key || s.baseUrl != baseUrl)
        if (otherProject) {
            s.attestationNextAt = 0
            s.attestationFailures = 0
            s.attestationLifetime = 0
            s.attestationUserId = null
        } else if (s.cloudProjectNumber != cloudProjectNumber || (attestation && !s.attestationEnabled)) {
            s.attestationNextAt = 0
            s.attestationFailures = 0
        }
    }
}

/** How one attestation run ended. */
internal sealed class AttestOutcome {
    /** Not due, no user id yet, or a run is already going. Nothing was sent. */
    object NotDue : AttestOutcome()

    /** The server's verdict. [nextAt] is when the next run is due. */
    data class Verdict(val verdict: AttestationVerdict, val nextAt: Long) : AttestOutcome()

    /** Skipped; next run due at [nextAt]. */
    data class Skipped(val reason: String, val nextAt: Long) : AttestOutcome()

    /** Failed in a way worth trying again; next run due at [nextAt]. */
    data class RetryLater(val reason: String, val nextAt: Long) : AttestOutcome()

    /** A setup problem: no more runs in this process; the next process tries again after [nextAt]. */
    data class Stopped(val reason: String, val nextAt: Long) : AttestOutcome()
}

/**
 * Device attestation: `POST /v1/fraud/challenge`, a Play Integrity token for its nonce, then `POST /v1/fraud/attest`.
 * Due at start-up, again shortly before the last verdict's `expiresAt` (see [renewAfter]), and after an `unknown` verdict or a transient
 * error with backoff (1 h, doubling, at most 24 h). When it is next due is kept in [store], so restarting the app
 * doesn't attest again: Google asks that classic requests be infrequent, not every time the app comes to the
 * foreground (https://developer.android.com/google/play/integrity/classic).
 *
 * Never on the tracking path: [maybeStart] launches the run in the given scope and returns at once, and nothing in
 * [TrackEngine] waits for it.
 */
internal class Attestor(
    private val api: ApiClient,
    private val store: StateStore,
    private val provider: IntegrityProvider,
    private val cloudProjectNumber: Long?,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Google: "a long timeout is recommended (e.g. 1 minute)" for classic requests. */
    private val tokenTimeoutMillis: Long = 60_000,
    /**
     * The token of the run going now, or null. Shared across rebuilds of the SDK so only one run goes at a time; a
     * token rather than a flag so a replaced Attestor ([retire]) can hand the slot to the new one straight away.
     */
    private val running: AtomicReference<Any?> = AtomicReference(null),
) {
    /** Guards starting a run against [retire], so a run can't start after its Attestor was replaced. */
    private val lock = Any()

    @Volatile
    private var stopped = false

    /** Replaced by a new setup ([retire]): starts nothing and saves nothing more. */
    @Volatile
    private var retired = false

    /** The user the run going now attests for. */
    @Volatile
    private var runUserId: String? = null

    /** The in-progress hold this run saved ([IN_PROGRESS] ahead), and the next-run time it replaced. */
    @Volatile
    private var holdAt: Long? = null

    @Volatile
    private var heldNextAt: Long = 0

    /** The schedule's user before the hold (the hold records this run's user), given back with [heldNextAt]. */
    @Volatile
    private var heldUserId: String? = null

    private var runToken: Any? = null

    /** The last run [maybeStart] launched, including one started again when it ended. */
    @Volatile
    internal var currentJob: Job? = null
        private set

    /**
     * A run is due: not stopped in this process, a user id is set, and either the schedule was made for another user
     * (a new user is attested at once) or the next-run time has come. A next-run time further off than the schedule
     * ever sets (24 h, or the last verdict's lifetime if longer) was set while the device clock was ahead: due now, so
     * a corrected clock doesn't stop attestation for months.
     */
    fun isDue(): Boolean {
        if (stopped || retired) return false
        val userId = store.userId ?: return false
        if (store.attestationUserId != userId) return true
        val now = clock()
        val nextAt = store.attestationNextAt
        return now >= nextAt || nextAt - now > max(DAY, store.attestationLifetime)
    }

    /**
     * Starts a run in [scope] when one is due and none is going. Returns at once. When a run ends and another is due
     * (the user changed while it went, or [maybeStart] was refused while it held the slot), the next starts then.
     */
    fun maybeStart(scope: CoroutineScope): Job? = start(scope, restarts = 0)

    private fun start(scope: CoroutineScope, restarts: Int): Job? = synchronized(lock) {
        if (!isDue()) return null
        val token = Any()
        if (!running.compareAndSet(null, token)) return null
        runToken = token
        val job = scope.launch { run() }
        currentJob = job
        // invokeOnCompletion also runs when the scope was already cancelled and the body never started.
        job.invokeOnCompletion { cause ->
            running.compareAndSet(token, null)
            // A few in a row at most, so a schedule that somehow never saves can't loop.
            if (cause == null && restarts < MAX_RESTARTS && !retired && isDue()) start(scope, restarts + 1)
        }
        job
    }

    /**
     * This Attestor is being replaced (initialize ran again): cancel its run, free the one-run slot for the new
     * Attestor, give back the in-progress hold, and drop anything the old run would still save, so the new setup's
     * schedule stands.
     */
    fun retire(): Unit = synchronized(lock) {
        retired = true
        currentJob?.cancel()
        runToken?.let { running.compareAndSet(it, null) }
        val hold = holdAt
        if (hold != null && store.attestationNextAt == hold) {
            store.attestationNextAt = heldNextAt
            store.attestationUserId = heldUserId
        }
        holdAt = null
    }

    /** One run, whatever the schedule says about it being due (the caller checks [isDue]). Never throws. */
    suspend fun run(): AttestOutcome {
        if (retired) return AttestOutcome.NotDue
        val userId = store.userId ?: return AttestOutcome.NotDue
        runUserId = userId
        // A schedule made for another user (a shared device's last user) says nothing about this one: no backoff from
        // its failures, no lifetime from its verdict.
        if (store.attestationUserId != userId) {
            store.attestationFailures = 0
            store.attestationLifetime = 0
        }
        // Hold off other runs while this one goes, in the store: if the process is killed before the result is saved
        // (a background wake-up), the next wake-up doesn't ask Play Integrity again at once.
        val now = clock()
        heldNextAt = store.attestationNextAt
        heldUserId = store.attestationUserId
        store.attestationNextAt = now + IN_PROGRESS
        store.attestationUserId = userId
        holdAt = now + IN_PROGRESS
        val deviceId = store.deviceId
        return try {
            attempt(userId, deviceId, newChallengeOnBadNonce = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Throwable, not Exception: a NoClassDefFoundError (Play Integrity missing from the app) or any other
            // Error here must never reach the scope and crash the app.
            retryLater("unexpected ${e.javaClass.simpleName}: ${e.message}", null)
        }
    }

    private suspend fun attempt(userId: String, deviceId: String, newChallengeOnBadNonce: Boolean): AttestOutcome {
        val challenge = try {
            api.fraudChallenge(userId, deviceId)
        } catch (e: MapSocketError) {
            return apiError("challenge", e)
        }

        val token = try {
            withTimeout(tokenTimeoutMillis) { provider.requestToken(challenge.nonce, cloudProjectNumber) }
        } catch (e: TimeoutCancellationException) {
            return retryLater("Play Integrity didn't answer within ${tokenTimeoutMillis / 1000} s", null)
        } catch (e: IntegrityProviderException) {
            return integrityError(e)
        }

        val result = try {
            api.fraudAttest(userId, deviceId, challenge.nonce, token)
        } catch (e: MapSocketError) {
            // Used, expired or unknown: a fresh challenge, once. Twice in a row is something else; back off.
            if (e.status == 400 && e.code == "invalid_nonce" && newChallengeOnBadNonce) {
                Logger.d("Attestation nonce refused (${e.message}); asking for a new challenge.")
                return attempt(userId, deviceId, newChallengeOnBadNonce = false)
            }
            return apiError("attest", e)
        }
        return verdict(challenge, result)
    }

    private fun verdict(challenge: FraudChallenge, result: FraudAttestResult): AttestOutcome {
        val now = clock()
        if (result.verdict == AttestationVerdict.UNKNOWN) {
            return AttestOutcome.Verdict(AttestationVerdict.UNKNOWN, backOff("Google gave no verdict (unknown)", null))
        }
        val lifetime = lifetime(challenge, result, now)
        val nextAt = now + renewAfter(lifetime)
        if (!maySave("verdict")) return AttestOutcome.Verdict(result.verdict, nextAt)
        store.attestationLifetime = lifetime
        store.attestationFailures = 0
        store.attestationNextAt = nextAt
        store.attestationUserId = runUserId
        Logger.i("Device attestation: ${result.verdict.value}, expires ${result.expiresAt ?: "(not given)"}.")
        return AttestOutcome.Verdict(result.verdict, nextAt)
    }

    /**
     * How long the verdict lasts, from the server's clock only: the challenge was issued 5 minutes before its
     * `expiresAt`, so the lifetime is `attest.expiresAt - challenge.expiresAt + 5 min`, whatever the device clock
     * says. Falls back to the device clock if the challenge has no expiry, and to a day if the verdict has none.
     */
    private fun lifetime(challenge: FraudChallenge, result: FraudAttestResult, now: Long): Long {
        val expires = result.expiresAt?.let(::parseIsoMillis) ?: return DAY
        val issued = challenge.expiresAt?.let(::parseIsoMillis)?.minus(CHALLENGE_LIFETIME) ?: now
        return expires - issued
    }

    /**
     * When to attest again: ahead of expiry, by 10% of the lifetime or 10 minutes, whichever is more, so a fix sent
     * around the expiry still has a fresh verdict. (A run starts only around a track call or start-up, so renewing
     * exactly at expiry would leave the next fix without one.) At least [MIN_RENEW] away, so nothing can loop.
     */
    private fun renewAfter(lifetime: Long): Long =
        max(MIN_RENEW, lifetime - max(RENEW_LEAD, lifetime / 10))

    private fun integrityError(e: IntegrityProviderException): AttestOutcome {
        val what = "Play Integrity ${PlayIntegrityCodes.name(e.errorCode)}"
        return when (PlayIntegrityCodes.action(e.errorCode)) {
            IntegrityAction.RETRY_LATER -> retryLater(what, null)
            IntegrityAction.SKIP -> skip("$what: this device can't attest now")
            IntegrityAction.STOP -> stop(
                if (e.errorCode == PlayIntegrityCodes.CLOUD_PROJECT_NUMBER_IS_INVALID) {
                    "$what: check the cloudProjectNumber initialize option (the project with the Play Integrity API)"
                } else {
                    "$what: the server's nonce was refused"
                },
            )
        }
    }

    private fun apiError(step: String, e: MapSocketError): AttestOutcome {
        val what = "$step: ${e.status} ${e.code}"
        return when {
            e.status == 402 -> skip("$what: device attestation isn't on the Sandbox (it needs pay as you go)")
            e.status == 409 -> skip("$what: turn it on and set it up in the dashboard (Settings → Geofencing)")
            e.status == 400 && e.code == "invalid_attestation" ->
                retryLater("$what: the token was refused (is the package name in the dashboard this app's?)", null)
            e.status == 400 && e.code == "invalid_nonce" -> retryLater(what, null)
            e.status == 0 || e.status == 429 || e.status >= 500 || e.code == MapSocketError.INVALID_RESPONSE ->
                retryLater(what, e.retryAfter)
            else -> stop("$what: ${e.message}")
        }
    }

    private fun retryLater(reason: String, retryAfterSeconds: Long?): AttestOutcome =
        AttestOutcome.RetryLater(reason, backOff(reason, retryAfterSeconds))

    /**
     * 1 h after the first failure in a row, then 2, 4, 8, 16, and 24 h from then on. A longer `Retry-After` is
     * honoured up to 24 h.
     */
    private fun backOff(reason: String, retryAfterSeconds: Long?): Long {
        val failures = store.attestationFailures
        val wait = min(DAY, max(HOUR shl min(failures, 5), (retryAfterSeconds ?: 0) * 1000))
        val nextAt = clock() + wait
        if (!maySave(reason)) return nextAt
        store.attestationFailures = failures + 1
        store.attestationNextAt = nextAt
        store.attestationUserId = runUserId
        Logger.w("Device attestation: $reason; trying again in ${wait / MINUTE} min.")
        return nextAt
    }

    private fun skip(reason: String): AttestOutcome {
        val nextAt = clock() + DAY
        if (!maySave(reason)) return AttestOutcome.Skipped(reason, nextAt)
        store.attestationNextAt = nextAt
        store.attestationUserId = runUserId
        Logger.w("Device attestation skipped: $reason. Trying again in 24 h.")
        return AttestOutcome.Skipped(reason, nextAt)
    }

    private fun stop(reason: String): AttestOutcome {
        val nextAt = clock() + DAY
        if (!maySave(reason)) return AttestOutcome.Stopped(reason, nextAt)
        stopped = true
        store.attestationNextAt = nextAt
        store.attestationUserId = runUserId
        Logger.e("Device attestation stopped: $reason.")
        return AttestOutcome.Stopped(reason, nextAt)
    }

    /**
     * Whether this run's result may go into the schedule: this Attestor is still the SDK's (not [retire]d by a new
     * setup, whose fresh schedule it would overwrite), and the user is still the one it attested for.
     */
    private fun maySave(what: String): Boolean {
        if (retired) {
            Logger.d("Device attestation: a run from a replaced setup ended ($what); not saved.")
            return false
        }
        if (store.userId != runUserId) {
            Logger.d("Device attestation: the user changed during the run ($what); not saved, attesting the new user.")
            return false
        }
        holdAt = null
        return true
    }

    companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR

        /** How long a challenge nonce lasts (the API's 5 minutes). */
        const val CHALLENGE_LIFETIME = 5 * MINUTE

        /** Renew at least this long before a verdict expires. */
        const val RENEW_LEAD = 10 * MINUTE

        /** Never schedule the next run sooner than this after a verdict. */
        const val MIN_RENEW = 10 * MINUTE

        /** How long a run holds off others in the store; replaced by the result, or given back by [retire]. */
        const val IN_PROGRESS = HOUR

        /** Runs started again in a row when one ends and another is due. */
        const val MAX_RESTARTS = 3

        private val iso = Regex("""^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:?\d{2})$""")

        /** ISO-8601 date-time to epoch millis, or null. (No java.time: minSdk is 23.) */
        fun parseIsoMillis(s: String): Long? {
            val m = iso.matchEntire(s.trim()) ?: return null
            val g = m.groupValues
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            cal.clear()
            cal.set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt())
            val millis = g[7].takeIf { it.isNotEmpty() }?.padEnd(3, '0')?.take(3)?.toInt() ?: 0
            val offset = when (val z = g[8]) {
                "Z" -> 0L
                else -> {
                    val sign = if (z[0] == '-') -1 else 1
                    val digits = z.substring(1).replace(":", "")
                    sign * (digits.substring(0, 2).toLong() * HOUR + digits.substring(2, 4).toLong() * MINUTE)
                }
            }
            return cal.timeInMillis + millis - offset
        }
    }
}
