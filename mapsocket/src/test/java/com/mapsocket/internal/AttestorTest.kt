package com.mapsocket.internal

import com.mapsocket.AttestationVerdict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/** Device attestation with a fake Play Integrity provider and a MockWebServer API. No real Play Integrity calls. */
class AttestorTest {
    private val nonce1 = "N".repeat(43)
    private val nonce2 = "M".repeat(43)
    private val hour = Attestor.HOUR
    private val day = Attestor.DAY

    /** What happened, in order: API calls ("POST /v1/fraud/challenge") and token requests ("token <nonce>"). */
    private val log = CopyOnWriteArrayList<String>()
    private val bodies = CopyOnWriteArrayList<JSONObject>()
    private val responses = mutableMapOf<String, ConcurrentLinkedQueue<MockResponse>>()

    private lateinit var server: MockWebServer
    private lateinit var store: InMemoryStateStore
    private lateinit var api: TestApi
    private var now = NOW

    private fun respond(path: String, vararg r: MockResponse) {
        responses.getOrPut(path) { ConcurrentLinkedQueue() }.addAll(r)
    }

    private fun challengeOk(nonce: String = nonce1) =
        json("""{"nonce":"$nonce","expiresAt":"2025-12-11T08:05:00.000Z"}""")

    private fun verdict(v: String, expiresAt: String?) =
        json("""{"verdict":"$v","expiresAt":${expiresAt?.let { "\"$it\"" } ?: "null"}}""")

    /** A fake Play Integrity: returns "token-for-<nonce>", or throws the next queued error code. */
    private inner class FakeIntegrity(vararg errors: Int) : IntegrityProvider {
        val errors = ArrayDeque(errors.toList())
        val calls = CopyOnWriteArrayList<Pair<String, Long?>>()
        override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String {
            calls += nonce to cloudProjectNumber
            log += "token $nonce"
            errors.removeFirstOrNull()?.let { throw IntegrityProviderException(it, PlayIntegrityCodes.name(it)) }
            return "token-for-$nonce"
        }
    }

