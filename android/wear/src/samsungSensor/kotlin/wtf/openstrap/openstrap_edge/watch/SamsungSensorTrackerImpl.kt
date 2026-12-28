package wtf.openstrap.openstrap_edge.watch

import android.content.Context
import android.util.Log
import com.samsung.android.service.health.tracking.ConnectionListener
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.HealthTrackerException
import com.samsung.android.service.health.tracking.HealthTrackingService
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.ValueKey

/**
 * Real Samsung Health Sensor SDK v1.4.1 tracker.
 *
 * Bytecode-verified against `samsung-health-sensor-api-1.4.1.aar` via `javap`:
 *  - `HealthTrackerType.HEART_RATE_CONTINUOUS` (`HEART_RATE`, `HEART_RATE_STATUS`, `IBI_LIST`, `IBI_STATUS_LIST`)
 *  - `HealthTrackerType.SKIN_TEMPERATURE_CONTINUOUS` (`OBJECT_TEMPERATURE`, `STATUS`), attached only if supported
 */
class SamsungSensorTrackerImpl : SamsungSensorTracker {
    companion object {
        private const val TAG = "OpenStrapWatchSensor"
    }

    override val sdkBundled: Boolean = true

    private var service: HealthTrackingService? = null
    private var hrTracker: HealthTracker? = null
    private var tempTracker: HealthTracker? = null
    private var running = false

    override fun start(
        context: Context,
        onSample: (WatchSample) -> Unit,
        onStatus: (String) -> Unit,
    ) {
        if (running) return
        running = true
        onStatus("Connecting to Health Sensor Service…")
        val listener = object : ConnectionListener {
            override fun onConnectionSuccess() {
                if (!running) return
                val svc = service ?: return
                val supported = try {
                    svc.trackingCapability.supportHealthTrackerTypes
                } catch (_: Exception) {
                    emptyList()
                }
                if (HealthTrackerType.HEART_RATE_CONTINUOUS !in supported) {
                    onStatus("Continuous HR/IBI tracker not supported on this watch")
                    return
                }
                try {
                    hrTracker = svc.getHealthTracker(HealthTrackerType.HEART_RATE_CONTINUOUS).apply {
                        setEventListener(object : HealthTracker.TrackerEventListener {
                            override fun onDataReceived(dataPoints: List<DataPoint>) {
                                for (dp in dataPoints) {
                                    val tsSec = dp.timestamp / 1000L
                                    val hr = WatchSampleFilter.filterHeartRate(
                                        dp.getValue(ValueKey.HeartRateSet.HEART_RATE),
                                        dp.getValue(ValueKey.HeartRateSet.HEART_RATE_STATUS),
                                    )
                                    val rr = WatchSampleFilter.filterIbiList(
                                        dp.getValue(ValueKey.HeartRateSet.IBI_LIST),
                                        dp.getValue(ValueKey.HeartRateSet.IBI_STATUS_LIST),
                                    )
                                    if (hr != null || rr.isNotEmpty()) {
                                        onSample(WatchSample(tsSec = tsSec, hr = hr, rrMs = rr))
                                    }
                                }
                            }

                            override fun onFlushCompleted() = Unit

                            override fun onError(error: HealthTracker.TrackerError) {
                                val msg = when (error) {
                                    HealthTracker.TrackerError.PERMISSION_ERROR ->
                                        "Sensor permission denied"
                                    HealthTracker.TrackerError.SDK_POLICY_ERROR ->
                                        "SDK policy error (partner approval / dev mode required)"
                                }
                                Log.w(TAG, "HR tracker error: $error")
                                onStatus(msg)
                            }
                        })
                    }
                    if (HealthTrackerType.SKIN_TEMPERATURE_CONTINUOUS in supported) {
                        tempTracker = svc.getHealthTracker(HealthTrackerType.SKIN_TEMPERATURE_CONTINUOUS).apply {
                            setEventListener(object : HealthTracker.TrackerEventListener {
                                override fun onDataReceived(dataPoints: List<DataPoint>) {
                                    for (dp in dataPoints) {
                                        val tsSec = dp.timestamp / 1000L
                                        val tempC = WatchSampleFilter.filterSkinTemp(
                                            dp.getValue(ValueKey.SkinTemperatureSet.OBJECT_TEMPERATURE),
                                            dp.getValue(ValueKey.SkinTemperatureSet.STATUS),
                                        )
                                        if (tempC != null) {
                                            onSample(WatchSample(tsSec = tsSec, skinTempC = tempC))
                                        }
                                    }
                                }

                                override fun onFlushCompleted() = Unit

                                override fun onError(error: HealthTracker.TrackerError) {
                                    Log.w(TAG, "Skin temp tracker error: $error")
                                }
                            })
                        }
                    }
                    onStatus("Tracking HR + IBI (continuous)")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start trackers", e)
                    onStatus("Failed to start trackers: ${e.message}")
                }
            }

            override fun onConnectionEnded() {
                onStatus("Health Sensor Service disconnected")
            }

            override fun onConnectionFailed(exception: HealthTrackerException) {
                val msg = when (exception.errorCode) {
                    HealthTrackerException.PACKAGE_NOT_INSTALLED ->
                        "Health Sensor Service not installed"
                    HealthTrackerException.OLD_PLATFORM_VERSION ->
                        "Health Sensor Service needs update"
                    else -> "Sensor service failed (${exception.errorCode})"
                }
                Log.w(TAG, msg, exception)
                onStatus(msg)
            }
        }
        service = HealthTrackingService(listener, context.applicationContext).also {
            it.connectService()
        }
    }

    override fun stop() {
        running = false
        try {
            hrTracker?.unsetEventListener()
        } catch (_: Exception) {
        }
        try {
            tempTracker?.unsetEventListener()
        } catch (_: Exception) {
        }
        hrTracker = null
        tempTracker = null
        try {
            service?.disconnectService()
        } catch (_: Exception) {
        }
        service = null
    }
}
