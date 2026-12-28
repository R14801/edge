package wtf.openstrap.openstrap_edge.watch

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Pending sealed batch waiting for phone commit + ACK. */
data class WatchPendingBatch(
    val seqId: Long,
    val createdAtMs: Long,
    val payloadJson: String,
    val byteLen: Int,
)

/**
 * Durable SQLite buffer on the watch. Batches are deleted ONLY when the phone
 * sends `/openstrap/wear_ack` after committing them to its own SQLite database
 * (commit-before-ACK invariant), or when the safety cap is exceeded.
 */
class WatchBatchStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "openstrap_watch_batches.db"
        private const val DB_VERSION = 1
        private const val TABLE = "pending_batch"
        private const val MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
        private const val MAX_TOTAL_BYTES = 10L * 1024L * 1024L
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE (
                seq_id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at_ms INTEGER NOT NULL,
                payload_json TEXT NOT NULL,
                byte_len INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
    }

    @Synchronized
    fun enqueue(samples: List<WatchSample>, nowMs: Long = System.currentTimeMillis()): Long? {
        if (samples.isEmpty()) return null
        val db = writableDatabase
        val placeholder = ContentValues().apply {
            put("created_at_ms", nowMs)
            put("payload_json", "{}")
            put("byte_len", 2)
        }
        val seqId = db.insert(TABLE, null, placeholder)
        if (seqId <= 0L) return null
        val json = WatchSampleFilter.encodeBatch(seqId, samples)
        val byteLen = json.toByteArray(Charsets.UTF_8).size
        val updated = ContentValues().apply {
            put("payload_json", json)
            put("byte_len", byteLen)
        }
        db.update(TABLE, updated, "seq_id = ?", arrayOf(seqId.toString()))
        enforceSafetyCaps(db, nowMs)
        return seqId
    }

    @Synchronized
    fun pendingBatches(limit: Int = 20): List<WatchPendingBatch> {
        val out = ArrayList<WatchPendingBatch>()
        readableDatabase.rawQuery(
            "SELECT seq_id, created_at_ms, payload_json, byte_len FROM $TABLE ORDER BY seq_id ASC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    WatchPendingBatch(
                        seqId = c.getLong(0),
                        createdAtMs = c.getLong(1),
                        payloadJson = c.getString(2),
                        byteLen = c.getInt(3),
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

    /** Called ONLY after phone confirms durable SQLite commit via `/openstrap/wear_ack`. */
    @Synchronized
    fun deleteAckedUpTo(ackSeqId: Long): Int =
        writableDatabase.delete(TABLE, "seq_id <= ?", arrayOf(ackSeqId.toString()))

    private fun enforceSafetyCaps(db: SQLiteDatabase, nowMs: Long) {
        db.delete(TABLE, "created_at_ms < ?", arrayOf((nowMs - MAX_AGE_MS).toString()))
        var totalBytes = 0L
        db.rawQuery("SELECT COALESCE(SUM(byte_len), 0) FROM $TABLE", null).use { c ->
            if (c.moveToFirst()) totalBytes = c.getLong(0)
        }
        while (totalBytes > MAX_TOTAL_BYTES) {
            val oldest = db.rawQuery(
                "SELECT seq_id, byte_len FROM $TABLE ORDER BY seq_id ASC LIMIT 1",
                null,
            ).use { c ->
                if (c.moveToFirst()) c.getLong(0) to c.getLong(1) else null
            } ?: break
            db.delete(TABLE, "seq_id = ?", arrayOf(oldest.first.toString()))
            totalBytes -= oldest.second
        }
    }
}
