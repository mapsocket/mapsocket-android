package com.mapsocket

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Location and notification permission helpers.
 *
 * Android wants location permissions in steps: first foreground (fine/coarse, plus notifications on Android 13+), and
 * only once that is granted, background ("Allow all the time"), which on Android 11+ the user grants in Settings.
 * [request] asks for whichever step is next; call it again after the user answers.
 */
public object MapSocketPermissions {
    public const val REQUEST_CODE: Int = 0x4D53

    private const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
    private const val BACKGROUND_LOCATION = "android.permission.ACCESS_BACKGROUND_LOCATION"

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** Fine or coarse location is granted. */
    @JvmStatic
    public fun hasLocationPermission(context: Context): Boolean =
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)

    /** Precise (fine) location is granted. */
    @JvmStatic
    public fun hasPreciseLocationPermission(context: Context): Boolean =
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION)

    /** Location is available in the background. Always true before Android 10, where foreground access covers it. */
    @JvmStatic
    public fun hasBackgroundLocationPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 29) granted(context, BACKGROUND_LOCATION) else hasLocationPermission(context)

    /** Notifications may be shown. Always true before Android 13. */
    @JvmStatic
    public fun hasNotificationPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 33) granted(context, POST_NOTIFICATIONS) else true

    /** The permissions the next [request] would ask for; empty when everything needed is granted. */
    @JvmStatic
    public fun permissionsToRequest(context: Context, background: Boolean): Array<String> {
        if (!hasLocationPermission(context)) {
            val list = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= 33 && !hasNotificationPermission(context)) list += POST_NOTIFICATIONS
            return list.toTypedArray()
        }
        if (background && Build.VERSION.SDK_INT >= 29 && !hasBackgroundLocationPermission(context)) {
            return arrayOf(BACKGROUND_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33 && !hasNotificationPermission(context)) return arrayOf(POST_NOTIFICATIONS)
        return emptyArray()
    }

    /**
     * Asks for the next step of permissions. Returns false when nothing needed asking. The answer arrives in your
     * activity's `onRequestPermissionsResult` with [requestCode].
     */
    @JvmStatic
    @JvmOverloads
    public fun request(activity: Activity, background: Boolean, requestCode: Int = REQUEST_CODE): Boolean {
        val needed = permissionsToRequest(activity, background)
        if (needed.isEmpty()) return false
        ActivityCompat.requestPermissions(activity, needed, requestCode)
        return true
    }
}
