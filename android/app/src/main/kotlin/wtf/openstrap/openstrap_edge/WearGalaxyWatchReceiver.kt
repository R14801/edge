package wtf.openstrap.openstrap_edge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject

/**
 * Durable phone-side spool for raw batches delivered by the Wear OS companion
 * app over `/openstrap/wear_batch`.
 *
 * Commit-before-ACK invariant:
 *  - [WearGalaxyWatchReceiver.onMessageReceived] ONLY writes the incoming
 *    payload into this SQLite spool; it does NOT send `/openstrap/wear_ack`.
 *  - Dart drains pending batches via [WearGalaxyWatchChannel], commits each
 *    batch into `LocalDb` under `ResetGate`, and calls `ackBatch(seqId, nodeId)`
 *    ONLY after the commit succeeds.
 *  - `ackBatch` clears spooled rows `<= seqId` for that node and sends
 *    `/openstrap/wear_ack` back to the watch so the watch may trim its buffer.
 */
internal class WearSpoolStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "openstrap_wear_spool.db"
        private const val DB_VERSION = 1
        private const val TABLE = "spool"
        const val PREFS_NAME = "openstrap_wear_runtime"
        const val KEY_LAST_ACKED_SEQ = "last_acked_seq"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE (
                seq_id INTEGER NOT NULL,
                node_id TEXT NOT NULL,
                received_at_ms INTEGER NOT NULL,
                payload_json TEXT NOT NULL,
                PRIMARY KEY (node_id, seq_id)
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    @Synchronized
    fun putBatch(
        nodeId: String,
        seqId: Long,
        payloadJson: String,
        receivedAtMs: Long = System.currentTimeMillis(),
    ) {
        val values = ContentValues().apply {
            put("seq_id", seqId)
            put("node_id", nodeId)
            put("received_at_ms", receivedAtMs)
            put("payload_json", payloadJson)
        }
        writableDatabase.insertWithOnConflict(
            TABLE,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    @Synchronized
    fun pendingBatches(limit: Int = 50): List<Map<String, Any>> {
        val out = ArrayList<Map<String, Any>>()
        readableDatabase.rawQuery(
            "SELECT seq_id, node_id, received_at_ms, payload_json FROM $TABLE ORDER BY seq_id ASC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    mapOf(
                        "seqId" to c.getLong(0),
                        "nodeId" to c.getString(1),
                        "receivedAtMs" to c.getLong(2),
                        "payloadJson" to c.getString(3),
                    ),
                )
            }
        }
        return out
    }

    @Synchronized
    fun pendingCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Synchronized
    fun deleteAckedUpTo(nodeId: String, seqId: Long): Int =
        writableDatabase.delete(
            TABLE,
            "node_id = ? AND seq_id <= ?",
            arrayOf(nodeId, seqId.toString()),
        )
}

/**
 * Receives `/openstrap/wear_batch` messages from the paired Wear OS companion
 * watch and spools them durably in [WearSpoolStore]. Never ACKs directly.
 */
class WearGalaxyWatchReceiver : WearableListenerService() {
    companion object {
        private const val TAG = "OpenStrapWearRx"
        const val PATH_WEAR_BATCH = "/openstrap/wear_batch"
        const val PATH_WEAR_ACK = "/openstrap/wear_ack"
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path != PATH_WEAR_BATCH) {
            super.onMessageReceived(messageEvent)
            return
        }
        val payload = String(messageEvent.data, Charsets.UTF_8)
        val seqId = try {
            JSONObject(payload).optLong("seqId", -1L)
        } catch (e: Exception) {
            Log.w(TAG, "Malformed wear_batch payload from ${messageEvent.sourceNodeId}", e)
            return
        }
        if (seqId <= 0L) return

        try {
            WearSpoolStore(this).putBatch(
                nodeId = messageEvent.sourceNodeId,
                seqId = seqId,
                payloadJson = payload,
            )
            Log.d(TAG, "Spooled wear_batch seq=$seqId from ${messageEvent.sourceNodeId}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed spooling wear_batch seq=$seqId", e)
        }
    }
}

/**
 * Flutter MethodChannel `openstrap/wear_galaxy_watch` backing Stage 3 of
 * `lib/health/galaxy_watch_link.dart`.
 */
object WearGalaxyWatchChannel {
    private const val CHANNEL = "openstrap/wear_galaxy_watch"
    private const val TAG = "OpenStrapWearCh"

