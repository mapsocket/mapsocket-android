package com.mapsocket.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackRulesTest {
    // ---------- skip rules ----------

    @Test fun freshAccurateFixIsSent() = assertNull(TrackRules.skipReason(fix(at = NOW - 1_000), NOW))

    @Test fun fixOlderThanTwoMinutesIsSkipped() {
        assertNull(TrackRules.skipReason(fix(at = NOW - 120_000), NOW))
        assertEquals(SkipReason.TOO_OLD, TrackRules.skipReason(fix(at = NOW - 120_001), NOW))
    }

    @Test fun fixLessAccurateThan1000mIsSkipped() {
        assertNull(TrackRules.skipReason(fix(accuracy = 1000.0), NOW))
        assertEquals(SkipReason.TOO_INACCURATE, TrackRules.skipReason(fix(accuracy = 1000.1), NOW))
    }

    @Test fun missingAccuracyIsNotSkipped() = assertNull(TrackRules.skipReason(fix(accuracy = null), NOW))

    // ---------- stationary detection ----------

    private val detector = StationaryDetector()

    @Test fun firstFixSetsAnchorAndIsMoving() {
        val r = detector.update(null, fix())
        assertFalse(r.stopped)
        assertTrue(r.newAnchor)
        assertEquals(NOW, r.state.sinceMillis)
    }

    @Test fun staysWithinRadiusForThreeMinutesIsStopped() {
        val a = detector.update(null, fix()).state
        // ~30 m north, 2 min later: not yet.
        val early = detector.update(a, fix(lat = 38.7105, at = NOW + 120_000))
        assertFalse(early.stopped)
        assertFalse(early.newAnchor)
        val later = detector.update(a, fix(lat = 38.7105, at = NOW + 180_000))
        assertTrue(later.stopped)
        assertEquals(a, later.state)
    }

    @Test fun movingAwayResetsAnchor() {
        val a = detector.update(null, fix()).state
        // ~330 m away.
        val r = detector.update(a, fix(lat = 38.7132, at = NOW + 600_000))
        assertFalse(r.stopped)
        assertTrue(r.newAnchor)
        assertEquals(38.7132, r.state.latitude, 0.0)
    }

    @Test fun speedMeansMovingEvenInsideRadius() {
        val a = detector.update(null, fix()).state
        val r = detector.update(a, fix(at = NOW + 600_000, speed = 5.0))
        assertFalse(r.stopped)
        assertTrue(r.newAnchor)
    }

    @Test fun poorAccuracyWidensTheRadiusUpToACap() {
        val a = detector.update(null, fix()).state
        // ~150 m away with 180 m accuracy: still "here".
        assertTrue(detector.update(a, fix(lat = 38.71155, accuracy = 180.0, at = NOW + 200_000)).stopped)
        // ~330 m away with 900 m accuracy: the cap (200 m) says moved.
        assertTrue(detector.update(a, fix(lat = 38.7132, accuracy = 900.0, at = NOW + 200_000)).newAnchor)
    }

    @Test fun haversine() {
        val d = StationaryDetector.distanceMeters(38.7102, -9.1404, 38.7132, -9.1404)
        assertEquals(333.6, d, 1.0)
    }

    // ---------- mocked flag ----------

    @Test fun mockedUsesIsMockOnApi31Plus() {
        assertTrue(MockFlag.isMocked(31, isMock = { true }, isFromMockProvider = { error("not on 31") }))
        assertFalse(MockFlag.isMocked(34, isMock = { false }, isFromMockProvider = { true }))
    }

    @Test fun mockedUsesIsFromMockProviderBefore31() {
        assertTrue(MockFlag.isMocked(30, isMock = { error("not before 31") }, isFromMockProvider = { true }))
        assertFalse(MockFlag.isMocked(23, isMock = { true }, isFromMockProvider = { false }))
    }
}
