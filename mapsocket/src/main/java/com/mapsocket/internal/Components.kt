package com.mapsocket.internal

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationResult
import com.mapsocket.LogLevel
import com.mapsocket.MapSocket
import com.mapsocket.TrackingOptions
import kotlinx.coroutines.launch

internal object Logger {
    @Volatile
    var level: LogLevel = LogLevel.WARNING
    private const val TAG = "MapSocket"

    fun e(msg: String, t: Throwable? = null) {
        if (level >= LogLevel.ERROR) Log.e(TAG, msg, t)
    }

    fun w(msg: String) {
        if (level >= LogLevel.WARNING) Log.w(TAG, msg)
    }

    fun i(msg: String) {
        if (level >= LogLevel.INFO) Log.i(TAG, msg)
    }

    fun d(msg: String) {
        if (level >= LogLevel.DEBUG) Log.d(TAG, msg)
    }
}

/** Receives fused-location updates through a PendingIntent, so they arrive even when the app process was dead. */
internal class LocationUpdatesReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val location = LocationResult.extractResult(intent)?.lastLocation ?: return
        val pending = goAsync()
        MapSocket.scope.launch {
            try {
                MapSocket.handleBackgroundLocation(context.applicationContext, location)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION = "com.mapsocket.action.LOCATION_UPDATE"
    }
}

/** Resumes tracking after a reboot or an app update, when tracking was on. */
internal class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, ACTION_QUICKBOOT -> {
                MapSocket.resumeTrackingIfEnabled(context.applicationContext)
            }
        }
    }

    companion object {
        const val ACTION_QUICKBOOT = "android.intent.action.QUICKBOOT_POWERON"
    }
}

/** The `continuous` preset: keeps the process alive with an ongoing notification and takes fixes every ~30 s. */
internal class MapSocketForegroundService : Service() {
    private var callback: LocationCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val options = MapSocket.savedTrackingOptions(this) ?: TrackingOptions.CONTINUOUS
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification(options),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0,
            )
        } catch (e: RuntimeException) {
            // Android 12+ refuses some starts from the background (or without location permission). Fall back to
            // PendingIntent updates at the same rate so tracking keeps going, less reliably.
            Logger.w("Couldn't start the foreground service (${e.javaClass.simpleName}); using background updates.")
            MapSocket.fallBackToBackgroundUpdates(this, options)
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        startUpdates(options)
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startUpdates(options: TrackingOptions) {
        callback?.let { AndroidLocation.client(this).removeLocationUpdates(it) }
        val cb = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                MapSocket.scope.launch { MapSocket.handleBackgroundLocation(applicationContext, location) }
            }
        }
        callback = cb
        try {
            AndroidLocation.requestCallbackUpdates(this, options, cb)
        } catch (e: SecurityException) {
            Logger.e("Location permission missing; stopping the foreground service.", e)
            stopSelf()
        }
    }

    override fun onDestroy() {
        callback?.let { AndroidLocation.client(this).removeLocationUpdates(it) }
        callback = null
        running = false
        super.onDestroy()
    }

    private fun notification(options: TrackingOptions): Notification {
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName("Location tracking")
            .build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val content = launch?.let {
            android.app.PendingIntent.getActivity(
                this, 0, it,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val icon = if (options.notificationIcon != 0) options.notificationIcon else applicationInfo.icon
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(options.notificationTitle ?: appLabel())
            .setContentText(options.notificationText ?: "Sharing location")
            .setSmallIcon(if (icon != 0) icon else android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(content)
            .build()
    }

    private fun appLabel(): String = applicationInfo.loadLabel(packageManager).toString()

    companion object {
        const val CHANNEL_ID = "mapsocket_tracking"
        const val NOTIFICATION_ID = 0x4D53 // "MS"

        /** The service is in the foreground in this process (so resuming tracking needn't start it again). */
        @Volatile
        var running: Boolean = false
    }
}
