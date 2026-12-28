package wtf.openstrap.openstrap_edge.watch

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import org.json.JSONObject

/**
 * Receives `/openstrap/wear_ack` from the phone ONLY after the phone has
 * durably committed the batch into its own SQLite database.
 */
class WearAckReceiverService : WearableListenerService() {
    companion object {
        private const val TAG = "OpenStrapWatchAck"
        const val PATH_WEAR_ACK = "/openstrap/wear_ack"
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path != PATH_WEAR_ACK) {
            super.onMessageReceived(messageEvent)
            return
        }
        val raw = String(messageEvent.data, Charsets.UTF_8)
        val ackSeq = try {
            JSONObject(raw).optLong("ackSeq", -1L)
        } catch (e: Exception) {
            Log.w(TAG, "Malformed wear_ack payload", e)
            return
        }
        if (ackSeq <= 0L) return

        val deleted = WatchBatchStore(this).deleteAckedUpTo(ackSeq)
        val prefs = getSharedPreferences(WearSensorService.PREFS_NAME, Context.MODE_PRIVATE)
        val prev = prefs.getLong(WearSensorService.KEY_LAST_ACKED_SEQ, 0L)
        if (ackSeq > prev) {
            prefs.edit().putLong(WearSensorService.KEY_LAST_ACKED_SEQ, ackSeq).apply()
        }
        Log.d(TAG, "ACK seq=$ackSeq deleted=$deleted pending batch(es)")
    }
}
