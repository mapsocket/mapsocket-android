package com.mapsocket.internal

import com.mapsocket.MapSocketError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TrackEngineTest {
    private lateinit var server: MockWebServer
    private lateinit var store: InMemoryStateStore
    private lateinit var queue: TrackQueue
    private lateinit var engine: TrackEngine
    private var now = NOW

    private val device = DeviceInfo(deviceOS = "Android 15", deviceMake = "Google", deviceModel = "Pixel 9")

    @Before fun setUp() {
        server = MockWebServer().apply { start() }
        store = InMemoryStateStore().apply { userId = "u1" }
        queue = TrackQueue(InMemoryQueueStorage())
        engine = TrackEngine(TestApi(server, Dispatchers.IO).client, store, queue, device, clock = { now })
    }

    @After fun tearDown() = server.shutdown()

    private fun sentBody() = JSONObject(server.takeRequest().body.readUtf8())

    private fun offline(times: Int = 4) =
        repeat(times) { server.enqueue(json("").setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }

    @Test fun buildsTheFullTrackBody() = runTest {
        store.description = "Courier"
        store.metadata = mapOf("shift" to "am", "n" to 2)
        server.enqueue(json(TRACK_OK))
        val out = engine.process(fix(at = NOW - 5_000), foreground = true)
        assertTrue(out is TrackOutcome.Sent)
        val b = sentBody()
        assertEquals("u1", b.getString("userId"))
        assertEquals(store.deviceId, b.getString("deviceId"))
        assertEquals(38.7102, b.getDouble("latitude"), 0.0)
        assertEquals(-9.1404, b.getDouble("longitude"), 0.0)
        assertEquals(12.0, b.getDouble("accuracy"), 0.0)
        assertFalse(b.getBoolean("stopped"))
        assertTrue(b.getBoolean("foreground"))
        assertFalse(b.getBoolean("mocked"))
        assertEquals("Android", b.getString("deviceType"))
        assertEquals("Android 15", b.getString("deviceOS"))
        assertEquals("Google", b.getString("deviceMake"))
        assertEquals("Pixel 9", b.getString("deviceModel"))
        assertEquals("2025-12-11T07:59:55.000Z", b.getString("recordedAt"))
        assertEquals("Courier", b.getString("description"))
        assertEquals("am", b.getJSONObject("metadata").getString("shift"))

        val result = (out as TrackOutcome.Sent).result
        assertEquals("user.entered_geofence", result.events.single().rawType)
        assertEquals("Chiado", result.events.single().geofence!!.description)
        assertEquals(38.7102, result.events.single().location!!.latitude, 0.0)
        assertEquals("PT", result.country!!.code)
    }

    @Test fun mockedFixIsFlagged() = runTest {
        server.enqueue(json(TRACK_OK))
        engine.process(fix(mocked = true), foreground = false)
        val b = sentBody()
        assertTrue(b.getBoolean("mocked"))
        assertFalse(b.getBoolean("foreground"))
    }

    @Test fun speedCourseAndDeviceSignalsAreSent() = runTest {
        val checks = mutableListOf<Unit>()
        val signalled = DeviceInfo(
            deviceOS = "Android 15",
            deviceMake = "Google",
            deviceModel = "Pixel 9",
            emulator = false,
            rootedCheck = { checks += Unit; true },
        )
        val e = TrackEngine(TestApi(server, Dispatchers.IO).client, store, queue, signalled, clock = { now })
        repeat(2) { server.enqueue(json(TRACK_OK)) }
        e.process(fix(speed = 4.5, course = 182.0), foreground = true)
        val b = sentBody()
        assertEquals(4.5, b.getDouble("speed"), 0.0)
        assertEquals(182.0, b.getDouble("course"), 0.0)
        assertFalse(b.getBoolean("emulator"))
        assertTrue(b.getBoolean("rooted"))
        assertFalse("webdriver is browser-only", b.has("webdriver"))
        now = NOW + 60_000
        e.process(fix(at = now), foreground = true)
        sentBody()
        assertEquals("the root check runs once", 1, checks.size)
    }

    @Test fun unknownSpeedCourseAndUncheckedSignalsAreOmitted() = runTest {
        server.enqueue(json(TRACK_OK))
        engine.process(fix(speed = null, course = null), foreground = false)
        val b = sentBody()
        assertFalse(b.has("speed"))
        assertFalse(b.has("course"))
        assertFalse(b.has("emulator"))
        assertFalse(b.has("rooted"))
    }

    @Test fun invalidSpeedAndCourseAreNeverSent() = runTest {
        server.enqueue(json(TRACK_OK))
        engine.process(fix(speed = -1.0, course = -1.0), foreground = false)
        val b = sentBody()
        assertFalse(b.has("speed"))
        assertFalse(b.has("course"))
    }

    @Test fun aFailingRootCheckIsOmitted() = runTest {
        val d = DeviceInfo(deviceOS = "Android 15", deviceMake = "Google", deviceModel = "Pixel 9", rootedCheck = { error("boom") })
        val e = TrackEngine(TestApi(server, Dispatchers.IO).client, store, queue, d, clock = { now })
        server.enqueue(json(TRACK_OK))
        assertTrue(e.process(fix(), foreground = false) is TrackOutcome.Sent)
        assertFalse(sentBody().has("rooted"))
    }

    @Test fun missingAccuracyIsOmitted() = runTest {
        server.enqueue(json(TRACK_OK))
        engine.process(fix(accuracy = null), foreground = false)
        assertFalse(sentBody().has("accuracy"))
    }

    @Test fun noUserIdFailsWithoutARequest() = runTest {
        store.userId = null
        val out = engine.process(fix(), false)
        assertEquals(MapSocketError.MISSING_USER_ID, (out as TrackOutcome.Failed).error.code)
        assertEquals(0, server.requestCount)
    }

    @Test fun skipRulesSendNothing() = runTest {
        assertEquals(SkipReason.TOO_OLD, (engine.process(fix(at = NOW - 180_000), false) as TrackOutcome.Skipped).reason)
        assertEquals(SkipReason.TOO_INACCURATE, (engine.process(fix(accuracy = 1500.0), false) as TrackOutcome.Skipped).reason)
        assertEquals(0, server.requestCount)
    }

    @Test fun sendsStoppedTrueWhenStationary() = runTest {
        repeat(2) { server.enqueue(json(TRACK_OK)) }
        engine.process(fix(), false)
        assertFalse(sentBody().getBoolean("stopped"))
        now = NOW + 200_000
        val out = engine.process(fix(lat = 38.7103, at = now), false) as TrackOutcome.Sent
        assertTrue(sentBody().getBoolean("stopped"))
        assertTrue(out.result.stopped)
    }

    @Test fun stopWhenStationarySendsOneStoppedThenGoesQuietUntilMoving() = runTest {
        repeat(3) { server.enqueue(json(TRACK_OK)) }
        engine.process(fix(), false, stopWhenStationary = true)
        now = NOW + 200_000
        assertTrue(engine.process(fix(at = now), false, stopWhenStationary = true) is TrackOutcome.Sent)
        now = NOW + 400_000
        val quiet = engine.process(fix(at = now), false, stopWhenStationary = true)
        assertEquals(SkipReason.STATIONARY, (quiet as TrackOutcome.Skipped).reason)
        // trackOnce (force) still sends.
        server.enqueue(json(TRACK_OK))
        assertTrue(engine.process(fix(at = now), false, stopWhenStationary = true, force = true) is TrackOutcome.Sent)
        // Moving again sends.
        now = NOW + 500_000
        val moved = engine.process(fix(lat = 38.72, at = now), false, stopWhenStationary = true)
        assertTrue(moved is TrackOutcome.Sent)
        assertEquals(4, server.requestCount)
    }

    @Test fun networkFailureQueuesAndReplaysInOrderWithOriginalRecordedAt() = runTest {
        offline()
        val first = engine.process(fix(lat = 1.0, at = NOW - 60_000), false)
        assertEquals(MapSocketError.NETWORK_ERROR, (first as TrackOutcome.Queued).error.code)
        // Still offline for the second fix: replay of #1 fails, #2 goes behind it.
        offline()
        now = NOW + 30_000
        assertTrue(engine.process(fix(lat = 2.0, at = now), false) is TrackOutcome.Queued)
        assertEquals(listOf(1.0, 2.0), queue.snapshot().map { it.getDouble("latitude") })
        repeat(8) { server.takeRequest() } // drain the failed attempts

        // Back online: #1, #2 replayed, then #3.
        repeat(3) { server.enqueue(json(TRACK_OK)) }
        now = NOW + 60_000
        val third = engine.process(fix(lat = 3.0, at = now), false) as TrackOutcome.Sent
        val bodies = List(3) { sentBody() }
        assertEquals(listOf(1.0, 2.0, 3.0), bodies.map { it.getDouble("latitude") })
        assertEquals("2025-12-11T07:59:00.000Z", bodies[0].getString("recordedAt"))
        assertEquals("2025-12-11T08:00:30.000Z", bodies[1].getString("recordedAt"))
        assertEquals(2, third.replayed.size)
        assertEquals(1.0, third.replayed[0].location!!.latitude, 0.0)
        assertTrue(queue.isEmpty())
    }

    @Test fun rateLimitedAfterRetriesIsQueued() = runTest {
        repeat(4) { server.enqueue(apiError(429, "rate_limited").setHeader("Retry-After", "1")) }
        assertTrue(engine.process(fix(), false) is TrackOutcome.Queued)
        assertEquals(1, queue.size)
    }

    @Test fun permanentFailureIsNotQueued() = runTest {
        server.enqueue(apiError(400, "invalid_request"))
        val out = engine.process(fix(), false)
        assertEquals(400, (out as TrackOutcome.Failed).error.status)
        assertTrue(queue.isEmpty())
    }

    @Test fun queuedItemRejectedOnReplayIsDroppedAndReplayContinues() = runTest {
        queue.add(JSONObject().put("userId", "u1").put("latitude", 1.0).put("longitude", 1.0))
        queue.add(JSONObject().put("userId", "u1").put("latitude", 2.0).put("longitude", 2.0))
        server.enqueue(apiError(400, "invalid_request"))
        server.enqueue(json(TRACK_OK))
        server.enqueue(json(TRACK_OK))
        val out = engine.process(fix(lat = 3.0), false) as TrackOutcome.Sent
        assertEquals(1, out.replayed.size)
        assertTrue(queue.isEmpty())
        assertEquals(3, server.requestCount)
    }

    @Test fun queueKeepsOnlyFiftyWhileOffline() = runTest {
        val tiny = TrackEngine(
            TestApi(server, Dispatchers.IO, retry = RetryPolicy(maxRetries = 0)).client,
            store, queue, device, clock = { now },
        )
        for (i in 1..55) {
            server.enqueue(json("").setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            tiny.process(fix(lat = i.toDouble(), at = now), false)
        }
        assertEquals(50, queue.size)
        assertEquals(6.0, queue.peek()!!.getDouble("latitude"), 0.0)
    }

    @Test fun flushReplaysWithoutANewFix() = runTest {
        queue.add(JSONObject().put("userId", "u1").put("latitude", 1.0).put("longitude", 1.0))
        server.enqueue(json(TRACK_OK))
        val (replayed, error) = engine.flush()
        assertEquals(1, replayed.size)
        assertEquals(null, error)
        assertTrue(queue.isEmpty())
    }
    /* ---------------- time zone ---------------- */

    private fun engineIn(zone: String?, retry: RetryPolicy = RetryPolicy()) = TrackEngine(
        TestApi(server, Dispatchers.IO, retry = retry).client, store, queue, device, clock = { now }, timeZone = { zone },
    )

    @Test fun everyTrackCallSendsTheTimeZone() = runTest {
        val e = engineIn("Asia/Karachi")
        repeat(2) { server.enqueue(json(TRACK_OK)) }
        e.process(fix(), foreground = true)
        assertEquals("Asia/Karachi", sentBody().getString("timeZone"))
        now = NOW + 60_000
        e.process(fix(lat = 38.72, at = now), foreground = false)
        assertEquals("Asia/Karachi", sentBody().getString("timeZone"))
    }

    @Test fun theDefaultIsTheDevicesZone() = runTest {
        val saved = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Sao_Paulo"))
            server.enqueue(json(TRACK_OK))
            engine.process(fix(), foreground = true)
            assertEquals("America/Sao_Paulo", sentBody().getString("timeZone"))
            assertEquals("America/Sao_Paulo", TimeZones.deviceDefault())
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("GMT+05:30"))
            assertEquals("a custom offset isn't an IANA name", null, TimeZones.deviceDefault())
        } finally {
            java.util.TimeZone.setDefault(saved)
        }
    }

    @Test fun noZoneNoField() = runTest {
        server.enqueue(json(TRACK_OK))
        engineIn(null).process(fix(), foreground = true)
        assertFalse(sentBody().has("timeZone"))
    }

    @Test fun aRefusedTimeZoneIsDroppedNotRetried() = runTest {
        val e = engineIn("Mars/Olympus_Mons")
        server.enqueue(apiError(400, "invalid_input", "timeZone: unknown time zone"))
        server.enqueue(json(TRACK_OK))
        val out = e.process(fix(), foreground = true)
        assertTrue("the fix still goes through: $out", out is TrackOutcome.Sent)
        assertEquals("Mars/Olympus_Mons", sentBody().getString("timeZone"))
        assertFalse("sent once more, without it", sentBody().has("timeZone"))
        assertTrue(e.timeZoneRejected)
        // Later calls leave it out from the start: one request each.
        server.enqueue(json(TRACK_OK))
        now = NOW + 60_000
        e.process(fix(lat = 38.72, at = now), foreground = true)
        assertFalse(sentBody().has("timeZone"))
        assertEquals(3, server.requestCount)
    }

    @Test fun anotherValidationErrorKeepsTheTimeZoneAndIsntResent() = runTest {
        val e = engineIn("Europe/Lisbon")
        server.enqueue(apiError(400, "invalid_input", "metadata: too many keys"))
        val out = e.process(fix(), foreground = true)
        assertTrue(out is TrackOutcome.Failed)
        assertEquals(1, server.requestCount)
        assertFalse(e.timeZoneRejected)
    }

    @Test fun aQueuedFixWithARefusedTimeZoneIsReplayedWithoutIt() = runTest {
        queue.add(JSONObject().put("userId", "u1").put("latitude", 1.0).put("longitude", 1.0).put("timeZone", "Mars/Olympus_Mons"))
        server.enqueue(apiError(400, "invalid_input", "timeZone: unknown time zone"))
        server.enqueue(json(TRACK_OK))
        server.enqueue(json(TRACK_OK))
        val out = engineIn("Mars/Olympus_Mons").process(fix(lat = 3.0), false) as TrackOutcome.Sent
        assertEquals("the queued fix isn't lost", 1, out.replayed.size)
        sentBody()
        assertFalse(sentBody().has("timeZone"))
        val fresh = sentBody()
        assertEquals(3.0, fresh.getDouble("latitude"), 0.0)
        assertFalse(fresh.has("timeZone"))
    }

    @Test fun trackBodyPutsTheTimeZoneOnlyWhenGiven() {
        val with = TrackBody.build("u", fix(), false, true, "d", device, null, null, timeZone = "Asia/Tokyo")
        assertEquals("Asia/Tokyo", with.getString("timeZone"))
        assertFalse(TrackBody.build("u", fix(), false, true, "d", device, null, null).has("timeZone"))
    }
}
