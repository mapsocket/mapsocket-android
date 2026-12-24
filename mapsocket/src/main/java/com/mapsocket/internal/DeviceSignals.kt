package com.mapsocket.internal

import android.os.Build
import java.io.File

/**
 * Maps the OS's speed and bearing to optional values. Android says "unknown" with `hasSpeed()` / `hasBearing()`
 * returning false; anything negative, out of range or not finite is treated the same way and left out of the track
 * call.
 */
internal object FixSignals {
    /** Meters per second, or null when unknown. */
    fun speed(hasSpeed: Boolean, speed: Float): Double? =
        if (hasSpeed && speed.isFinite() && speed >= 0f) speed.toDouble() else null

    /** Degrees from true north (0–360), or null when unknown. */
    fun course(hasBearing: Boolean, bearing: Float): Double? =
        if (hasBearing && bearing.isFinite() && bearing >= 0f && bearing <= 360f) bearing.toDouble() else null
}

/**
 * Emulator heuristics on the `Build` fields. Pure so it can be tested on the JVM; [fromBuild] reads this device.
 * These only add to MapSocket's server-side fraud score; the SDK never blocks or changes behaviour because of them.
 */
internal object EmulatorCheck {
    private val emulatorHardware = setOf("goldfish", "ranchu", "vbox86", "ttvm_x86", "nox")
    private val emulatorProducts = setOf("sdk", "google_sdk", "sdk_x86", "sdk_x86_64", "sdk_google", "vbox86p", "emulator", "simulator")

    fun isEmulator(
        fingerprint: String?,
        model: String?,
        manufacturer: String?,
        brand: String?,
        device: String?,
        product: String?,
        hardware: String?,
    ): Boolean {
        val fp = fingerprint.orEmpty().lowercase()
        val mdl = model.orEmpty().lowercase()
        val prod = product.orEmpty().lowercase()
        val hw = hardware.orEmpty().lowercase()
        return fp.startsWith("generic") ||
            fp.contains("emulator") ||
            fp.contains("/sdk_gphone") ||
            mdl.contains("google_sdk") ||
            mdl.contains("emulator") ||
            mdl.contains("android sdk built for") ||
            mdl.startsWith("sdk_gphone") ||
            manufacturer.orEmpty().lowercase().contains("genymotion") ||
            (brand.orEmpty().lowercase().startsWith("generic") && device.orEmpty().lowercase().startsWith("generic")) ||
            prod in emulatorProducts ||
            prod.startsWith("sdk_gphone") ||
            hw in emulatorHardware
    }

    fun fromBuild(): Boolean = isEmulator(
        fingerprint = Build.FINGERPRINT,
        model = Build.MODEL,
        manufacturer = Build.MANUFACTURER,
        brand = Build.BRAND,
        device = Build.DEVICE,
        product = Build.PRODUCT,
        hardware = Build.HARDWARE,
    )
}

/**
 * Best-effort root check: a `test-keys` build, an `su` binary in the usual places, or files left by common root
 * managers (Superuser, SuperSU, Magisk). Only file-existence checks: no package queries, no new permissions, nothing
 * is executed. A weak signal (root can hide all of these). Pure with [exists] injected; [fromDevice] checks this device.
 */
internal object RootCheck {
    val paths: List<String> = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/system/su",
        "/system/bin/.ext/.su",
        "/system/usr/we-need-root/su-backup",
        "/system/bin/failsafe/su",
        "/system/sd/xbin/su",
        "/data/local/su",
        "/data/local/bin/su",
        "/data/local/xbin/su",
        "/cache/su",
        "/system/xbin/daemonsu",
        "/system/app/Superuser.apk",
        "/system/app/SuperSU.apk",
        "/system/app/SuperSU",
        "/system/app/Superuser",
        "/data/adb/magisk",
        "/sbin/.magisk",
    )

    fun isRooted(buildTags: String?, exists: (String) -> Boolean): Boolean =
        buildTags.orEmpty().contains("test-keys") ||
            paths.any { runCatching { exists(it) }.getOrDefault(false) }

    fun fromDevice(): Boolean = isRooted(Build.TAGS) { File(it).exists() }
}