    fun register(engine: FlutterEngine, context: Context) {
        val app = context.applicationContext
        val store = WearSpoolStore(app)
        MethodChannel(engine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getStatus" -> handleGetStatus(app, store, result)
                    "drainPendingBatches" -> {
                        try {
                            val limit = (call.argument<Number>("limit"))?.toInt() ?: 50
                            result.success(
                                mapOf(
                                    "ok" to true,
                                    "batches" to store.pendingBatches(limit.coerceIn(1, 200)),
                                ),
                            )
                        } catch (e: Exception) {
                            result.success(
                                mapOf(
                                    "ok" to false,
                                    "error" to (e.message ?: e.javaClass.simpleName),
                                    "batches" to emptyList<Map<String, Any>>(),
                                ),
                            )
                        }
                    }
                    "ackBatch" -> handleAckBatch(app, store, call.argument("seqId"), call.argument("nodeId"), result)
                    else -> result.notImplemented()
                }
            }
    }

    private fun handleGetStatus(
        app: Context,
        store: WearSpoolStore,
        result: MethodChannel.Result,
    ) {
        val pending = try {
            store.pendingCount()
        } catch (_: Exception) {
            0
        }
        val prefs = app.getSharedPreferences(WearSpoolStore.PREFS_NAME, Context.MODE_PRIVATE)
        val lastAckRaw = prefs.getLong(WearSpoolStore.KEY_LAST_ACKED_SEQ, 0L)
        val lastAck: Long? = if (lastAckRaw > 0L) lastAckRaw else null

        try {
            Wearable.getNodeClient(app).connectedNodes
                .addOnSuccessListener { nodes ->
                    result.success(
                        mapOf(
                            "wearApiAvailable" to true,
                            "connectedNodeCount" to nodes.size,
                            "connectedNodes" to nodes.map {
                                mapOf("id" to it.id, "displayName" to it.displayName)
                            },
                            "pendingBatches" to pending,
                            "lastAckedSeq" to lastAck,
                        ),
                    )
                }
                .addOnFailureListener { e ->
                    Log.d(TAG, "Wear node query failed: ${e.message}")
                    result.success(
                        mapOf(
                            "wearApiAvailable" to false,
                            "connectedNodeCount" to 0,
                            "connectedNodes" to emptyList<Map<String, Any>>(),
                            "pendingBatches" to pending,
                            "lastAckedSeq" to lastAck,
                        ),
                    )
                }
        } catch (e: Exception) {
            result.success(
                mapOf(
                    "wearApiAvailable" to false,
                    "connectedNodeCount" to 0,
                    "connectedNodes" to emptyList<Map<String, Any>>(),
                    "pendingBatches" to pending,
                    "lastAckedSeq" to lastAck,
                ),
            )
        }
    }

    private fun handleAckBatch(
        app: Context,
        store: WearSpoolStore,
        seqArg: Any?,
        nodeArg: Any?,
        result: MethodChannel.Result,
    ) {
        val seqId = (seqArg as? Number)?.toLong() ?: -1L
        val nodeId = nodeArg as? String
        if (seqId <= 0L || nodeId.isNullOrEmpty()) {
            result.success(mapOf("ok" to false, "error" to "bad_args"))
            return
        }

        // Dart calls ackBatch strictly AFTER durable LocalDb.commitSyncBatch
        // succeeds. Remove the already-committed spool rows immediately so an
        // offline watch never causes duplicate unbounded spool growth, and send
        // /openstrap/wear_ack best-effort.
        try {
            store.deleteAckedUpTo(nodeId, seqId)
            val prefs = app.getSharedPreferences(WearSpoolStore.PREFS_NAME, Context.MODE_PRIVATE)
            val prev = prefs.getLong(WearSpoolStore.KEY_LAST_ACKED_SEQ, 0L)
            if (seqId > prev) {
                prefs.edit().putLong(WearSpoolStore.KEY_LAST_ACKED_SEQ, seqId).apply()
            }
        } catch (e: Exception) {
            result.success(mapOf("ok" to false, "error" to (e.message ?: "spool_delete_failed")))
            return
        }

        val ackPayload = JSONObject().put("ackSeq", seqId).toString().toByteArray(Charsets.UTF_8)
        try {
            Wearable.getMessageClient(app)
                .sendMessage(nodeId, WearGalaxyWatchReceiver.PATH_WEAR_ACK, ackPayload)
                .addOnSuccessListener {
                    result.success(mapOf("ok" to true, "ackSent" to true))
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Failed sending wear_ack seq=$seqId to $nodeId: ${e.message}")
                    result.success(mapOf("ok" to true, "ackSent" to false))
                }
        } catch (e: Exception) {
            Log.w(TAG, "Exception sending wear_ack seq=$seqId to $nodeId: ${e.message}")
            result.success(mapOf("ok" to true, "ackSent" to false))
        }
    }
}
