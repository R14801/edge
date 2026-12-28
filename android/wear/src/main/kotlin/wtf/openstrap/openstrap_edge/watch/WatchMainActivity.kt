package wtf.openstrap.openstrap_edge.watch

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Minimal Wear OS companion activity: requests sensor/notification permissions,
 * toggles [WearSensorService], and reports honest SDK + queue status.
 */
class WatchMainActivity : Activity() {
    companion object {
        private const val REQ_PERMISSIONS = 2001
        private const val REFRESH_MS = 2_000L
    }

    private lateinit var store: WatchBatchStore
    private lateinit var statusView: TextView
    private lateinit var queueView: TextView
    private lateinit var toggleButton: Button
    private lateinit var flushButton: Button

    private val handler = Handler(Looper.getMainLooper())
    private val refreshTick = object : Runnable {
        override fun run() {
            renderState()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = WatchBatchStore(this)

        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 32, 24, 36)
        }

        val title = TextView(this).apply {
            text = "Edge Watch"
            textSize = 16f
            gravity = Gravity.CENTER
        }
        statusView = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 8)
        }
        queueView = TextView(this).apply {
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 12)
        }
        toggleButton = Button(this).apply {
            setOnClickListener {
                if (WearSensorService.isRunning()) {
                    WearSensorService.stop(this@WatchMainActivity)
                } else {
                    if (hasRequiredPermissions()) {
                        WearSensorService.start(this@WatchMainActivity)
                    } else {
                        requestRequiredPermissions()
                    }
                }
                handler.postDelayed({ renderState() }, 250L)
            }
        }
        flushButton = Button(this).apply {
            text = "Send now"
            setOnClickListener {
                WearSensorService.flushNow(this@WatchMainActivity)
                handler.postDelayed({ renderState() }, 300L)
            }
        }

        col.addView(title)
        col.addView(statusView)
        col.addView(queueView)
        col.addView(toggleButton)
        col.addView(flushButton)
        scroll.addView(col)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        renderState()
        handler.postDelayed(refreshTick, REFRESH_MS)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshTick)
        super.onPause()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS && hasRequiredPermissions()) {
            WearSensorService.start(this)
        }
        renderState()
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.BODY_SENSORS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.BODY_SENSORS_BACKGROUND)
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun hasRequiredPermissions(): Boolean =
        checkSelfPermission(Manifest.permission.BODY_SENSORS) == PackageManager.PERMISSION_GRANTED

    private fun requestRequiredPermissions() {
        requestPermissions(requiredPermissions(), REQ_PERMISSIONS)
    }

    private fun renderState() {
        val prefs = getSharedPreferences(WearSensorService.PREFS_NAME, Context.MODE_PRIVATE)
        val running = WearSensorService.isRunning()
        val lastStatus = prefs.getString(WearSensorService.KEY_LAST_STATUS, null)
            ?: if (BuildConfig.HAS_SAMSUNG_SENSOR_SDK) "Ready" else "Sensor SDK AAR not bundled"
        val lastAck = prefs.getLong(WearSensorService.KEY_LAST_ACKED_SEQ, 0L)
        val pending = try {
            store.pendingCount()
        } catch (_: Exception) {
            0
        }

        statusView.text = "SDK: ${if (BuildConfig.HAS_SAMSUNG_SENSOR_SDK) "v1.4.1" else "stub"}\n$lastStatus"
        queueView.text = "Pending: $pending · ACK: ${if (lastAck > 0L) "#$lastAck" else "—"}"
        toggleButton.text = if (running) "Stop tracking" else "Start tracking"
        flushButton.isEnabled = running
    }
}
