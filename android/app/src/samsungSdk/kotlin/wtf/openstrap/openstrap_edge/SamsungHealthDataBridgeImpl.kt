package wtf.openstrap.openstrap_edge

import android.content.Context
import android.os.Build
import android.util.Log
import com.samsung.android.sdk.health.data.HealthDataService
import com.samsung.android.sdk.health.data.HealthDataStore
import com.samsung.android.sdk.health.data.data.ChangeType
import com.samsung.android.sdk.health.data.data.HealthDataPoint
import com.samsung.android.sdk.health.data.error.HealthDataException
import com.samsung.android.sdk.health.data.error.ResolvablePlatformException
import com.samsung.android.sdk.health.data.permission.AccessType
import com.samsung.android.sdk.health.data.permission.Permission
import com.samsung.android.sdk.health.data.request.DataType
import com.samsung.android.sdk.health.data.request.DataTypes
import com.samsung.android.sdk.health.data.request.InstantTimeFilter
import com.samsung.android.sdk.health.data.request.LocalTimeFilter
import com.samsung.android.sdk.health.data.request.LocalTimeGroup
import com.samsung.android.sdk.health.data.request.LocalTimeGroupUnit
import io.flutter.plugin.common.MethodCall
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Real Samsung Health Data SDK v1.1.0 implementation, compiled only when
 * `android/app/libs/samsung-health-data-api*.aar` is present.
 *
 * Every SDK call is gated on `Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q`
 * (API 29+) because the AAR declares `minSdkVersion="29"` while the app keeps
 * `minSdk = 26`. On API 26–28 or on SDK policy error `2003` (signature/partner
 * mismatch), Dart falls back cleanly to Health Connect.
 *
 * API signatures verified directly against `samsung-health-data-api-1.1.0.aar`
 * via `javap`.
 */
internal class SamsungHealthDataBridgeImpl : SamsungHealthDataBridge {
    companion object {
        private const val TAG = "OpenStrapSamsungDataSDK"
        private const val MAX_WINDOW_DAYS = 30L
        private const val PAGE_SIZE = 200
        private const val MAX_PAGES = 50
    }

    private val readMutex = Mutex()

    @Volatile
    private var lastErrorCode: String? = null

    private val keyToDataType: Map<String, DataType> by lazy {
        mapOf(
            "heart_rate" to DataTypes.HEART_RATE,
            "sleep" to DataTypes.SLEEP,
            "steps" to DataTypes.STEPS,
            "spo2" to DataTypes.BLOOD_OXYGEN,
            "skin_temp" to DataTypes.SKIN_TEMPERATURE,
            "body_composition" to DataTypes.BODY_COMPOSITION,
            "energy_score" to DataTypes.ENERGY_SCORE,
            "sleep_apnea" to DataTypes.SLEEP_APNEA,
            "irregular_rhythm" to DataTypes.IRREGULAR_HEART_RHYTHM_NOTIFICATION,
        )
    }

    private fun readPermissions(): Set<Permission> =
        keyToDataType.values.mapTo(linkedSetOf()) { Permission.of(it, AccessType.READ) }

    private fun grantedKeys(granted: Set<Permission>): List<String> =
        keyToDataType.entries
            .filter { (_, dt) -> Permission.of(dt, AccessType.READ) in granted }
            .map { it.key }
            .sorted()

    private fun store(context: Context): HealthDataStore =
        HealthDataService.getStore(context.applicationContext)

