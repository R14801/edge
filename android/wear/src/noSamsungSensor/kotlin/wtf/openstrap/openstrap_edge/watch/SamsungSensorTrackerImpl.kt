package wtf.openstrap.openstrap_edge.watch

import android.content.Context

/** Stub when `android/wear/libs/samsung-health-sensor-api*.aar` is not present. */
class SamsungSensorTrackerImpl : SamsungSensorTracker {
    override val sdkBundled: Boolean = false

    override fun start(
        context: Context,
        onSample: (WatchSample) -> Unit,
        onStatus: (String) -> Unit,
    ) {
        onStatus("Samsung Health Sensor SDK AAR not bundled")
    }

    override fun stop() = Unit
}
