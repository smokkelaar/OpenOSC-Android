package org.openosc.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Keeps a long measurement alive with the screen off or the app in the background: a
 * foreground service with a notification that shows its progress, and a partial wake lock so
 * the USB or Wi-Fi link keeps being read. It runs only while [status] is set, which the view
 * model does for a battery test, a meter log or a sweep, and stops itself when it is cleared.
 */
class MeasurementService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channel(this)
        val n = notification(status.value ?: "Measuring")
        try {
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(ID, n)
            }
        } catch (_: Exception) {
            // Not allowed now (started from the background): the measurement goes on without it.
            stopSelf()
            return START_NOT_STICKY
        }
        if (wake == null) {
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenOSC:measurement")
                .apply { acquire(MAX_WAKE_MS) }
        }
        if (watcher == null) {
            val nm = getSystemService(NotificationManager::class.java)
            watcher = scope.launch {
                status.collect { s ->
                    if (s == null) stopSelf() else nm.notify(ID, notification(s))
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running.value = false
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_scope)
            .setContentTitle("OpenOSC is measuring")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val ID = 7031
        private const val CHANNEL = "measurement"
        private const val MAX_WAKE_MS = 24L * 3600 * 1000

        /** What the running measurement is doing, or null when nothing needs the service. */
        val status = MutableStateFlow<String?>(null)
        private val running = MutableStateFlow(false)

        private fun channel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Long measurements", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Battery tests, meter logs and sweeps that keep running with the screen off"
                    },
                )
            }
        }

        /** Sets the status and starts the service if it is not running; null stops it. */
        fun update(context: Context, text: String?) {
            status.value = text
            if (text == null || running.value) return
            try {
                context.startForegroundService(Intent(context, MeasurementService::class.java))
                running.value = true
            } catch (_: Exception) {
                // Background start not allowed: try again on the next update.
            }
        }
    }
}
