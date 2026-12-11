package com.mapsocket

import org.json.JSONObject

/** How precise background fixes should be. Higher accuracy costs more battery. */
public enum class DesiredAccuracy(public val value: String) {
    /** GPS when available (`PRIORITY_HIGH_ACCURACY`). */
    HIGH("high"),

    /** Wi-Fi and cell, about 100 m (`PRIORITY_BALANCED_POWER_ACCURACY`). */
    MEDIUM("medium"),

    /** City-block to city level (`PRIORITY_LOW_POWER`). */
    LOW("low");

    public companion object {
        @JvmStatic
        public fun fromValue(value: String?): DesiredAccuracy = entries.firstOrNull { it.value == value } ?: MEDIUM
    }
}

/**
 * How background tracking runs. Start from a preset ([EFFICIENT], [RESPONSIVE], [CONTINUOUS]) and `copy()` it to
 * change a field, or build a custom one.
 *
 * @property desiredIntervalSeconds how often the SDK asks for a fix.
 * @property distanceFilterMeters minimum movement between fixes; 0 for none.
 * @property desiredAccuracy see [DesiredAccuracy].
 * @property stopWhenStationary once a `stopped=true` location has been sent, send nothing more until the device moves.
 * @property foregroundService run a foreground service with an ongoing notification, so Android keeps delivering fixes
 *   at the full rate. Needs the `FOREGROUND_SERVICE_LOCATION` permission (declared by the SDK) and, on Android 13+,
 *   `POST_NOTIFICATIONS` for the notification to show.
 * @property notificationTitle / [notificationText] / [notificationIcon] customise that notification
 *   ([notificationIcon] is a drawable resource id; 0 uses the app icon).
 * @property preset the preset name this was built from (`efficient`, `responsive`, `continuous`), or `custom`.
 */
public data class TrackingOptions @JvmOverloads constructor(
    val desiredIntervalSeconds: Long,
    val distanceFilterMeters: Float = 0f,
    val desiredAccuracy: DesiredAccuracy = DesiredAccuracy.MEDIUM,
    val stopWhenStationary: Boolean = false,
    val foregroundService: Boolean = false,
    val notificationTitle: String? = null,
    val notificationText: String? = null,
    val notificationIcon: Int = 0,
    val preset: String = CUSTOM,
) {
    init {
        require(desiredIntervalSeconds > 0) { "desiredIntervalSeconds must be positive" }
        require(distanceFilterMeters >= 0f) { "distanceFilterMeters can't be negative" }
    }

    internal fun toJson(): JSONObject = JSONObject()
        .put("desiredIntervalSeconds", desiredIntervalSeconds)
        .put("distanceFilterMeters", distanceFilterMeters.toDouble())
        .put("desiredAccuracy", desiredAccuracy.value)
        .put("stopWhenStationary", stopWhenStationary)
        .put("foregroundService", foregroundService)
        .put("notificationTitle", notificationTitle ?: JSONObject.NULL)
        .put("notificationText", notificationText ?: JSONObject.NULL)
        .put("notificationIcon", notificationIcon)
        .put("preset", preset)

    public companion object {
        public const val EFFICIENT_NAME: String = "efficient"
        public const val RESPONSIVE_NAME: String = "responsive"
        public const val CONTINUOUS_NAME: String = "continuous"
        public const val CUSTOM: String = "custom"

        /** About every 15 minutes at Wi-Fi/cell accuracy. Lowest battery use. */
        @JvmField
        public val EFFICIENT: TrackingOptions = TrackingOptions(
            desiredIntervalSeconds = 900,
            distanceFilterMeters = 0f,
            desiredAccuracy = DesiredAccuracy.MEDIUM,
            preset = EFFICIENT_NAME,
        )

        /** About every 2.5 minutes while moving; sends one `stopped` location and then goes quiet while stationary. */
        @JvmField
        public val RESPONSIVE: TrackingOptions = TrackingOptions(
            desiredIntervalSeconds = 150,
            distanceFilterMeters = 0f,
            desiredAccuracy = DesiredAccuracy.HIGH,
            stopWhenStationary = true,
            preset = RESPONSIVE_NAME,
        )

        /** About every 30 seconds at GPS accuracy, in a foreground service. For live trips and deliveries. */
        @JvmField
        public val CONTINUOUS: TrackingOptions = TrackingOptions(
            desiredIntervalSeconds = 30,
            distanceFilterMeters = 0f,
            desiredAccuracy = DesiredAccuracy.HIGH,
            foregroundService = true,
            preset = CONTINUOUS_NAME,
        )

        /** The preset with this name (`efficient`, `responsive`, `continuous`), or null. */
        @JvmStatic
        public fun fromPreset(name: String): TrackingOptions? = when (name.lowercase()) {
            EFFICIENT_NAME -> EFFICIENT
            RESPONSIVE_NAME -> RESPONSIVE
            CONTINUOUS_NAME -> CONTINUOUS
            else -> null
        }

        internal fun fromJson(json: String?): TrackingOptions? {
            if (json.isNullOrBlank()) return null
            return try {
                val o = JSONObject(json)
                TrackingOptions(
                    desiredIntervalSeconds = o.optLong("desiredIntervalSeconds", RESPONSIVE.desiredIntervalSeconds),
                    distanceFilterMeters = o.optDouble("distanceFilterMeters", 0.0).toFloat(),
                    desiredAccuracy = DesiredAccuracy.fromValue(o.optString("desiredAccuracy")),
                    stopWhenStationary = o.optBoolean("stopWhenStationary", false),
                    foregroundService = o.optBoolean("foregroundService", false),
                    notificationTitle = if (o.isNull("notificationTitle")) null else o.optString("notificationTitle"),
                    notificationText = if (o.isNull("notificationText")) null else o.optString("notificationText"),
                    notificationIcon = o.optInt("notificationIcon", 0),
                    preset = o.optString("preset", CUSTOM),
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