    @Before fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                log += "${request.method} $path"
                bodies += JSONObject(request.body.readUtf8().ifEmpty { "{}" })
                return responses[path]?.poll() ?: apiError(500, "server_error")
            }
        }
        server.start()
        // A schedule made for u1, the current user (a different user is due at once; see the user-change tests).
        store = InMemoryStateStore().apply { userId = "u1"; attestationUserId = "u1" }
        // No retries inside ApiClient unless a test asks for them, so each API error is one request.
        api = TestApi(server, Dispatchers.IO, retry = RetryPolicy(maxRetries = 0))
    }

    @After fun tearDown() = server.shutdown()

    private fun attestor(provider: IntegrityProvider, cloud: Long? = null, timeout: Long = 60_000, client: ApiClient = api.client) =
        Attestor(client, store, provider, cloud, clock = { now }, tokenTimeoutMillis = timeout)

    /* ---------------- order and verdicts ---------------- */

    @Test fun challengeThenTokenThenAttest() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"))
        val fake = FakeIntegrity()
        val out = attestor(fake, cloud = 123456789L).run()

        assertEquals(listOf("POST /v1/fraud/challenge", "token $nonce1", "POST /v1/fraud/attest"), log)
        assertEquals(nonce1 to 123456789L, fake.calls.single())
        val challenge = bodies[0]
        assertEquals("android", challenge.getString("platform"))
        assertEquals("u1", challenge.getString("userId"))
        assertEquals(store.deviceId, challenge.getString("deviceId"))
        val attest = bodies[1]
        assertEquals("android", attest.getString("platform"))
        assertEquals("u1", attest.getString("userId"))
        assertEquals(store.deviceId, attest.getString("deviceId"))
        assertEquals(nonce1, attest.getString("nonce"))
        assertEquals("token-for-$nonce1", attest.getString("token"))

        // A 24 h verdict (issued at NOW by the server's clock) is renewed 10% early: after 21.6 h.
        val renew = NOW + day - day / 10
        assertEquals(AttestOutcome.Verdict(AttestationVerdict.PASSED, renew), out)
        assertEquals(renew, store.attestationNextAt)
        assertEquals(day, store.attestationLifetime)
        assertEquals(0, store.attestationFailures)
    }

    @Test fun cloudProjectNumberIsOnlySentWhenSet() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"))
        val fake = FakeIntegrity()
        attestor(fake).run()
        assertNull(fake.calls.single().second)
    }

    @Test fun aFailedVerdictAlsoWaitsForItsExpiry() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("failed", "2025-12-11T14:00:00.000Z"))
        val out = attestor(FakeIntegrity()).run()
        assertEquals(AttestationVerdict.FAILED, (out as AttestOutcome.Verdict).verdict)
        assertEquals("6 h lifetime, renewed 36 min early", NOW + 6 * hour - 36 * Attestor.MINUTE, store.attestationNextAt)
    }

    @Test fun dueAtStartUpThenOnlyAheadOfExpiry() = runTest {
        val a = attestor(FakeIntegrity())
        assertTrue("due at start-up", a.isDue())
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"))
        a.run()
        assertFalse(a.isDue())
        val renew = NOW + day - day / 10
        now = renew - 1
        assertFalse("not before the renewal time", a.isDue())
        // A restart (a new Attestor on the same store) doesn't attest again either.
        assertFalse(attestor(FakeIntegrity()).isDue())
        now = renew
        assertTrue("due before expiresAt, so the next fix still has a fresh verdict", a.isDue())
        assertTrue(now < Attestor.parseIsoMillis("2025-12-12T08:00:00.000Z")!!)
    }

    @Test fun aShortVerdictIsRenewedTenMinutesEarly() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-11T09:00:00.000Z"))
        attestor(FakeIntegrity()).run()
        assertEquals("1 h lifetime: 10 min is more than 10%", NOW + 50 * Attestor.MINUTE, store.attestationNextAt)
    }

    @Test fun aVerdictExpiringAlmostAtOnceStillWaitsTenMinutes() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-11T08:00:01.000Z"))
        attestor(FakeIntegrity()).run()
        assertEquals(NOW + 10 * Attestor.MINUTE, store.attestationNextAt)
    }

    @Test fun theLifetimeComesFromTheServersClockNotTheDevices() = runTest {
        // The device clock is 3 h behind the server's. Renewal is 21.6 h from now on the device's own clock: not at
        // the server's expiresAt read on the device clock (which would be 3 h late).
        now = NOW - 3 * hour
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"))
        attestor(FakeIntegrity()).run()
        assertEquals(now + day - day / 10, store.attestationNextAt)
        // And 3 h ahead.
        now = NOW + 3 * hour
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"))
        attestor(FakeIntegrity()).run()
        assertEquals(now + day - day / 10, store.attestationNextAt)
    }

    @Test fun noExpiryOnAPassMeansADayLifetime() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", null))
        attestor(FakeIntegrity()).run()
        assertEquals(NOW + day - day / 10, store.attestationNextAt)
    }

    @Test fun noUserIdMeansNoRequests() = runTest {
        store.userId = null
        val a = attestor(FakeIntegrity())
        assertFalse(a.isDue())
        assertEquals(AttestOutcome.NotDue, a.run())
        assertEquals(0, server.requestCount)
    }

    /* ---------------- unknown and backoff ---------------- */

    @Test fun unknownBacksOffFromOneHourToADay() = runTest {
        val a = attestor(FakeIntegrity())
        val waits = mutableListOf<Long>()
        repeat(8) {
            respond("/v1/fraud/challenge", challengeOk())
            respond("/v1/fraud/attest", verdict("unknown", null))
            val out = a.run() as AttestOutcome.Verdict
            assertEquals(AttestationVerdict.UNKNOWN, out.verdict)
            waits += (out.nextAt - now) / hour
            now = out.nextAt
        }
        assertEquals(listOf(1L, 2, 4, 8, 16, 24, 24, 24), waits)
        // A verdict ends the backoff.
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", null))
        a.run()
        assertEquals(0, store.attestationFailures)
    }

    @Test fun backoffSurvivesARestart() = runTest {
        respond("/v1/fraud/challenge", challengeOk(), challengeOk())
        respond("/v1/fraud/attest", verdict("unknown", null), verdict("unknown", null))
        attestor(FakeIntegrity()).run()
        now = store.attestationNextAt
        val second = attestor(FakeIntegrity()).run() as AttestOutcome.Verdict
        assertEquals(2 * hour, second.nextAt - now)
    }

    /* ---------------- Play Integrity errors ---------------- */

    @Test fun everyPlayIntegrityCodeHasAnAction() {
        val c = PlayIntegrityCodes
        val expected = mapOf(
            c.NETWORK_ERROR to IntegrityAction.RETRY_LATER,
            c.TOO_MANY_REQUESTS to IntegrityAction.RETRY_LATER,
            c.GOOGLE_SERVER_UNAVAILABLE to IntegrityAction.RETRY_LATER,
            c.CLIENT_TRANSIENT_ERROR to IntegrityAction.RETRY_LATER,
            c.INTERNAL_ERROR to IntegrityAction.RETRY_LATER,
            c.OTHER to IntegrityAction.RETRY_LATER,
            -999 to IntegrityAction.RETRY_LATER,
            c.API_NOT_AVAILABLE to IntegrityAction.SKIP,
            c.PLAY_STORE_NOT_FOUND to IntegrityAction.SKIP,
            c.PLAY_STORE_ACCOUNT_NOT_FOUND to IntegrityAction.SKIP,
            c.APP_NOT_INSTALLED to IntegrityAction.SKIP,
            c.PLAY_SERVICES_NOT_FOUND to IntegrityAction.SKIP,
            c.APP_UID_MISMATCH to IntegrityAction.SKIP,
            c.CANNOT_BIND_TO_SERVICE to IntegrityAction.SKIP,
            c.PLAY_STORE_VERSION_OUTDATED to IntegrityAction.SKIP,
            c.PLAY_SERVICES_VERSION_OUTDATED to IntegrityAction.SKIP,
            c.CLOUD_PROJECT_NUMBER_IS_INVALID to IntegrityAction.STOP,
            c.NONCE_TOO_SHORT to IntegrityAction.STOP,
            c.NONCE_TOO_LONG to IntegrityAction.STOP,
            c.NONCE_IS_NOT_BASE64 to IntegrityAction.STOP,
        )
        expected.forEach { (code, action) -> assertEquals(c.name(code), action, c.action(code)) }
        // The numbers match the library's IntegrityErrorCode (1.7.0).
        assertEquals(-1, c.API_NOT_AVAILABLE)
        assertEquals(-3, c.NETWORK_ERROR)
        assertEquals(-8, c.TOO_MANY_REQUESTS)
        assertEquals(-16, c.CLOUD_PROJECT_NUMBER_IS_INVALID)
        assertEquals(-17, c.CLIENT_TRANSIENT_ERROR)
        assertEquals(-100, c.INTERNAL_ERROR)
    }

    @Test fun skipCodesWaitADayAndDontAttest() = runTest {
        for (code in listOf(PlayIntegrityCodes.API_NOT_AVAILABLE, PlayIntegrityCodes.PLAY_STORE_NOT_FOUND)) {
            log.clear()
            store.attestationNextAt = 0
            respond("/v1/fraud/challenge", challengeOk())
            val a = attestor(FakeIntegrity(code))
            val out = a.run()
            assertTrue("$code: $out", out is AttestOutcome.Skipped)
            assertEquals(NOW + day, store.attestationNextAt)
            assertEquals(listOf("POST /v1/fraud/challenge", "token $nonce1"), log)
            now = NOW + day
            assertTrue("tried again a day later", a.isDue())
            now = NOW
        }
    }

    @Test fun transientCodesRetryWithBackoff() = runTest {
        for ((i, code) in listOf(PlayIntegrityCodes.NETWORK_ERROR, PlayIntegrityCodes.TOO_MANY_REQUESTS).withIndex()) {
            respond("/v1/fraud/challenge", challengeOk())
            val out = attestor(FakeIntegrity(code)).run()
            assertTrue("$code: $out", out is AttestOutcome.RetryLater)
            assertEquals((1L shl i) * hour, store.attestationNextAt - now)
            now = store.attestationNextAt
        }
        assertFalse("no attest call after a token error", log.contains("POST /v1/fraud/attest"))
    }

    @Test fun anInvalidCloudProjectNumberStopsForTheProcess() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        val a = attestor(FakeIntegrity(PlayIntegrityCodes.CLOUD_PROJECT_NUMBER_IS_INVALID), cloud = 1L)
        val out = a.run()
        assertTrue(out is AttestOutcome.Stopped)
        assertTrue((out as AttestOutcome.Stopped).reason.contains("cloudProjectNumber"))
        now = NOW + 2 * day
        assertFalse("stopped in this process", a.isDue())
        assertNull(a.maybeStart(CoroutineScope(Dispatchers.Unconfined)))
        assertTrue("a new process tries again after a day", attestor(FakeIntegrity()).isDue())
    }

    @Test fun aSlowPlayIntegrityTimesOutAndRetriesLater() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        val hangs = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String = awaitCancellation()
        }
        val out = attestor(hangs, timeout = 1_000).run()
        assertTrue(out is AttestOutcome.RetryLater)
        assertEquals(hour, store.attestationNextAt - now)
    }

    @Test fun anErrorFromPlayIntegrityNeverEscapes() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        val missing = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String =
                throw NoClassDefFoundError("com/google/android/play/core/integrity/IntegrityManagerFactory")
        }
        assertTrue(attestor(missing).run() is AttestOutcome.RetryLater)
    }

    @Test fun anErrorNeverReachesTheScope() {
        respond("/v1/fraud/challenge", challengeOk())
        val missing = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String =
                throw NoClassDefFoundError("IntegrityManagerFactory")
        }
        val escaped = CopyOnWriteArrayList<Throwable>()
        // A scope whose handler records anything that escapes (without one, it would crash the process).
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> escaped += e })
        try {
            val job = attestor(missing).maybeStart(scope)
            runBlocking { withTimeout(5_000) { job!!.join() } }
            assertTrue("nothing escaped: $escaped", escaped.isEmpty())
            assertFalse(job!!.isCancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test fun anUnexpectedExceptionNeverEscapes() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        val broken = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String = error("boom")
        }
        assertTrue(attestor(broken).run() is AttestOutcome.RetryLater)
    }

    /* ---------------- API errors ---------------- */

    @Test fun planLimitAndAttestationOffWaitADayWithoutAToken() = runTest {
        for (code in listOf(402 to "plan_limit", 409 to "attestation_off", 409 to "attestation_not_configured")) {
            store.attestationNextAt = 0
            respond("/v1/fraud/challenge", apiError(code.first, code.second))
            val fake = FakeIntegrity()
            val out = attestor(fake).run()
            assertTrue("$code: $out", out is AttestOutcome.Skipped)
            assertEquals(NOW + day, store.attestationNextAt)
            assertTrue("$code: no token request", fake.calls.isEmpty())
        }
        assertEquals(0, store.attestationFailures)
    }

    @Test fun rateLimitedHonoursALongRetryAfter() = runTest {
        respond("/v1/fraud/challenge", apiError(429, "rate_limited").setHeader("Retry-After", "7200"))
        val out = attestor(FakeIntegrity()).run()
        assertTrue(out is AttestOutcome.RetryLater)
        assertEquals(2 * hour, store.attestationNextAt - now)
    }

    @Test fun aRetryAfterBeyondADayIsCappedAtADay() = runTest {
        respond("/v1/fraud/challenge", apiError(429, "rate_limited").setHeader("Retry-After", "604800"))
        assertTrue(attestor(FakeIntegrity()).run() is AttestOutcome.RetryLater)
        assertEquals(day, store.attestationNextAt - now)
    }

    @Test fun aNextRunSetByAWrongClockIsDueAtOnce() {
        val a = attestor(FakeIntegrity())
        // No verdict yet: backoffs and skips never wait more than a day.
        store.attestationNextAt = NOW + day
        assertFalse(a.isDue())
        store.attestationNextAt = NOW + day + 1
        assertTrue("more than a day off: set while the clock was ahead", a.isDue())
        // A 7-day verdict: up to its lifetime is believable, beyond it isn't.
        store.attestationLifetime = 168 * hour
        store.attestationNextAt = NOW + 150 * hour
        assertFalse(a.isDue())
        store.attestationNextAt = NOW + 90 * day
        assertTrue(a.isDue())
    }

    @Test fun aClockAheadDuringARunDoesntStopAttestationForMonths() = runTest {
        // The clock is 60 days ahead during a run that backs off, then gets corrected.
        now = NOW + 60 * day
        respond("/v1/fraud/challenge", apiError(503, "unavailable"))
        assertTrue(attestor(FakeIntegrity()).run() is AttestOutcome.RetryLater)
        now = NOW
        assertTrue(attestor(FakeIntegrity()).isDue())
        // The same after a verdict.
        now = NOW + 60 * day
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"))
        attestor(FakeIntegrity()).run()
        now = NOW
        assertTrue(attestor(FakeIntegrity()).isDue())
    }

    @Test fun rateLimitedIsNotRetriedByTheClientAndBacksOff() = runTest {
        // A client that retries other calls: the per-minute challenge limits (10 per device, 60 per client address)
        // don't clear in a few seconds, so a 429 goes straight to the attestor's backoff, not a burst of retries.
        val retrying = TestApi(server, Dispatchers.IO)
        repeat(4) { respond("/v1/fraud/challenge", apiError(429, "rate_limited")) }
        val fake = FakeIntegrity()
        val out = attestor(fake, client = retrying.client).run()
        assertTrue(out is AttestOutcome.RetryLater)
        assertEquals("one request, then backoff", 1, server.requestCount)
        assertTrue(retrying.sleeps.isEmpty())
        assertTrue("no token request", fake.calls.isEmpty())
        assertEquals(hour, store.attestationNextAt - now)
        assertFalse("not due again within the hour", attestor(fake, client = retrying.client).isDue())
    }

    @Test fun rateLimitedAttestIsNotRetriedByTheClientAndBacksOff() = runTest {
        val retrying = TestApi(server, Dispatchers.IO)
        respond("/v1/fraud/challenge", challengeOk())
        repeat(4) { respond("/v1/fraud/attest", apiError(429, "rate_limited")) }
        val out = attestor(FakeIntegrity(), client = retrying.client).run()
        assertTrue("a 429 isn't a verdict: $out", out is AttestOutcome.RetryLater)
        assertEquals("challenge + one attest", 2, server.requestCount)
        assertTrue(retrying.sleeps.isEmpty())
        assertEquals(hour, store.attestationNextAt - now)
    }

    @Test fun networkAndServerErrorsRetryLater() = runTest {
        respond("/v1/fraud/challenge", json("").setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertTrue(attestor(FakeIntegrity()).run() is AttestOutcome.RetryLater)
        now = store.attestationNextAt
        respond("/v1/fraud/challenge", json("<html>proxy</html>"))
        assertTrue("a response that isn't JSON", attestor(FakeIntegrity()).run() is AttestOutcome.RetryLater)
        now = store.attestationNextAt
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", apiError(503, "unavailable"))
        assertTrue(attestor(FakeIntegrity()).run() is AttestOutcome.RetryLater)
        assertEquals(4 * hour, store.attestationNextAt - now)
    }

    @Test fun anInvalidNonceGetsOneNewChallenge() = runTest {
        respond("/v1/fraud/challenge", challengeOk(nonce1), challengeOk(nonce2))
        respond("/v1/fraud/attest", apiError(400, "invalid_nonce"), verdict("passed", "2025-12-12T08:00:00.000Z"))
        val out = attestor(FakeIntegrity()).run()
        assertEquals(AttestationVerdict.PASSED, (out as AttestOutcome.Verdict).verdict)
        assertEquals(
            listOf(
                "POST /v1/fraud/challenge", "token $nonce1", "POST /v1/fraud/attest",
                "POST /v1/fraud/challenge", "token $nonce2", "POST /v1/fraud/attest",
            ),
            log,
        )
        assertEquals(nonce2, bodies[3].getString("nonce"))
        assertEquals("token-for-$nonce2", bodies[3].getString("token"))
    }

    @Test fun anInvalidNonceTwiceBacksOff() = runTest {
        respond("/v1/fraud/challenge", challengeOk(nonce1), challengeOk(nonce2))
        respond("/v1/fraud/attest", apiError(400, "invalid_nonce"), apiError(400, "invalid_nonce"))
        assertTrue(attestor(FakeIntegrity()).run() is AttestOutcome.RetryLater)
        assertEquals(2, log.count { it == "POST /v1/fraud/challenge" })
    }

    @Test fun anInvalidAttestationRetriesLater() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", apiError(400, "invalid_attestation"))
        val out = attestor(FakeIntegrity()).run()
        assertTrue(out is AttestOutcome.RetryLater)
        assertEquals(1, log.count { it == "POST /v1/fraud/challenge" })
    }

    @Test fun aBadKeyStops() = runTest {
        respond("/v1/fraud/challenge", apiError(401, "invalid_key"))
        val a = attestor(FakeIntegrity())
        assertTrue(a.run() is AttestOutcome.Stopped)
        assertFalse(a.isDue())
    }

    /* ---------------- never in the way of tracking ---------------- */

    @Test fun trackingIsNeverBlockedByAttestation() = runBlocking {
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"))
        respond("/v1/track", json(TRACK_OK))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stuck = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String {
                entered.complete(Unit)
                release.await()
                return "late-token"
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val a = Attestor(api.client, store, stuck, null, clock = { System.currentTimeMillis() })
            val job = a.maybeStart(scope)
            assertNotNull(job)
            assertNull("one run at a time", a.maybeStart(scope))
            withTimeout(5_000) { entered.await() }

            // Play Integrity is stuck; a track call goes through anyway.
            val engine = TrackEngine(api.client, store, TrackQueue(InMemoryQueueStorage()), DeviceInfo(deviceOS = "Android 15", deviceMake = "Google", deviceModel = "Pixel 9"))
            val out = withTimeout(5_000) { engine.process(fix(at = System.currentTimeMillis()), foreground = true) }
            assertTrue("$out", out is TrackOutcome.Sent)
            assertTrue(job!!.isActive)
            assertFalse(log.contains("POST /v1/fraud/attest"))

            release.complete(Unit)
            withTimeout(5_000) { job.join() }
            assertEquals("late-token", bodies.last().getString("token"))
            assertFalse("the verdict sets the next run", a.isDue())
        } finally {
            scope.cancel()
        }
    }

    @Test fun maybeStartReturnsAtOnceAndOnlyWhenDue() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            store.attestationNextAt = NOW + hour
            assertNull(attestor(FakeIntegrity()).maybeStart(scope))
            assertEquals(0, server.requestCount)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aCancelledScopeDoesntWedgeTheGuard() {
        val dead = CoroutineScope(SupervisorJob()).also { it.cancel() }
        val a = attestor(FakeIntegrity())
        runBlocking { a.maybeStart(dead)?.join() }
        val live = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            respond("/v1/fraud/challenge", challengeOk())
            respond("/v1/fraud/attest", verdict("passed", null))
            val job = a.maybeStart(live)
            assertNotNull(job)
            runBlocking { withTimeout(5_000) { job!!.join() } }
        } finally {
            live.cancel()
        }
    }

    /* ---------------- a new user, a new setup ---------------- */

    @Test fun aNewUserIsDueAtOnce() = runTest {
        respond("/v1/fraud/challenge", challengeOk(), challengeOk(nonce2))
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"), verdict("passed", "2025-12-12T08:00:00.000Z"))
        val a = attestor(FakeIntegrity())
        a.run()
        assertFalse("u1 attested: not due until renewal", a.isDue())

        store.userId = "u2"
        assertTrue("a shared device's next user is attested straight away", a.isDue())
        a.run()
        assertEquals("u2", bodies.last().getString("userId"))
        assertEquals("u2", store.attestationUserId)
        assertFalse(a.isDue())
    }

    @Test fun anUpgradedInstallWithoutAScheduleOwnerIsDueOnce() {
        store.attestationNextAt = NOW + hour
        store.attestationUserId = null
        assertTrue(attestor(FakeIntegrity()).isDue())
    }

    @Test fun aRunThatEndsAfterTheUserChangedIsNotSavedAndTheNewUserIsAttested() {
        respond("/v1/fraud/challenge", challengeOk(), challengeOk(nonce2))
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"), verdict("failed", "2025-12-11T14:00:00.000Z"))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = object : IntegrityProvider {
            var calls = 0
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String {
                if (calls++ == 0) {
                    entered.complete(Unit)
                    release.await()
                }
                return "token-for-$nonce"
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val a = attestor(first)
            val job = a.maybeStart(scope)!!
            runBlocking { withTimeout(5_000) { entered.await() } }
            store.userId = "u2"
            assertNull("u1's run still holds the slot", a.maybeStart(scope))
            release.complete(Unit)
            runBlocking {
                withTimeout(5_000) {
                    job.join()
                    while (a.currentJob === job) kotlinx.coroutines.delay(10)
                    a.currentJob!!.join()
                }
            }
            val challenges = bodies.filterIndexed { i, _ -> log.filter { it.startsWith("POST") }[i] == "POST /v1/fraud/challenge" }
            assertEquals(listOf("u1", "u2"), challenges.map { it.getString("userId") })
            assertEquals("u2", store.attestationUserId)
            assertEquals("u2's verdict (failed, 6 h) set the schedule, not u1's", NOW + 6 * hour - 36 * Attestor.MINUTE, store.attestationNextAt)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aReplacedSetupFreesTheSlotAndItsLateResultIsDropped() {
        val shared = java.util.concurrent.atomic.AtomicReference<Any?>(null)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // Play's Task can't be cancelled: the old run's token request ends after it was replaced, with a setup error.
        val old = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String {
                entered.complete(Unit)
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                throw IntegrityProviderException(PlayIntegrityCodes.CLOUD_PROJECT_NUMBER_IS_INVALID, "bad number")
            }
        }
        respond("/v1/fraud/challenge", challengeOk(), challengeOk(nonce2))
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val a = Attestor(api.client, store, old, 1L, clock = { now }, running = shared)
            val oldJob = a.maybeStart(scope)!!
            runBlocking { withTimeout(5_000) { entered.await() } }

            // initialize() again with the right number: the old Attestor is retired, the schedule reset.
            a.retire()
            store.attestationNextAt = 0
            store.attestationFailures = 0
            val fresh = FakeIntegrity()
            val b = Attestor(api.client, store, fresh, 123456789L, clock = { now }, running = shared)
            val newJob = b.maybeStart(scope)
            assertNotNull("the new setup starts at once", newJob)
            runBlocking { withTimeout(5_000) { newJob!!.join() } }
            assertEquals(123456789L, fresh.calls.single().second)
            val renew = NOW + day - day / 10
            assertEquals(renew, store.attestationNextAt)

            release.complete(Unit)
            runBlocking { withTimeout(5_000) { oldJob.join() } }
            assertEquals("the old run's stop didn't push the schedule out by a day", renew, store.attestationNextAt)
            assertTrue(b.isDue().not())
            assertNull("the old Attestor starts nothing more", a.maybeStart(scope))
        } finally {
            scope.cancel()
        }
    }

    /* ---------------- holds, restarts, a new user's backoff, a new project ---------------- */

    @Test fun aRunHoldsOffOthersInTheStoreBeforeAskingPlayIntegrity() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"))
        var seen: Long? = null
        val peek = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String {
                seen = store.attestationNextAt
                return "token-for-$nonce"
            }
        }
        val a = attestor(peek)
        a.run()
        assertEquals("a process killed now isn't due again for an hour", NOW + Attestor.IN_PROGRESS, seen)
        assertEquals("the verdict replaced the hold", NOW + day - day / 10, store.attestationNextAt)
    }

    @Test fun aKilledRunIsNotDueAgainUntilTheHoldEnds() = runTest {
        respond("/v1/fraud/challenge", challengeOk())
        val killed = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String = awaitCancellation()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val job = attestor(killed).maybeStart(scope)!!
            runBlocking { withTimeout(5_000) { while (!log.contains("POST /v1/fraud/challenge")) kotlinx.coroutines.delay(10) } }
            kotlinx.coroutines.delay(50)
            job.cancel() // as good as the process dying: nothing after the hold is saved
        } finally {
            scope.cancel()
        }
        // The next process (a new Attestor, same store): not due until the hold ends.
        val next = attestor(FakeIntegrity())
        assertFalse(next.isDue())
        now = NOW + Attestor.IN_PROGRESS
        assertTrue(next.isDue())
    }

    @Test fun retireGivesBackTheSchedulesUserToo() {
        // The schedule belongs to the device's last user, far from due; this user is due because it is someone else.
        store.attestationUserId = "previous-user"
        store.attestationNextAt = NOW + 20 * Attestor.HOUR
        val shared = java.util.concurrent.atomic.AtomicReference<Any?>(null)
        val entered = CompletableDeferred<Unit>()
        respond("/v1/fraud/challenge", challengeOk())
        val stuck = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val a = Attestor(api.client, store, stuck, null, clock = { now }, running = shared)
            val job = a.maybeStart(scope)!!
            runBlocking { withTimeout(5_000) { entered.await() } }
            assertEquals("the hold records this run's user", "u1", store.attestationUserId)
            a.retire()
            runBlocking { withTimeout(5_000) { job.join() } }
            assertEquals("previous-user", store.attestationUserId)
            val b = Attestor(api.client, store, FakeIntegrity(), null, clock = { now }, running = shared)
            assertTrue("not left waiting on the previous user's next-run time", b.isDue())
        } finally {
            scope.cancel()
        }
    }

    @Test fun retireGivesTheHoldBack() {
        store.attestationNextAt = 0
        val shared = java.util.concurrent.atomic.AtomicReference<Any?>(null)
        val entered = CompletableDeferred<Unit>()
        respond("/v1/fraud/challenge", challengeOk())
        val stuck = object : IntegrityProvider {
            override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val a = Attestor(api.client, store, stuck, null, clock = { now }, running = shared)
            val job = a.maybeStart(scope)!!
            runBlocking { withTimeout(5_000) { entered.await() } }
            assertEquals(NOW + Attestor.IN_PROGRESS, store.attestationNextAt)
            a.retire()
            assertEquals("initialize again with the same setup: the new Attestor is due at once", 0L, store.attestationNextAt)
            assertNull("the slot is free", shared.get())
            assertNull("a retired Attestor starts nothing", a.maybeStart(scope))
            runBlocking { withTimeout(5_000) { job.join() } }
            val b = Attestor(api.client, store, FakeIntegrity(), null, clock = { now }, running = shared)
            assertTrue(b.isDue())
        } finally {
            scope.cancel()
        }
    }

    @Test fun aRetiredAttestorsRunDoesNothing() = runTest {
        val a = attestor(FakeIntegrity())
        a.retire()
        assertEquals(AttestOutcome.NotDue, a.run())
        assertEquals(0, server.requestCount)
        assertEquals(0L, store.attestationNextAt)
    }

    @Test fun aUserChangeAfterTheResultWasSavedStillGetsItsRun() {
        respond("/v1/fraud/challenge", challengeOk(), challengeOk(nonce2))
        respond("/v1/fraud/attest", verdict("passed", "2025-12-12T08:00:00.000Z"), verdict("passed", "2025-12-12T08:00:00.000Z"))
        // setUserId("u2") lands just after u1's verdict is saved, while u1's job still holds the slot.
        val racy = object : StateStore by store {
            override var attestationLifetime: Long
                get() = store.attestationLifetime
                set(v) {
                    store.attestationLifetime = v
                    if (store.userId == "u1" && v > 0) store.userId = "u2"
                }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val a = Attestor(api.client, racy, FakeIntegrity(), null, clock = { now })
            val job = a.maybeStart(scope)!!
            runBlocking {
                withTimeout(5_000) {
                    job.join()
                    while (a.currentJob === job) kotlinx.coroutines.delay(10)
                    a.currentJob!!.join()
                }
            }
            val challenges = log.filter { it.startsWith("POST") }.zip(bodies).filter { it.first == "POST /v1/fraud/challenge" }
            assertEquals(listOf("u1", "u2"), challenges.map { it.second.getString("userId") })
            assertEquals("u2", store.attestationUserId)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aNewUserDoesntInheritTheLastUsersBackoff() = runTest {
        store.attestationFailures = 5 // u1's: the next wait would be 24 h
        store.attestationLifetime = 30 * day
        store.attestationNextAt = NOW + day
        store.userId = "u2"
        respond("/v1/fraud/challenge", apiError(503, "unavailable"))
        val out = attestor(FakeIntegrity()).run()
        assertTrue(out is AttestOutcome.RetryLater)
        assertEquals("u2 starts the ladder at 1 h", NOW + hour, store.attestationNextAt)
        assertEquals(1, store.attestationFailures)
        assertEquals(0L, store.attestationLifetime)
        assertEquals("u2", store.attestationUserId)
    }

    @Test fun anotherProjectStartsTheScheduleAfresh() {
        fun saved() = InMemoryStateStore().apply {
            publishableKey = "pk_live_a"
            baseUrl = null
            cloudProjectNumber = 1L
            attestationEnabled = true
            attestationNextAt = NOW + day
            attestationFailures = 4
            attestationLifetime = day
            attestationUserId = "u1"
        }
        val sameSetup = saved().also { AttestationSchedule.resetForSetup(it, "pk_live_a", null, 1L, true) }
        assertEquals(NOW + day, sameSetup.attestationNextAt)
        assertEquals(4, sameSetup.attestationFailures)

        for (s in listOf(
            saved().also { AttestationSchedule.resetForSetup(it, "pk_live_b", null, 1L, true) },
            saved().also { AttestationSchedule.resetForSetup(it, "pk_live_a", "https://staging.example.test", 1L, true) },
        )) {
            assertEquals(0L, s.attestationNextAt)
            assertEquals(0, s.attestationFailures)
            assertEquals(0L, s.attestationLifetime)
            assertNull(s.attestationUserId)
        }

        val newNumber = saved().also { AttestationSchedule.resetForSetup(it, "pk_live_a", null, 2L, true) }
        assertEquals(0L, newNumber.attestationNextAt)
        assertEquals(0, newNumber.attestationFailures)
        assertEquals("same project: the verdict's user stands", "u1", newNumber.attestationUserId)

        val firstInit = InMemoryStateStore().also { AttestationSchedule.resetForSetup(it, "pk_live_a", null, null, false) }
        assertEquals(0L, firstInit.attestationNextAt)
    }

    /* ---------------- setup gate and parsing ---------------- */

    /** The class the gate loads is kept whole in minified apps (not just its name, which still allows removing it). */
    @Test fun consumerRulesKeepThePlayIntegrityClass() {
        val rules = java.io.File("consumer-rules.pro").readText()
        val cls = com.google.android.play.core.integrity.IntegrityManagerFactory::class.java.name
        assertTrue(rules.lines().any { it.trim() == "-keep class $cls" })
    }

    /** The gate MapSocket builds the Attestor (and so the Play Integrity provider) through. */
    @Test fun theGateNeverMakesTheProviderWhenOffOrTooOld() {
        var made = 0
        assertNull(AttestationGate.ifAllowed(enabled = false, sdkInt = 35) { made++ })
        assertNull(AttestationGate.ifAllowed(enabled = true, sdkInt = 23) { made++ })
        assertEquals(0, made)
        assertNotNull(AttestationGate.ifAllowed(enabled = true, sdkInt = 24) { made++ })
        assertEquals(1, made)
    }

    @Test fun aMissingPlayIntegrityLibraryIsDetected() {
        assertTrue("on the test classpath", AttestationGate.libraryPresent())
        assertFalse(AttestationGate.libraryPresent { throw NoClassDefFoundError("com/google/android/play/core/integrity/IntegrityManagerFactory") })
        assertFalse(AttestationGate.libraryPresent { throw ClassNotFoundException("IntegrityManagerFactory") })
    }

    @Test fun parsesIsoTimes() {
        assertEquals(NOW, Attestor.parseIsoMillis("2025-12-11T08:00:00.000Z"))
        assertEquals(NOW, Attestor.parseIsoMillis("2025-12-11T08:00:00Z"))
        assertEquals(NOW + 123, Attestor.parseIsoMillis("2025-12-11T08:00:00.123456Z"))
        assertEquals(NOW, Attestor.parseIsoMillis("2025-12-11T13:00:00+05:00"))
        assertEquals(NOW, Attestor.parseIsoMillis("2025-12-11T03:00:00-0500"))
        assertNull(Attestor.parseIsoMillis("tomorrow"))
    }
}
