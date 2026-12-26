package com.ldp.reader.source

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.ldp.reader.App
import com.ldp.reader.R
import com.ldp.reader.ui.activity.MainActivity
import java.util.concurrent.atomic.AtomicBoolean

internal interface SourceEngineMaintenanceLifecycleListener {
    fun onMaintenanceActive()
    fun onMaintenanceIdle(reason: String)
}

internal const val MAINTENANCE_NOTIFICATION_TITLE = "墨舟"
internal const val MAINTENANCE_NOTIFICATION_TEXT = "正在后台运行"

/**
 * Foreground Service keeping the low-priority V9 wrong-chapter validation loop alive
 * when ColorOS / Android backgrounds the app, using a minimal default ongoing notification
 * and a bounded PARTIAL_WAKE_LOCK.
 */
class SourceEngineMaintenanceService : Service() {
    private val wakeLockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private val inForeground = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel(this)
        val notification = buildNotification(this)
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { error ->
            Log.w(TAG, "Failed to promote SourceEngineMaintenanceService to foreground", error)
            AiBridgeTrace.event(
                "source_catalog_v8_maintenance_fgs_promote_failed",
                "global",
                AiBridgeTrace.fields("reason" to error.javaClass.simpleName)
            )
        }.isSuccess
        if (!promoted) {
            synchronized(stateLock) {
                startInFlight = false
                pendingStopReason = null
            }
            stopSelfAndCleanup("promote-failed")
            return START_NOT_STICKY
        }

        val immediateStopReason: String?
        synchronized(stateLock) {
            inForeground.set(true)
            activeInstance = this
            startInFlight = false
            immediateStopReason = pendingStopReason
            pendingStopReason = null
        }
        if (immediateStopReason != null) {
            stopSelfAndCleanup(immediateStopReason)
            return START_NOT_STICKY
        }
        acquireOrRefreshWakeLock()
        AiBridgeTrace.state(
            "source_catalog_v8_maintenance_fgs_active",
            "global",
            AiBridgeTrace.fields("foreground" to true)
        )
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        AiBridgeTrace.event(
            "source_catalog_v8_maintenance_fgs_timeout",
            "global",
            AiBridgeTrace.fields("startId" to startId)
        )
        BookContentProviderRouter.stopLowPriorityV8Maintenance("fgs-timeout")
        stopSelfAndCleanup("fgs-timeout")
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            if (activeInstance === this) {
                activeInstance = null
            }
            startInFlight = false
        }
        inForeground.set(false)
        releaseWakeLock()
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun keepAliveIfRunning() {
        if (!inForeground.get()) return
        acquireOrRefreshWakeLock()
    }

    private fun stopSelfAndCleanup(reason: String) {
        synchronized(stateLock) {
            if (activeInstance === this) {
                activeInstance = null
            }
            startInFlight = false
            pendingStopReason = null
        }
        val wasForeground = inForeground.getAndSet(false)
        releaseWakeLock()
        stopForegroundCompat()
        if (wasForeground || reason == "promote-failed") {
            AiBridgeTrace.event(
                "source_catalog_v8_maintenance_fgs_stopped",
                "global",
                AiBridgeTrace.fields("reason" to reason)
            )
        }
        stopSelf()
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun acquireOrRefreshWakeLock() {
        synchronized(wakeLockGuard) {
            val existing = wakeLock
            if (existing == null) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                val created = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                created.setReferenceCounted(false)
                wakeLock = created
            }
            runCatching {
                wakeLock?.acquire(MAX_WAKE_LOCK_MS)
            }.onFailure { error ->
                Log.w(TAG, "Failed to acquire maintenance wake lock", error)
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockGuard) {
            val held = wakeLock
            wakeLock = null
            if (held != null && held.isHeld) {
                runCatching { held.release() }
            }
        }
    }

    companion object {
        private const val TAG = "V9MaintenanceService"
        internal const val NOTIFICATION_CHANNEL_ID = "source_engine_v9_maintenance"
        internal const val NOTIFICATION_ID = 4109
        internal const val ACTION_START = "com.ldp.reader.action.V9_MAINTENANCE_START"
        private const val WAKE_LOCK_TAG = "reader:SourceEngineMaintenance"
        private const val MAX_WAKE_LOCK_MS = 4 * 60 * 60 * 1000L

        private val stateLock = Any()

        @Volatile
        private var activeInstance: SourceEngineMaintenanceService? = null

        @Volatile
        private var startInFlight: Boolean = false

        @Volatile
        private var pendingStopReason: String? = null

        internal val lifecycleListener: SourceEngineMaintenanceLifecycleListener =
            object : SourceEngineMaintenanceLifecycleListener {
                override fun onMaintenanceActive() {
                    val context = appContextOrNull() ?: return
                    ensureStarted(context)
                }

                override fun onMaintenanceIdle(reason: String) {
                    val context = appContextOrNull() ?: return
                    stop(context, reason)
                }
            }

        private fun appContextOrNull(): Context? {
            return try {
                App.getContext()
            } catch (_: NullPointerException) {
                null
            }
        }

        internal fun ensureStarted(context: Context) {
            synchronized(stateLock) {
                pendingStopReason = null
                val current = activeInstance
                if (current != null && current.inForeground.get()) {
                    current.keepAliveIfRunning()
                    return
                }
                if (startInFlight) {
                    return
                }
                startInFlight = true
            }
            val intent = Intent(context, SourceEngineMaintenanceService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { error ->
                synchronized(stateLock) {
                    startInFlight = false
                    pendingStopReason = null
                }
                Log.w(TAG, "Unable to start foreground maintenance service", error)
                AiBridgeTrace.event(
                    "source_catalog_v8_maintenance_fgs_start_blocked",
                    "global",
                    AiBridgeTrace.fields("reason" to error.javaClass.simpleName)
                )
            }
        }

        internal fun stop(context: Context, reason: String) {
            val current: SourceEngineMaintenanceService?
            synchronized(stateLock) {
                current = activeInstance
                if (current == null && startInFlight) {
                    // Android 12-16 contract: never call stopService while startForegroundService is in flight!
                    pendingStopReason = reason
                    return
                }
            }
            if (current != null) {
                current.stopSelfAndCleanup(reason)
                return
            }
            runCatching {
                context.stopService(Intent(context, SourceEngineMaintenanceService::class.java))
            }
            runCatching {
                NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
            }
        }

        private fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "后台运行",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持应用在后台运行"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }

        private fun buildNotification(context: Context): Notification {
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPendingIntent = PendingIntent.getActivity(
                context,
                0,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_ink_book)
                .setContentTitle(MAINTENANCE_NOTIFICATION_TITLE)
                .setContentText(MAINTENANCE_NOTIFICATION_TEXT)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setContentIntent(openPendingIntent)
                .build()
        }
    }
}
