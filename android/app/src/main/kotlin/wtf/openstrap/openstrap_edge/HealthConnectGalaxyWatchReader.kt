package wtf.openstrap.openstrap_edge

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure mappers kept top-level so JVM unit tests can exercise them without an
 * Android Context or Health Connect runtime.
 */
internal object GalaxyWatchHcMapper {
    const val SAMSUNG_HEALTH_PACKAGE = "com.sec.android.app.shealth"
    const val MAX_WINDOW_DAYS = 30L

    /**
     * Health Connect sleep stage integers → OpenStrap `stages4` words.
     * Unrecognised / unknown / sleeping-generic stages return null so callers
     * drop them rather than inventing a stage classification.
     */
    fun stageName(stage: Int): String? = when (stage) {
        SleepSessionRecord.STAGE_TYPE_AWAKE,
        SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED,
        SleepSessionRecord.STAGE_TYPE_OUT_OF_BED,
        -> "wake"
        SleepSessionRecord.STAGE_TYPE_LIGHT -> "light"
        SleepSessionRecord.STAGE_TYPE_DEEP -> "deep"
        SleepSessionRecord.STAGE_TYPE_REM -> "rem"
        else -> null
    }

    /**
     * Origin check: accept only records written by Samsung Health (never our
     * own exported package name, never unrelated apps).
     */
    fun isAcceptedOrigin(
        originPackage: String,
        ownPackage: String,
        allowedOrigin: String = SAMSUNG_HEALTH_PACKAGE,
    ): Boolean {
        if (originPackage.isEmpty() || originPackage == ownPackage) return false
        return originPackage == allowedOrigin
    }

    fun clampWindowStart(fallbackSinceMs: Long?, nowMs: Long): Instant {
        val floor = Instant.ofEpochMilli(nowMs).minus(MAX_WINDOW_DAYS, ChronoUnit.DAYS)
        val requested = fallbackSinceMs?.let(Instant::ofEpochMilli) ?: floor
        return if (requested.isBefore(floor)) floor else requested
    }
}

/**
 * Foreground / piggyback Health Connect reader scoped strictly to Samsung
 * Health (`com.sec.android.app.shealth`) within the standard 30-day window.
 *
 * Does NOT declare `READ_HEALTH_DATA_IN_BACKGROUND` or
 * `READ_HEALTH_DATA_HISTORY`.
 *
 * Dart side: `lib/health/galaxy_watch_link.dart`.
 */
object HealthConnectGalaxyWatchReader {
    private const val TAG = "OpenStrapGalaxyWatchHC"
    private const val CHANNEL = "openstrap/health_connect_galaxy_watch"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val readMutex = Mutex()

