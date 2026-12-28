package wtf.openstrap.openstrap_edge

import android.content.Context
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Contract fulfilled by either:
 *  - `src/samsungSdk/.../SamsungHealthDataBridgeImpl.kt` (when `samsung-health-data-api*.aar` is present)
 *  - `src/noSamsungSdk/.../SamsungHealthDataBridgeImpl.kt` (when the AAR is absent)
 */
internal interface SamsungHealthDataBridge {
    suspend fun getStatus(context: Context): Map<String, Any?>
    suspend fun requestPermissions(context: Context): Map<String, Any?>
    suspend fun readChanges(context: Context, call: MethodCall): Map<String, Any?>
}

/**
 * Flutter channel bridge for the optional proprietary Samsung Health Data SDK
 * (`android/app/libs/samsung-health-data-api*.aar`).
 *
 * Dart side: `lib/health/galaxy_watch_link.dart`.
 */
object SamsungHealthDataChannel {
    private const val CHANNEL = "openstrap/samsung_health_data"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bridge: SamsungHealthDataBridge = SamsungHealthDataBridgeImpl()

    fun register(engine: FlutterEngine, context: Context) {
        val app = context.applicationContext
        MethodChannel(engine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                scope.launch {
                    try {
                        val response = when (call.method) {
                            "getStatus" -> withContext(Dispatchers.IO) { bridge.getStatus(app) }
                            "requestPermissions" -> bridge.requestPermissions(app)
                            "readChanges" -> withContext(Dispatchers.IO) { bridge.readChanges(app, call) }
                            else -> {
                                result.notImplemented()
                                return@launch
                            }
                        }
                        result.success(response)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        result.success(
                            mapOf(
                                "ok" to false,
                                "error" to (error.message ?: error.javaClass.simpleName),
                            ),
                        )
                    }
                }
            }
    }
}
