package wtf.openstrap.openstrap_edge.watch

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
import android.util.Log
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground `health` service on the Galaxy Watch that captures continuous
 * HR + IBI (and optional skin temperature) via [SamsungSensorTrackerImpl],
 * buffers sealed batches in [WatchBatchStore], and forwards them to the paired
 * phone over `/openstrap/wear_batch`.
 *
 * Commit-before-ACK: sending a batch does NOT delete it from [WatchBatchStore].
 * Deletion happens solely in [WearAckReceiverService] when the phone replies
 * with `/openstrap/wear_ack` after committing the batch to its own SQLite DB.
 */
class WearSensorService : Service() {
    companion object {
        private const val TAG = "OpenStrapWatchSvc"
        private const val CHANNEL_ID = "openstrap_watch_tracking"
        private const val NOTIFICATION_ID = 4101
        private const val FLUSH_INTERVAL_MS = 60_000L
        private const val MAX_SAMPLES_PER_BATCH = 60
        private const val MAX_SEND_PER_TICK = 10
        const val PATH_WEAR_BATCH = "/openstrap/wear_batch"
        const val PREFS_NAME = "openstrap_watch_runtime"
        const val KEY_LAST_STATUS = "last_status"
        const val KEY_LAST_ACKED_SEQ = "last_acked_seq"
        const val KEY_TRACKING_ACTIVE = "tracking_active"
        const val ACTION_START = "wtf.openstrap.openstrap_edge.watch.START"
        const val ACTION_STOP = "wtf.openstrap.openstrap_edge.watch.STOP"
        const val ACTION_FLUSH_NOW = "wtf.openstrap.openstrap_edge.watch.FLUSH_NOW"

        private val runningFlag = AtomicBoolean(false)

        fun isRunning(): Boolean = runningFlag.get()

        fun start(context: Context) {
            val intent = Intent(context, WearSensorService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WearSensorService::class.java))
        }

        fun flushNow(context: Context) {
            if (!runningFlag.get()) return
            context.startService(
                Intent(context, WearSensorService::class.java).apply {
                    action = ACTION_FLUSH_NOW
                },
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tracker: SamsungSensorTracker = SamsungSensorTrackerImpl()
    private lateinit var store: WatchBatchStore

    private val bufferLock = Any()
    private val sampleBuffer = ArrayList<WatchSample>(MAX_SAMPLES_PER_BATCH)
    private var flushJob: Job? = null
    private var sending = AtomicBoolean(false)

    @Volatile
    private var currentStatus: String = "Starting…"

    override fun onCreate() {
        super.onCreate()
        store = WatchBatchStore(this)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTrackingAndSelf()
                return START_NOT_STICKY
            }
            ACTION_FLUSH_NOW -> {
                scope.launch {
                    flushBufferToStore()
                    sendPendingBatches()
                }
                return START_STICKY
            }
        }

        promoteToForeground("Listening for Galaxy Watch sensors…")
        if (runningFlag.compareAndSet(false, true)) {
            setTrackingActive(true)
            updateStatus("Starting sensor tracker…")
            tracker.start(
                context = this,
                onSample = { sample ->
                    synchronized(bufferLock) {
                        sampleBuffer.add(sample)
                    }
                },
                onStatus = { status ->
                    updateStatus(status)
                },
            )
            flushJob = scope.launch {
                while (isActive && runningFlag.get()) {
                    delay(FLUSH_INTERVAL_MS)
                    flushBufferToStore()
                    sendPendingBatches()
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        runningFlag.set(false)
        setTrackingActive(false)
        flushJob?.cancel()
        flushJob = null
        try {
            tracker.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping tracker", e)
        }
        try {
            flushBufferToStore()
        } catch (e: Exception) {
            Log.w(TAG, "Error flushing buffer on destroy", e)
        }
        updateStatus("Stopped")
        scope.cancel()
        super.onDestroy()
    }

    private fun stopTrackingAndSelf() {
        runningFlag.set(false)
        setTrackingActive(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun promoteToForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Edge Watch tracking",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Continuous HR and inter-beat interval capture for OpenStrap Edge"
            }
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val launchIntent = Intent(this, WatchMainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Edge Watch")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateStatus(status: String) {
        currentStatus = status
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_STATUS, status)
            .apply()
        val mgr = getSystemService(NotificationManager::class.java)
        mgr?.notify(NOTIFICATION_ID, buildNotification(status))
    }

    private fun setTrackingActive(active: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_TRACKING_ACTIVE, active)
            .apply()
    }

    private fun flushBufferToStore() {
        val snapshot: List<WatchSample>
        synchronized(bufferLock) {
            if (sampleBuffer.isEmpty()) return
            snapshot = ArrayList(sampleBuffer)
            sampleBuffer.clear()
        }
        var offset = 0
        while (offset < snapshot.size) {
            val end = minOf(offset + MAX_SAMPLES_PER_BATCH, snapshot.size)
            val chunk = snapshot.subList(offset, end)
            val valid = chunk.filter { it.tsSec > 0L && (it.hr != null || it.rrMs.isNotEmpty() || it.skinTempC != null) }
            if (valid.isNotEmpty()) {
                store.enqueue(valid)
            }
            offset = end
        }
    }

    private suspend fun sendPendingBatches() {
        if (!sending.compareAndSet(false, true)) return
        try {
            val batches = store.pendingBatches(limit = MAX_SEND_PER_TICK)
            if (batches.isEmpty()) return
            val nodes = try {
                Wearable.getNodeClient(this).connectedNodes.await()
            } catch (e: Exception) {
                Log.w(TAG, "Unable to query connected phone nodes", e)
                return
            }
            if (nodes.isEmpty()) return
            val msgClient = Wearable.getMessageClient(this)
            for (batch in batches) {
                val payload = batch.payloadJson.toByteArray(Charsets.UTF_8)
                for (node in nodes) {
                    try {
                        msgClient.sendMessage(node.id, PATH_WEAR_BATCH, payload).await()
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed sending batch seq=${batch.seqId} to ${node.id}", e)
                    }
                }
            }
        } finally {
            sending.set(false)
        }
    }
}
