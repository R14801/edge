package wtf.openstrap.openstrap_edge.watch

import org.json.JSONArray
import org.json.JSONObject

/** One 1-second sensor sample captured on the Galaxy Watch. */
data class WatchSample(
    val tsSec: Long,
    val hr: Int? = null,
    val rrMs: List<Int> = emptyList(),
    val skinTempC: Double? = null,
)

/**
 * Pure filter/encoder for Samsung Health Sensor SDK readings.
 *
 * Honesty rules:
 *  - HR kept only when sensor status indicates a valid measurement (`status == 1`)
 *    and bpm is in `20..260`. Never emits 0 bpm.
 *  - IBI (inter-beat / RR intervals) kept ONLY when paired `IBI_STATUS_LIST`
 *    marks the beat valid (`0`) and duration is in `250..2500` ms. Never
 *    interpolates or clamps dropped beats.
 *  - Skin temperature kept only when `status == 0` and °C is in `20.0..45.0`.
 */
object WatchSampleFilter {
    fun filterHeartRate(bpm: Int?, status: Int?): Int? {
        if (bpm == null || status != 1) return null
        return if (bpm in 20..260) bpm else null
    }

    fun filterIbiList(ibiList: List<Int>?, statusList: List<Int>?): List<Int> {
        if (ibiList.isNullOrEmpty() || statusList.isNullOrEmpty()) return emptyList()
        val count = minOf(ibiList.size, statusList.size)
        val out = ArrayList<Int>(count)
        for (i in 0 until count) {
            val ms = ibiList[i]
            val status = statusList[i]
            if (status == 0 && ms in 250..2500) {
                out.add(ms)
            }
        }
        return out
    }

    fun filterSkinTemp(tempC: Float?, status: Int?): Double? {
        if (tempC == null || status != 0 || tempC.isNaN() || tempC.isInfinite()) return null
        val d = tempC.toDouble()
        return if (d in 20.0..45.0) d else null
    }

    fun encodeBatch(seqId: Long, samples: List<WatchSample>): String {
        val arr = JSONArray()
        for (s in samples) {
            if (s.tsSec <= 0L) continue
            if (s.hr == null && s.rrMs.isEmpty() && s.skinTempC == null) continue
            val obj = JSONObject()
            obj.put("tsSec", s.tsSec)
            if (s.hr != null) obj.put("hr", s.hr)
            if (s.rrMs.isNotEmpty()) {
                val rrArr = JSONArray()
                for (ms in s.rrMs) rrArr.put(ms)
                obj.put("rrMs", rrArr)
            }
            if (s.skinTempC != null) obj.put("skinTempC", s.skinTempC)
            arr.put(obj)
        }
        return JSONObject()
            .put("seqId", seqId)
            .put("samples", arr)
            .toString()
    }
}
