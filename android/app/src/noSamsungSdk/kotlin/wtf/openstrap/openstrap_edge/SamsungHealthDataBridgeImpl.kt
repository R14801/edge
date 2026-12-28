package wtf.openstrap.openstrap_edge

import android.content.Context
import android.os.Build
import io.flutter.plugin.common.MethodCall

/**
 * Stub used when `android/app/libs/samsung-health-data-api*.aar` is not
 * present. Reports `sdkBundled = false` so Dart uses Health Connect cleanly.
 */
internal class SamsungHealthDataBridgeImpl : SamsungHealthDataBridge {
    override suspend fun getStatus(context: Context): Map<String, Any?> {
        val installed = HealthConnectGalaxyWatchReader.isPackageInstalled(
            context,
            GalaxyWatchHcMapper.SAMSUNG_HEALTH_PACKAGE,
        )
        val version = HealthConnectGalaxyWatchReader.installedVersionName(
            context,
            GalaxyWatchHcMapper.SAMSUNG_HEALTH_PACKAGE,
        )
        return mapOf(
            "sdkBundled" to false,
            "apiSupported" to (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q),
            "samsungHealthInstalled" to installed,
            "samsungHealthVersion" to version,
            "grantedTypes" to emptyList<String>(),
            "lastErrorCode" to null,
        )
    }

    override suspend fun requestPermissions(context: Context): Map<String, Any?> = mapOf(
        "ok" to false,
        "error" to "sdk_not_bundled",
    )

    override suspend fun readChanges(context: Context, call: MethodCall): Map<String, Any?> = mapOf(
        "ok" to false,
        "error" to "sdk_not_bundled",
    )
}
