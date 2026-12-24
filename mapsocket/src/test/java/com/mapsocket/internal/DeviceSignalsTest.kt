package com.mapsocket.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceSignalsTest {
    // ---------- speed / course ----------

    @Test fun speedIsKeptWhenTheOsHasOne() {
        assertEquals(0.0, FixSignals.speed(true, 0f)!!, 0.0)
        assertEquals(4.5, FixSignals.speed(true, 4.5f)!!, 0.0)
    }

    @Test fun unknownOrInvalidSpeedIsDropped() {
        assertNull("hasSpeed() false", FixSignals.speed(false, 0f))
        assertNull(FixSignals.speed(true, -1f))
        assertNull(FixSignals.speed(true, Float.NaN))
        assertNull(FixSignals.speed(true, Float.POSITIVE_INFINITY))
    }

    @Test fun courseIsKeptWhenTheOsHasABearing() {
        assertEquals(0.0, FixSignals.course(true, 0f)!!, 0.0)
        assertEquals(271.5, FixSignals.course(true, 271.5f)!!, 0.0)
        assertEquals(360.0, FixSignals.course(true, 360f)!!, 0.0)
    }

    @Test fun unknownOrInvalidCourseIsDropped() {
        assertNull("hasBearing() false: getBearing() returns 0.0, which must not be sent", FixSignals.course(false, 0f))
        assertNull(FixSignals.course(true, -1f))
        assertNull(FixSignals.course(true, 360.5f))
        assertNull(FixSignals.course(true, Float.NaN))
    }

    // ---------- emulator ----------

    private fun emu(
        fingerprint: String? = "google/husky/husky:15/AP4A.250105.002/12701944:user/release-keys",
        model: String? = "Pixel 8 Pro",
        manufacturer: String? = "Google",
        brand: String? = "google",
        device: String? = "husky",
        product: String? = "husky",
        hardware: String? = "husky",
    ) = EmulatorCheck.isEmulator(fingerprint, model, manufacturer, brand, device, product, hardware)

    @Test fun aRealPhoneIsNotAnEmulator() {
        assertFalse(emu())
        assertFalse(
            emu(
                fingerprint = "samsung/dm3qxxx/dm3q:14/UP1A.231005.007/S918BXXU3BWK5:user/release-keys",
                model = "SM-S918B", manufacturer = "samsung", brand = "samsung", device = "dm3q", product = "dm3qxxx",
                hardware = "qcom",
            ),
        )
    }

    @Test fun missingBuildFieldsAreNotAnEmulator() = assertFalse(emu(null, null, null, null, null, null, null))

    @Test fun androidStudioEmulatorsAreDetected() {
        // Current Google Play system images.
        assertTrue(
            emu(
                fingerprint = "google/sdk_gphone64_arm64/emu64a:15/AE3A.240806.005/12228598:user/release-keys",
                model = "sdk_gphone64_arm64", manufacturer = "Google", brand = "google", device = "emu64a",
                product = "sdk_gphone64_arm64", hardware = "ranchu",
            ),
        )
        // Older images.
        assertTrue(emu(fingerprint = "generic/sdk/generic:4.4/KK/1:eng/test-keys"))
        assertTrue(emu(model = "Android SDK built for x86"))
        assertTrue(emu(hardware = "goldfish"))
        assertTrue(emu(brand = "generic_x86", device = "generic_x86"))
        assertTrue(emu(product = "google_sdk"))
    }

    @Test fun otherEmulatorsAreDetected() {
        assertTrue(emu(manufacturer = "Genymotion"))
        assertTrue(emu(product = "vbox86p"))
        assertTrue(emu(hardware = "vbox86"))
    }

    // ---------- root ----------

    private val releaseKeys = "release-keys"

    @Test fun aStockPhoneIsNotRooted() = assertFalse(RootCheck.isRooted(releaseKeys) { false })

    @Test fun testKeysBuildCounts() = assertTrue(RootCheck.isRooted("test-keys") { false })

    @Test fun anySuBinaryOrRootAppFileCounts() {
        for (path in listOf("/system/xbin/su", "/sbin/su", "/system/app/Superuser.apk", "/data/adb/magisk")) {
            assertTrue(path, RootCheck.isRooted(releaseKeys) { it == path })
        }
    }

    @Test fun aFileCheckThatThrowsIsIgnored() {
        assertFalse(RootCheck.isRooted(releaseKeys) { throw SecurityException("denied") })
        assertFalse(RootCheck.isRooted(null) { false })
    }
}
