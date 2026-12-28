package wtf.openstrap.openstrap_edge.watch

import android.content.Context

/** Contract fulfilled by SamsungSensorTrackerImpl (real Sensor SDK vs stub). */
interface SamsungSensorTracker {
    val sdkBundled: Boolean
    fun start(
        context: Context,
        onSample: (WatchSample) -> Unit,
        onStatus: (String) -> Unit,
    )
    fun stop()
}