    fun register(engine: FlutterEngine, context: Context) {
        val app = context.applicationContext
        MethodChannel(engine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                scope.launch {
                    when (call.method) {
                        "getStatus" -> result.success(withContext(Dispatchers.IO) { getStatus(app) })
                        "readChanges" -> result.success(withContext(Dispatchers.IO) { readChanges(app, call) })
                        else -> result.notImplemented()
                    }
                }
            }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun getStatus(context: Context): Map<String, Any?> {
        val sdkStatus = HealthConnectClient.getSdkStatus(context)
        val available = sdkStatus == HealthConnectClient.SDK_AVAILABLE
        val shealthInstalled = isPackageInstalled(context, GalaxyWatchHcMapper.SAMSUNG_HEALTH_PACKAGE)
        val shealthVersion = installedVersionName(context, GalaxyWatchHcMapper.SAMSUNG_HEALTH_PACKAGE)
        return mapOf(
            "healthConnectStatus" to when (sdkStatus) {
                HealthConnectClient.SDK_AVAILABLE -> "available"
                HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "needsUpdate"
                else -> "unavailable"
            },
            "healthConnectAvailable" to available,
            "samsungHealthInstalled" to shealthInstalled,
            "samsungHealthVersion" to shealthVersion,
            "grantedPermissions" to if (available) grantedPermissionKeys(context) else emptyList<String>(),
        )
    }

    private suspend fun grantedPermissionKeys(context: Context): List<String> = try {
        val client = HealthConnectClient.getOrCreate(context)
        val granted = client.permissionController.getGrantedPermissions()
        buildList {
            if (HealthPermission.getReadPermission(HeartRateRecord::class) in granted) add("heart_rate")
            if (HealthPermission.getReadPermission(SleepSessionRecord::class) in granted) add("sleep")
            if (HealthPermission.getReadPermission(StepsRecord::class) in granted) add("steps")
            if (HealthPermission.getReadPermission(OxygenSaturationRecord::class) in granted) add("spo2")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyList()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readChanges(context: Context, call: MethodCall): Map<String, Any?> {
        return readMutex.withLock {
            try {
                if (HealthConnectClient.getSdkStatus(context) != HealthConnectClient.SDK_AVAILABLE) {
                    return@withLock mapOf("ok" to false, "error" to "health_connect_unavailable")
                }
                val client = HealthConnectClient.getOrCreate(context)
                val granted = client.permissionController.getGrantedPermissions()
                val wantHr = (call.argument<Boolean>("includeHeartRate") != false) &&
                    HealthPermission.getReadPermission(HeartRateRecord::class) in granted
                val wantSleep = (call.argument<Boolean>("includeSleep") != false) &&
                    HealthPermission.getReadPermission(SleepSessionRecord::class) in granted
                val wantSteps = (call.argument<Boolean>("includeSteps") != false) &&
                    HealthPermission.getReadPermission(StepsRecord::class) in granted
                val wantSpo2 = (call.argument<Boolean>("includeSpo2") != false) &&
                    HealthPermission.getReadPermission(OxygenSaturationRecord::class) in granted

                if (!wantHr && !wantSleep && !wantSteps && !wantSpo2) {
                    return@withLock mapOf(
                        "ok" to true,
                        "heartRate" to emptyList<Any>(),
                        "sleepEpochs" to emptyList<Any>(),
                        "steps" to emptyList<Any>(),
                        "spo2" to emptyList<Any>(),
                        "nextChangesToken" to null,
                        "usedFallbackWindow" to false,
                    )
                }

                val allowedOrigin = call.argument<String>("originPackage")
                    ?.takeIf { it.isNotBlank() }
                    ?: GalaxyWatchHcMapper.SAMSUNG_HEALTH_PACKAGE
                val ownPackage = context.packageName
                val inputToken = call.argument<String>("changesToken")?.takeIf { it.isNotBlank() }
                val fallbackSinceMs = (call.argument<Any>("fallbackSinceMs") as? Number)?.toLong()
                val now = Instant.now()

                val records = ArrayList<Record>()
                var nextToken: String? = null
                var usedFallback = false

                if (inputToken != null) {
                    try {
                        var token: String = inputToken
                        var hasMore = true
                        var guard = 0
                        while (hasMore && guard < 50) {
                            guard++
                            val resp = client.getChanges(token)
                            if (resp.changesTokenExpired) {
                                usedFallback = true
                                records.clear()
                                break
                            }
                            for (change in resp.changes) {
                                if (change is UpsertionChange) {
                                    val origin = change.record.metadata.dataOrigin.packageName
                                    if (GalaxyWatchHcMapper.isAcceptedOrigin(origin, ownPackage, allowedOrigin)) {
                                        records.add(change.record)
                                    }
                                }
                            }
                            token = resp.nextChangesToken
                            nextToken = token
                            hasMore = resp.hasMore
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Changes token read failed, falling back to 30-day window", e)
                        usedFallback = true
                        records.clear()
                    }
                } else {
                    usedFallback = true
                }

                if (usedFallback) {
                    val windowStart = GalaxyWatchHcMapper.clampWindowStart(fallbackSinceMs, now.toEpochMilli())
                    val filter = TimeRangeFilter.between(windowStart, now)
                    val originFilter = setOf(DataOrigin(allowedOrigin))
                    if (wantHr) records.addAll(readAll(client, HeartRateRecord::class, filter, originFilter))
                    if (wantSleep) records.addAll(readAll(client, SleepSessionRecord::class, filter, originFilter))
                    if (wantSteps) records.addAll(readAll(client, StepsRecord::class, filter, originFilter))
                    if (wantSpo2) records.addAll(readAll(client, OxygenSaturationRecord::class, filter, originFilter))
                    nextToken = try {
                        val activeTypes = buildSet {
                            if (wantHr) add(HeartRateRecord::class)
                            if (wantSleep) add(SleepSessionRecord::class)
                            if (wantSteps) add(StepsRecord::class)
                            if (wantSpo2) add(OxygenSaturationRecord::class)
                        }
                        client.getChangesToken(
                            ChangesTokenRequest(
                                recordTypes = activeTypes,
                                dataOriginFilters = originFilter,
                            ),
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not obtain Health Connect changes token", e)
                        null
                    }
                }

                val hrOut = ArrayList<Map<String, Any>>()
                val sleepOut = ArrayList<Map<String, Any>>()
                val stepsOut = ArrayList<Map<String, Any>>()
                val spo2Out = ArrayList<Map<String, Any>>()

                for (rec in records) {
                    val origin = rec.metadata.dataOrigin.packageName
                    if (!GalaxyWatchHcMapper.isAcceptedOrigin(origin, ownPackage, allowedOrigin)) continue
                    when (rec) {
                        is HeartRateRecord -> if (wantHr) {
                            for (s in rec.samples) {
                                val bpm = s.beatsPerMinute
                                if (bpm in 20..260) {
                                    hrOut.add(
                                        mapOf(
                                            "tsSec" to s.time.epochSecond,
                                            "bpm" to bpm.toInt(),
                                        ),
                                    )
                                }
                            }
                        }
                        is SleepSessionRecord -> if (wantSleep) {
                            for (st in rec.stages) {
                                val name = GalaxyWatchHcMapper.stageName(st.stage) ?: continue
                                val a = st.startTime.epochSecond
                                val b = st.endTime.epochSecond
                                if (b > a) {
                                    sleepOut.add(
                                        mapOf(
                                            "startSec" to a,
                                            "endSec" to b,
                                            "stage" to name,
                                        ),
                                    )
                                }
                            }
                        }
                        is StepsRecord -> if (wantSteps) {
                            val count = rec.count
                            val a = rec.startTime.epochSecond
                            val b = rec.endTime.epochSecond
                            if (count > 0 && b >= a) {
                                stepsOut.add(
                                    mapOf(
                                        "startSec" to a,
                                        "endSec" to b,
                                        "count" to count,
                                    ),
                                )
                            }
                        }
                        is OxygenSaturationRecord -> if (wantSpo2) {
                            val pct = rec.percentage.value
                            if (pct in 50.0..100.0) {
                                spo2Out.add(
                                    mapOf(
                                        "tsSec" to rec.time.epochSecond,
                                        "pct" to pct,
                                    ),
                                )
                            }
                        }
                    }
                }

                mapOf(
                    "ok" to true,
                    "heartRate" to hrOut,
                    "sleepEpochs" to sleepOut,
                    "steps" to stepsOut,
                    "spo2" to spo2Out,
                    "nextChangesToken" to nextToken,
                    "usedFallbackWindow" to usedFallback,
                    "originPackage" to allowedOrigin,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Galaxy Watch Health Connect read failed", error)
                mapOf("ok" to false, "error" to (error.message ?: error.javaClass.simpleName))
            }
        }
    }

    private suspend fun <T : Record> readAll(
        client: HealthConnectClient,
        type: kotlin.reflect.KClass<T>,
        filter: TimeRangeFilter,
        originFilter: Set<DataOrigin>,
    ): List<T> {
        val out = ArrayList<T>()
        var pageToken: String? = null
        var guard = 0
        do {
            guard++
            val resp = client.readRecords(
                ReadRecordsRequest(
                    recordType = type,
                    timeRangeFilter = filter,
                    dataOriginFilter = originFilter,
                    pageToken = pageToken,
                ),
            )
            out.addAll(resp.records)
            pageToken = resp.pageToken
        } while (pageToken != null && guard < 100)
        return out
    }

    internal fun isPackageInstalled(context: Context, pkg: String): Boolean = try {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Exception) {
        false
    }

    internal fun installedVersionName(context: Context, pkg: String): String? = try {
        context.packageManager.getPackageInfo(pkg, 0).versionName
    } catch (_: Exception) {
        null
    }
}