    override suspend fun getStatus(context: Context): Map<String, Any?> {
        val installed = HealthConnectGalaxyWatchReader.isPackageInstalled(
            context,
            GalaxyWatchHcMapper.SAMSUNG_HEALTH_PACKAGE,
        )
        val version = HealthConnectGalaxyWatchReader.installedVersionName(
            context,
            GalaxyWatchHcMapper.SAMSUNG_HEALTH_PACKAGE,
        )
        val apiSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        if (!apiSupported || !installed) {
            return mapOf(
                "sdkBundled" to true,
                "apiSupported" to apiSupported,
                "samsungHealthInstalled" to installed,
                "samsungHealthVersion" to version,
                "grantedTypes" to emptyList<String>(),
                "lastErrorCode" to lastErrorCode,
            )
        }
        val granted = try {
            val res = store(context).getGrantedPermissions(readPermissions())
            lastErrorCode = null
            grantedKeys(res)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: HealthDataException) {
            lastErrorCode = e.errorCode?.toString()
            Log.w(TAG, "getGrantedPermissions failed: code=${e.errorCode} msg=${e.errorMessage}")
            emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "getGrantedPermissions failed", e)
            emptyList()
        }
        return mapOf(
            "sdkBundled" to true,
            "apiSupported" to true,
            "samsungHealthInstalled" to true,
            "samsungHealthVersion" to version,
            "grantedTypes" to granted,
            "lastErrorCode" to lastErrorCode,
        )
    }

    override suspend fun requestPermissions(context: Context): Map<String, Any?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return mapOf("ok" to false, "error" to "api_below_29")
        }
        val activity = CompanionBridge.currentActivity
            ?: return mapOf("ok" to false, "error" to "no_activity")
        return try {
            val perms = readPermissions()
            val granted = store(context).requestPermissions(perms, activity)
            lastErrorCode = null
            val keys = grantedKeys(granted)
            mapOf(
                "ok" to keys.isNotEmpty(),
                "grantedTypes" to keys,
                "errorCode" to null,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: ResolvablePlatformException) {
            val code = e.errorCode?.toString()
            lastErrorCode = code
            if (e.hasResolution) {
                try {
                    e.resolve(activity)
                } catch (re: Exception) {
                    Log.w(TAG, "ResolvablePlatformException.resolve failed", re)
                }
            }
            mapOf(
                "ok" to false,
                "errorCode" to code,
                "error" to (e.errorMessage ?: code ?: "platform_error"),
            )
        } catch (e: HealthDataException) {
            val code = e.errorCode?.toString()
            lastErrorCode = code
            Log.w(TAG, "requestPermissions failed: code=$code msg=${e.errorMessage}")
            mapOf(
                "ok" to false,
                "errorCode" to code,
                "error" to (e.errorMessage ?: code ?: "sdk_error"),
            )
        } catch (e: Exception) {
            Log.w(TAG, "requestPermissions failed", e)
            mapOf("ok" to false, "error" to (e.message ?: e.javaClass.simpleName))
        }
    }

    override suspend fun readChanges(context: Context, call: MethodCall): Map<String, Any?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return mapOf("ok" to false, "error" to "api_below_29")
        }
        return readMutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val dataStore = store(context)
                    val requested = (call.argument<List<*>>("types") ?: emptyList<Any>())
                        .mapNotNull { it as? String }
                        .toSet()
                    val granted = dataStore.getGrantedPermissions(readPermissions())
                    val grantedSet = grantedKeys(granted).toSet()
                    val active = if (requested.isEmpty()) grantedSet else requested.intersect(grantedSet)

                    val now = Instant.now()
                    val floor = now.minus(MAX_WINDOW_DAYS, ChronoUnit.DAYS)
                    val rawSinceMs = (call.argument<Any>("sinceMs") as? Number)?.toLong()
                    val since = rawSinceMs?.let(Instant::ofEpochMilli)?.let {
                        if (it.isBefore(floor)) floor else it
                    } ?: floor
                    val timeFilter = InstantTimeFilter.of(since, now)

                    val hrOut = ArrayList<Map<String, Any>>()
                    val sleepOut = ArrayList<Map<String, Any>>()
                    val stepsOut = ArrayList<Map<String, Any>>()
                    val spo2Out = ArrayList<Map<String, Any>>()
                    val skinTempOut = ArrayList<Map<String, Any>>()
                    val vendorObsOut = ArrayList<Map<String, Any?>>()

                    if ("heart_rate" in active) {
                        for (dp in readUpserts(dataStore, DataTypes.HEART_RATE, timeFilter)) {
                            val series = dp.getValue(DataType.HeartRateType.SERIES_DATA)
                            if (!series.isNullOrEmpty()) {
                                for (s in series) {
                                    val bpm = s.heartRate.toInt()
                                    if (bpm in 20..260) {
                                        hrOut.add(mapOf("tsSec" to s.startTime.epochSecond, "bpm" to bpm))
                                    }
                                }
                            } else {
                                val bpm = dp.getValue(DataType.HeartRateType.HEART_RATE)?.toInt()
                                if (bpm != null && bpm in 20..260) {
                                    hrOut.add(mapOf("tsSec" to dp.startTime.epochSecond, "bpm" to bpm))
                                }
                            }
                        }
                    }

                    if ("sleep" in active) {
                        for (dp in readUpserts(dataStore, DataTypes.SLEEP, timeFilter)) {
                            val sessions = dp.getValue(DataType.SleepType.SESSIONS) ?: emptyList()
                            for (session in sessions) {
                                for (stage in session.stages.orEmpty()) {
                                    val name = mapStage(stage.stage) ?: continue
                                    val a = stage.startTime.epochSecond
                                    val b = stage.endTime.epochSecond
                                    if (b > a) {
                                        sleepOut.add(mapOf("startSec" to a, "endSec" to b, "stage" to name))
                                    }
                                }
                            }
                            val score = dp.getValue(DataType.SleepType.SLEEP_SCORE)
                            if (score != null && score in 0..100) {
                                vendorObsOut.add(
                                    mapOf(
                                        "vendorKey" to "sleep_score",
                                        "value" to score.toDouble(),
                                        "unit" to null,
                                        "tsSec" to (dp.endTime ?: dp.startTime).epochSecond,
                                    ),
                                )
                            }
                        }
                    }

                    if ("spo2" in active) {
                        for (dp in readUpserts(dataStore, DataTypes.BLOOD_OXYGEN, timeFilter)) {
                            val series = dp.getValue(DataType.BloodOxygenType.SERIES_DATA)
                            if (!series.isNullOrEmpty()) {
                                for (s in series) {
                                    val pct = s.oxygenSaturation.toDouble()
                                    if (!pct.isNaN() && pct in 50.0..100.0) {
                                        spo2Out.add(mapOf("tsSec" to s.startTime.epochSecond, "pct" to pct))
                                    }
                                }
                            } else {
                                val pct = dp.getValue(DataType.BloodOxygenType.OXYGEN_SATURATION)?.toDouble()
                                if (pct != null && !pct.isNaN() && pct in 50.0..100.0) {
                                    spo2Out.add(mapOf("tsSec" to dp.startTime.epochSecond, "pct" to pct))
                                }
                            }
                        }
                    }

                    if ("skin_temp" in active) {
                        for (dp in readUpserts(dataStore, DataTypes.SKIN_TEMPERATURE, timeFilter)) {
                            val series = dp.getValue(DataType.SkinTemperatureType.SERIES_DATA)
                            if (!series.isNullOrEmpty()) {
                                for (s in series) {
                                    val c = s.skinTemperature.toDouble()
                                    if (!c.isNaN() && c in 20.0..45.0) {
                                        skinTempOut.add(mapOf("tsSec" to s.startTime.epochSecond, "tempC" to c))
                                    }
                                }
                            } else {
                                val c = dp.getValue(DataType.SkinTemperatureType.SKIN_TEMPERATURE)?.toDouble()
                                if (c != null && !c.isNaN() && c in 20.0..45.0) {
                                    skinTempOut.add(mapOf("tsSec" to dp.startTime.epochSecond, "tempC" to c))
                                }
                            }
                        }
                    }

                    if ("steps" in active) {
                        val zone = ZoneId.systemDefault()
                        val startLocal = LocalDateTime.ofInstant(since, zone)
                            .toLocalDate()
                            .atStartOfDay()
                        val endLocal = LocalDateTime.ofInstant(now, zone)
                        if (startLocal.isBefore(endLocal)) {
                            val req = DataType.StepsType.TOTAL.requestBuilder
                                .setLocalTimeFilterWithGroup(
                                    LocalTimeFilter.of(startLocal, endLocal),
                                    LocalTimeGroup.of(LocalTimeGroupUnit.DAILY, 1),
                                )
                                .setPageSize(PAGE_SIZE)
                                .build()
                            val resp = dataStore.aggregateData(req)
                            for (agg in resp.dataList) {
                                val count = agg.value ?: continue
                                if (count > 0) {
                                    stepsOut.add(
                                        mapOf(
                                            "startSec" to agg.startTime.epochSecond,
                                            "endSec" to agg.endTime.epochSecond,
                                            "count" to count,
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    if ("body_composition" in active) {
                        for (dp in readUpserts(dataStore, DataTypes.BODY_COMPOSITION, timeFilter)) {
                            val ts = (dp.endTime ?: dp.startTime).epochSecond
                            addVendorFloat(vendorObsOut, "body_fat_pct", dp.getValue(DataType.BodyCompositionType.BODY_FAT), "%", ts)
                            addVendorFloat(vendorObsOut, "body_fat_mass_kg", dp.getValue(DataType.BodyCompositionType.BODY_FAT_MASS), "kg", ts)
                            addVendorFloat(vendorObsOut, "skeletal_muscle_mass_kg", dp.getValue(DataType.BodyCompositionType.SKELETAL_MUSCLE_MASS), "kg", ts)
                            addVendorFloat(vendorObsOut, "total_body_water_kg", dp.getValue(DataType.BodyCompositionType.TOTAL_BODY_WATER), "kg", ts)
                            addVendorFloat(vendorObsOut, "bmi", dp.getValue(DataType.BodyCompositionType.BODY_MASS_INDEX), null, ts)
                            dp.getValue(DataType.BodyCompositionType.WEIGHT)?.let { w ->
                                if (w in 10f..400f) {
                                    vendorObsOut.add(mapOf("key" to "weight", "value" to w.toDouble(), "unit" to "kg", "tsSec" to ts))
                                }
                            }
                            dp.getValue(DataType.BodyCompositionType.BASAL_METABOLIC_RATE)?.let { bmr ->
                                if (bmr in 400..6000) {
                                    vendorObsOut.add(mapOf("vendorKey" to "bmr_kcal", "value" to bmr.toDouble(), "unit" to "kcal", "tsSec" to ts))
                                }
                            }
                        }
                    }

                    if ("energy_score" in active) {
                        for (dp in readUpserts(dataStore, DataTypes.ENERGY_SCORE, timeFilter)) {
                            val score = dp.getValue(DataType.EnergyScoreType.ENERGY_SCORE) ?: continue
                            if (score in 0f..100f) {
                                vendorObsOut.add(
                                    mapOf(
                                        "vendorKey" to "energy_score",
                                        "value" to score.toDouble(),
                                        "unit" to null,
                                        "tsSec" to (dp.endTime ?: dp.startTime).epochSecond,
                                    ),
                                )
                            }
                        }
                    }

                    if ("sleep_apnea" in active) {
                        for (dp in readUpserts(dataStore, DataTypes.SLEEP_APNEA, timeFilter)) {
                            val sign = dp.getValue(DataType.SleepApneaType.DETECTED_SIGN) ?: continue
                            val numeric = when (sign) {
                                DataType.SleepApneaType.DetectedSign.DETECTED -> 1.0
                                DataType.SleepApneaType.DetectedSign.NOT_DETECTED -> 0.0
                                DataType.SleepApneaType.DetectedSign.UNDEFINED -> null
                            } ?: continue
                            vendorObsOut.add(
                                mapOf(
                                    "vendorKey" to "sleep_apnea_detected",
                                    "value" to numeric,
                                    "unit" to null,
                                    "tsSec" to (dp.endTime ?: dp.startTime).epochSecond,
                                ),
                            )
                        }
                    }

                    if ("irregular_rhythm" in active) {
                        for (dp in readUpserts(dataStore, DataTypes.IRREGULAR_HEART_RHYTHM_NOTIFICATION, timeFilter)) {
                            val st = dp.getValue(DataType.IrregularHeartRhythmNotificationType.STATUS) ?: continue
                            if (st == DataType.IrregularHeartRhythmNotificationType.IrregularHeartRhythmStatus.DETECTED) {
                                vendorObsOut.add(
                                    mapOf(
                                        "vendorKey" to "irregular_rhythm_detected",
                                        "value" to 1.0,
                                        "unit" to null,
                                        "tsSec" to (dp.endTime ?: dp.startTime).epochSecond,
                                    ),
                                )
                            }
                        }
                    }

                    lastErrorCode = null
                    mapOf(
                        "ok" to true,
                        "heartRate" to hrOut,
                        "sleepEpochs" to sleepOut,
                        "steps" to stepsOut,
                        "spo2" to spo2Out,
                        "skinTemp" to skinTempOut,
                        "vendorObservations" to vendorObsOut,
                        "nextSinceMs" to now.toEpochMilli(),
                        "usedFallbackWindow" to (rawSinceMs == null),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: HealthDataException) {
                    val code = e.errorCode?.toString()
                    lastErrorCode = code
                    Log.w(TAG, "readChanges failed: code=$code msg=${e.errorMessage}")
                    mapOf("ok" to false, "error" to (code ?: e.errorMessage ?: "sdk_error"))
                } catch (e: Exception) {
                    Log.e(TAG, "readChanges failed", e)
                    mapOf("ok" to false, "error" to (e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }

    private suspend fun readUpserts(
        dataStore: HealthDataStore,
        dataType: DataType.ChangeReadable<HealthDataPoint>,
        timeFilter: InstantTimeFilter,
    ): List<HealthDataPoint> {
        val out = ArrayList<HealthDataPoint>()
        var pageToken: String? = null
        var guard = 0
        do {
            guard++
            val builder = dataType.changedDataRequestBuilder
                .setChangeTimeFilter(timeFilter)
                .setPageSize(PAGE_SIZE)
            if (pageToken != null) builder.setPageToken(pageToken)
            val resp = dataStore.readChanges(builder.build())
            for (change in resp.dataList) {
                if (change.changeType == ChangeType.UPSERT) {
                    change.upsertDataPoint?.let(out::add)
                }
            }
            pageToken = resp.pageToken
        } while (pageToken != null && guard < MAX_PAGES)
        return out
    }

    private fun mapStage(stage: DataType.SleepType.StageType): String? = when (stage) {
        DataType.SleepType.StageType.AWAKE -> "wake"
        DataType.SleepType.StageType.LIGHT -> "light"
        DataType.SleepType.StageType.DEEP -> "deep"
        DataType.SleepType.StageType.REM -> "rem"
        DataType.SleepType.StageType.UNDEFINED -> null
    }

    private fun addVendorFloat(
        out: MutableList<Map<String, Any?>>,
        vendorKey: String,
        value: Float?,
        unit: String?,
        tsSec: Long,
    ) {
        if (value == null || value.isNaN() || value.isInfinite()) return
        out.add(
            mapOf(
                "vendorKey" to vendorKey,
                "value" to value.toDouble(),
                "unit" to unit,
                "tsSec" to tsSec,
            ),
        )
    }
}
