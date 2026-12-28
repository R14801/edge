// Galaxy Watch bridge (Stage 1: Health Connect + Stage 2 Data SDK seam).
//
// Coordinates phone-side Samsung Galaxy Watch ingestion with a single owner
// per data type so overlapping Samsung Health Data SDK and Health Connect
// records are NEVER double-counted:
//   * When the optional Samsung Health Data SDK AAR is bundled, running on
//     API 29+, installed, authorized, and free of policy errors (e.g. 2003),
//     it owns the types it grants (plus SDK-only types like skin temperature,
//     sleep score, Energy Score, and body composition).
//   * Health Connect (`openstrap/health_connect_galaxy_watch`) covers any
//     remaining overlapping type (`heart_rate`, `sleep`, `steps`, `spo2`),
//     strictly scoped to `com.sec.android.app.shealth` within the standard
//     30-day foreground window (no background/history Play declarations).
//   * HRV / RR intervals, respiratory rate, and stress are NOT emitted by
//     either phone-side route; they stay absent until Stage 3 (Wear OS
//     companion app with Samsung Health Sensor SDK) supplies real IBI beats.
//
// Invariants preserved:
//   * `galaxy_watch` stays out of `kDerivableSources` and default-off (R6).
//   * Commit-before-cursor-advance: SQLite writes land under `ResetGate`
//     before any Health Connect token or SDK timestamp cursor advances.
//   * Local day labels via `dayLabelOf()` for daily steps / SpO2 rollups.
//   * Sticky sync guard always cleared in `finally`.

import 'dart:io' show Platform;

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:health/health.dart';

import '../ble/adapters/_registry.dart' show TimeAnchor, kGalaxyWatchId;
import '../ble/adapters/adapter.dart' show NeutralSample;
import '../compute/inputs/canonical.dart' show pairedRowOf;
import '../compute/vendor_sleep.dart' show VendorEpoch;
import '../data/day_label.dart' show dayLabelOf;
import '../data/db.dart';
import '../data/observation.dart';
import '../sync/reset_gate.dart';

/// Stable `device.id` prefix for a linked Galaxy Watch row.
const String kGalaxyWatchDevicePrefix = 'galaxy_watch:';

/// Attribution label shown beside vendor-computed Samsung Health scalars.
const String kSamsungHealthAttribution = 'Samsung Health';

/// Default Samsung Health package name used for Health Connect origin filters.
const String kSamsungHealthPackage = 'com.sec.android.app.shealth';

/// Health Connect read window ceiling without `READ_HEALTH_DATA_HISTORY`.
const Duration kGalaxyWatchHcMaxWindow = Duration(days: 30);

/// Cursor keys (suffixed with `:<deviceId>`).
String _hcTokenCursor(String deviceId) => 'galaxy_watch_hc_token:$deviceId';
String _hcLastTsCursor(String deviceId) => 'galaxy_watch_hc_last_ts:$deviceId';
String _shealthSinceCursor(String deviceId) =>
    'galaxy_watch_shealth_since:$deviceId';
String _lastSyncCursor(String deviceId) => 'galaxy_watch_last_sync:$deviceId';

/// Status of the Health Connect read layer.
@immutable
class GalaxyWatchHcStatus {
  const GalaxyWatchHcStatus({
    required this.available,
    required this.status,
    required this.samsungHealthInstalled,
    this.samsungHealthVersion,
    this.grantedPermissions = const <String>{},
  });

  final bool available;

  /// `'available' | 'needsUpdate' | 'unavailable' | 'unsupportedPlatform'`.
  final String status;
  final bool samsungHealthInstalled;
  final String? samsungHealthVersion;

  /// Subset of `{'heart_rate', 'sleep', 'steps', 'spo2'}`.
  final Set<String> grantedPermissions;

  static const GalaxyWatchHcStatus unavailable = GalaxyWatchHcStatus(
    available: false,
    status: 'unavailable',
    samsungHealthInstalled: false,
  );
}

/// Status of the optional Samsung Health Data SDK AAR layer.
@immutable
class GalaxyWatchSdkStatus {
  const GalaxyWatchSdkStatus({
    required this.sdkBundled,
    required this.apiSupported,
    required this.samsungHealthInstalled,
    this.samsungHealthVersion,
    this.grantedTypes = const <String>{},
    this.lastErrorCode,
  });

  final bool sdkBundled;
  final bool apiSupported;
  final bool samsungHealthInstalled;
  final String? samsungHealthVersion;
  final Set<String> grantedTypes;

  /// Non-null when Samsung Health refused access (e.g. `'2003'` policy mismatch).
  final String? lastErrorCode;

  bool get usable =>
      sdkBundled &&
      apiSupported &&
      samsungHealthInstalled &&
      lastErrorCode != '2003';

  static const GalaxyWatchSdkStatus unbundled = GalaxyWatchSdkStatus(
    sdkBundled: false,
    apiSupported: false,
    samsungHealthInstalled: false,
  );
}

/// Combined status surfaced in Devices and the link sheet.
@immutable
class GalaxyWatchStatus {
  const GalaxyWatchStatus({
    required this.platformSupported,
    required this.healthConnect,
    required this.samsungSdk,
    this.lastSyncAtSec,
  });

  final bool platformSupported;
  final GalaxyWatchHcStatus healthConnect;
  final GalaxyWatchSdkStatus samsungSdk;
  final int? lastSyncAtSec;

  bool get hasAnyGrant =>
      healthConnect.grantedPermissions.isNotEmpty ||
      (samsungSdk.usable && samsungSdk.grantedTypes.isNotEmpty);

  static const GalaxyWatchStatus unsupportedPlatform = GalaxyWatchStatus(
    platformSupported: false,
    healthConnect: GalaxyWatchHcStatus(
      available: false,
      status: 'unsupportedPlatform',
      samsungHealthInstalled: false,
    ),
    samsungSdk: GalaxyWatchSdkStatus.unbundled,
  );
}

/// Which route owns each overlapping data type for one sync pass.
@immutable
class GalaxyWatchSourcePlan {
  const GalaxyWatchSourcePlan({
    required this.sdkTypes,
    required this.hcTypes,
  });

  final Set<String> sdkTypes;
  final Set<String> hcTypes;

  static const Set<String> overlappingTypes = <String>{
    'heart_rate',
    'sleep',
    'steps',
    'spo2',
  };
}

/// Single-owner arbitration between Samsung Health Data SDK and Health Connect.
/// Overlapping types granted by a usable Data SDK are explicitly excluded from
/// Health Connect so nothing is ever read or counted twice.
GalaxyWatchSourcePlan selectGalaxyWatchSources(GalaxyWatchStatus status) {
  final sdkOwned = <String>{
    if (status.samsungSdk.usable) ...status.samsungSdk.grantedTypes,
  };
  final hcOwned = <String>{
    if (status.healthConnect.available)
      for (final t in status.healthConnect.grantedPermissions)
        if (!sdkOwned.contains(t)) t,
  };
  return GalaxyWatchSourcePlan(sdkTypes: sdkOwned, hcTypes: hcOwned);
}

/// Raw heart-rate sample decoded from Health Connect or Samsung Data SDK.
@immutable
class GalaxyWatchHrSample {
  const GalaxyWatchHrSample({required this.tsSec, required this.bpm});
  final int tsSec;
  final int bpm;
}

/// Raw step interval decoded from Health Connect or Samsung Data SDK.
@immutable
class GalaxyWatchStepInterval {
  const GalaxyWatchStepInterval({
    required this.startSec,
    required this.endSec,
    required this.count,
  });
  final int startSec;
  final int endSec;
  final int count;
}

/// Raw SpO2 reading decoded from Health Connect or Samsung Data SDK.
@immutable
class GalaxyWatchSpo2Reading {
  const GalaxyWatchSpo2Reading({required this.tsSec, required this.pct});
  final int tsSec;
  final double pct;
}

/// Raw skin-temperature sample in absolute degrees Celsius (Samsung Data SDK only).
@immutable
class GalaxyWatchSkinTempSample {
  const GalaxyWatchSkinTempSample({required this.tsSec, required this.tempC});
  final int tsSec;
  final double tempC;
}

/// Normalized batch returned by either phone-side native bridge.
@immutable
class GalaxyWatchBatch {
  const GalaxyWatchBatch({
    this.ok = true,
    this.error,
    this.heartRate = const <GalaxyWatchHrSample>[],
    this.sleepEpochs = const <VendorEpoch>[],
    this.steps = const <GalaxyWatchStepInterval>[],
    this.spo2 = const <GalaxyWatchSpo2Reading>[],
    this.skinTemp = const <GalaxyWatchSkinTempSample>[],
    this.extraObservations = const <Observation>[],
    this.nextChangesToken,
    this.nextSinceMs,
    this.usedFallbackWindow = false,
  });

  final bool ok;
  final String? error;
  final List<GalaxyWatchHrSample> heartRate;
  final List<VendorEpoch> sleepEpochs;
  final List<GalaxyWatchStepInterval> steps;
  final List<GalaxyWatchSpo2Reading> spo2;
  final List<GalaxyWatchSkinTempSample> skinTemp;
  final List<Observation> extraObservations;
  final String? nextChangesToken;
  final int? nextSinceMs;
  final bool usedFallbackWindow;
}

/// Outcome of one [GalaxyWatchLink.sync] pass.
@immutable
class GalaxyWatchSyncReport {
  const GalaxyWatchSyncReport({
    required this.ok,
    this.hrSamples = 0,
    this.sleepEpochs = 0,
    this.observations = 0,
    this.error,
  });

  final bool ok;
  final int hrSamples;
  final int sleepEpochs;
  final int observations;
  final String? error;
}

/// Seam over the two Android method channels + permission request so unit tests
/// run deterministically without a real device.
abstract class GalaxyWatchBridge {
  Future<GalaxyWatchHcStatus> getHealthConnectStatus();
  Future<GalaxyWatchSdkStatus> getSamsungSdkStatus();
  Future<bool> requestHealthConnectPermissions();
  Future<bool> requestSamsungSdkPermissions();
  Future<GalaxyWatchBatch> readHealthConnectChanges({
    String? changesToken,
    int? fallbackSinceMs,
    required Set<String> types,
  });
  Future<GalaxyWatchBatch> readSamsungSdkChanges({
    int? sinceMs,
    required Set<String> types,
  });
}

class MethodChannelGalaxyWatchBridge implements GalaxyWatchBridge {
  MethodChannelGalaxyWatchBridge({
    MethodChannel? hcChannel,
    MethodChannel? sdkChannel,
    Health? health,
  })  : _hcChannel =
            hcChannel ?? const MethodChannel('openstrap/health_connect_galaxy_watch'),
        _sdkChannel =
            sdkChannel ?? const MethodChannel('openstrap/samsung_health_data'),
        _health = health;

  final MethodChannel _hcChannel;
  final MethodChannel _sdkChannel;
  final Health? _health;

  static const List<HealthDataType> _hcReadTypes = <HealthDataType>[
    HealthDataType.HEART_RATE,
    HealthDataType.SLEEP_SESSION,
    HealthDataType.STEPS,
    HealthDataType.BLOOD_OXYGEN,
  ];

  @override
  Future<GalaxyWatchHcStatus> getHealthConnectStatus() async {
    try {
      final raw = await _hcChannel.invokeMapMethod<Object?, Object?>('getStatus');
      if (raw == null) return GalaxyWatchHcStatus.unavailable;
      final perms = <String>{
        for (final p in (raw['grantedPermissions'] as List? ?? const []))
          if (p is String) p,
      };
      return GalaxyWatchHcStatus(
        available: raw['healthConnectAvailable'] == true,
        status: raw['healthConnectStatus'] as String? ?? 'unavailable',
        samsungHealthInstalled: raw['samsungHealthInstalled'] == true,
        samsungHealthVersion: raw['samsungHealthVersion'] as String?,
        grantedPermissions: perms,
      );
    } catch (e) {
      debugPrint('[galaxy_watch] HC status failed: $e');
      return GalaxyWatchHcStatus.unavailable;
    }
  }

  @override
  Future<GalaxyWatchSdkStatus> getSamsungSdkStatus() async {
    try {
      final raw = await _sdkChannel.invokeMapMethod<Object?, Object?>('getStatus');
      if (raw == null) return GalaxyWatchSdkStatus.unbundled;
      final types = <String>{
        for (final t in (raw['grantedTypes'] as List? ?? const []))
          if (t is String) t,
      };
      return GalaxyWatchSdkStatus(
        sdkBundled: raw['sdkBundled'] == true,
        apiSupported: raw['apiSupported'] == true,
        samsungHealthInstalled: raw['samsungHealthInstalled'] == true,
        samsungHealthVersion: raw['samsungHealthVersion'] as String?,
        grantedTypes: types,
        lastErrorCode: raw['lastErrorCode'] as String?,
      );
    } catch (e) {
      debugPrint('[galaxy_watch] Samsung SDK status failed: $e');
      return GalaxyWatchSdkStatus.unbundled;
    }
  }

  @override
  Future<bool> requestHealthConnectPermissions() async {
    try {
      final h = _health ?? Health();
      await h.configure();
      final perms = [for (final _ in _hcReadTypes) HealthDataAccess.READ];
      return await h.requestAuthorization(_hcReadTypes, permissions: perms);
    } catch (e) {
      debugPrint('[galaxy_watch] HC permission request failed: $e');
      return false;
    }
  }

  @override
  Future<bool> requestSamsungSdkPermissions() async {
    try {
      final raw = await _sdkChannel
          .invokeMapMethod<Object?, Object?>('requestPermissions');
      return raw?['ok'] == true;
    } catch (e) {
      debugPrint('[galaxy_watch] Samsung SDK permission request failed: $e');
      return false;
    }
  }

  @override
  Future<GalaxyWatchBatch> readHealthConnectChanges({
    String? changesToken,
    int? fallbackSinceMs,
    required Set<String> types,
  }) async {
    try {
      final raw = await _hcChannel.invokeMapMethod<Object?, Object?>(
        'readChanges',
        <String, Object?>{
          'changesToken': changesToken,
          'fallbackSinceMs': fallbackSinceMs,
          'originPackage': kSamsungHealthPackage,
          'includeHeartRate': types.contains('heart_rate'),
          'includeSleep': types.contains('sleep'),
          'includeSteps': types.contains('steps'),
          'includeSpo2': types.contains('spo2'),
        },
      );
      return parseGalaxyWatchBatch(raw);
    } catch (e) {
      return GalaxyWatchBatch(ok: false, error: '$e');
    }
  }

  @override
  Future<GalaxyWatchBatch> readSamsungSdkChanges({
    int? sinceMs,
    required Set<String> types,
  }) async {
    try {
      final raw = await _sdkChannel.invokeMapMethod<Object?, Object?>(
        'readChanges',
        <String, Object?>{
          'sinceMs': sinceMs,
          'types': types.toList(growable: false),
        },
      );
      return parseGalaxyWatchBatch(raw);
    } catch (e) {
      return GalaxyWatchBatch(ok: false, error: '$e');
    }
  }
}

/// Pure parser for native `readChanges` payloads; drops malformed or
/// out-of-range records instead of clamping or inventing defaults.
@visibleForTesting
GalaxyWatchBatch parseGalaxyWatchBatch(Map<Object?, Object?>? raw) {
  if (raw == null) {
    return const GalaxyWatchBatch(ok: false, error: 'empty_response');
  }
  if (raw['ok'] != true) {
    return GalaxyWatchBatch(
      ok: false,
      error: raw['error'] as String? ?? 'read_failed',
    );
  }
  final hr = <GalaxyWatchHrSample>[];
  for (final item in (raw['heartRate'] as List? ?? const [])) {
    if (item is! Map) continue;
    final ts = (item['tsSec'] as num?)?.toInt();
    final bpm = (item['bpm'] as num?)?.toInt();
    if (ts == null || ts <= 0 || bpm == null || bpm < 20 || bpm > 260) continue;
    hr.add(GalaxyWatchHrSample(tsSec: ts, bpm: bpm));
  }
  final epochs = <VendorEpoch>[];
  for (final item in (raw['sleepEpochs'] as List? ?? const [])) {
    if (item is! Map) continue;
    final a = (item['startSec'] as num?)?.toInt();
    final b = (item['endSec'] as num?)?.toInt();
    final stage = item['stage'] as String?;
    if (a == null || b == null || a <= 0 || b <= a) continue;
    if (stage != 'wake' &&
        stage != 'light' &&
        stage != 'deep' &&
        stage != 'rem') {
      continue;
    }
    epochs.add(VendorEpoch(a, b, stage!));
  }
  final steps = <GalaxyWatchStepInterval>[];
  for (final item in (raw['steps'] as List? ?? const [])) {
    if (item is! Map) continue;
    final a = (item['startSec'] as num?)?.toInt();
    final b = (item['endSec'] as num?)?.toInt();
    final count = (item['count'] as num?)?.toInt();
    if (a == null || b == null || a <= 0 || b < a || count == null || count <= 0) {
      continue;
    }
    steps.add(GalaxyWatchStepInterval(startSec: a, endSec: b, count: count));
  }
  final spo2 = <GalaxyWatchSpo2Reading>[];
  for (final item in (raw['spo2'] as List? ?? const [])) {
    if (item is! Map) continue;
    final ts = (item['tsSec'] as num?)?.toInt();
    final pct = (item['pct'] as num?)?.toDouble();
    if (ts == null || ts <= 0 || pct == null || pct.isNaN || pct < 50 || pct > 100) {
      continue;
    }
    spo2.add(GalaxyWatchSpo2Reading(tsSec: ts, pct: pct));
  }
  final skinTemp = <GalaxyWatchSkinTempSample>[];
  for (final item in (raw['skinTemp'] as List? ?? const [])) {
    if (item is! Map) continue;
    final ts = (item['tsSec'] as num?)?.toInt();
    final c = (item['tempC'] as num?)?.toDouble();
    if (ts == null || ts <= 0 || c == null || c.isNaN || c < 20 || c > 45) {
      continue;
    }
    skinTemp.add(GalaxyWatchSkinTempSample(tsSec: ts, tempC: c));
  }
  final vendorObs = <Observation>[];
  for (final item in (raw['vendorObservations'] as List? ?? const [])) {
    if (item is! Map) continue;
    final ts = (item['tsSec'] as num?)?.toInt();
    final val = (item['value'] as num?)?.toDouble();
    final key = item['key'] as String?;
    final vendorKey = item['vendorKey'] as String?;
    final unit = item['unit'] as String?;
    if (ts == null || ts <= 0 || val == null || val.isNaN || val.isInfinite) {
      continue;
    }
    if ((key == null || key.isEmpty) &&
        (vendorKey == null || vendorKey.isEmpty)) {
      continue;
    }
    vendorObs.add(
      Observation(
        sourceKind: ObservationSource.vendor,
        key: key,
        vendorKey: vendorKey,
        value: val,
        unit: unit,
        attribution: kSamsungHealthAttribution,
        at: DateTime.fromMillisecondsSinceEpoch(ts * 1000),
      ),
    );
  }
  return GalaxyWatchBatch(
    ok: true,
    heartRate: hr,
    sleepEpochs: epochs,
    steps: steps,
    spo2: spo2,
    skinTemp: skinTemp,
    extraObservations: vendorObs,
    nextChangesToken: raw['nextChangesToken'] as String?,
    nextSinceMs: (raw['nextSinceMs'] as num?)?.toInt(),
    usedFallbackWindow: raw['usedFallbackWindow'] == true,
  );
}

/// Deduplicates identical step intervals and sums counts per LOCAL calendar day.
@visibleForTesting
List<Observation> aggregateDailySteps(List<GalaxyWatchStepInterval> intervals) {
  final seen = <(int, int, int)>{};
  final byDay = <String, int>{};
  final latestTs = <String, int>{};
  for (final s in intervals) {
    if (s.startSec <= 0 || s.endSec < s.startSec || s.count <= 0) continue;
    if (!seen.add((s.startSec, s.endSec, s.count))) continue;
    final day = dayLabelOf(DateTime.fromMillisecondsSinceEpoch(s.endSec * 1000));
    byDay[day] = (byDay[day] ?? 0) + s.count;
    final prev = latestTs[day] ?? 0;
    if (s.endSec > prev) latestTs[day] = s.endSec;
  }
  return [
    for (final e in byDay.entries)
      Observation(
        sourceKind: ObservationSource.vendor,
        key: 'steps',
        value: e.value,
        unit: 'steps',
        attribution: kSamsungHealthAttribution,
        at: DateTime.fromMillisecondsSinceEpoch(latestTs[e.key]! * 1000),
      ),
  ];
}

/// Averages SpO2 readings per LOCAL calendar day. Empty input emits nothing.
@visibleForTesting
List<Observation> aggregateDailySpo2(List<GalaxyWatchSpo2Reading> readings) {
  final seen = <(int, double)>{};
  final sumByDay = <String, double>{};
  final countByDay = <String, int>{};
  final latestTs = <String, int>{};
  for (final r in readings) {
    if (r.tsSec <= 0 || r.pct.isNaN || r.pct < 50 || r.pct > 100) continue;
    if (!seen.add((r.tsSec, r.pct))) continue;
    final day = dayLabelOf(DateTime.fromMillisecondsSinceEpoch(r.tsSec * 1000));
    sumByDay[day] = (sumByDay[day] ?? 0) + r.pct;
    countByDay[day] = (countByDay[day] ?? 0) + 1;
    final prev = latestTs[day] ?? 0;
    if (r.tsSec > prev) latestTs[day] = r.tsSec;
  }
  return [
    for (final e in sumByDay.entries)
      Observation(
        sourceKind: ObservationSource.vendor,
        vendorKey: 'spo2_avg',
        value: e.value / countByDay[e.key]!,
        unit: '%',
        attribution: kSamsungHealthAttribution,
        at: DateTime.fromMillisecondsSinceEpoch(latestTs[e.key]! * 1000),
      ),
  ];
}

/// Singleton host for a linked Samsung Galaxy Watch.
class GalaxyWatchLink {
  GalaxyWatchLink({
    GalaxyWatchBridge? bridge,
    bool Function()? isAndroid,
    DateTime Function()? now,
  })  : _bridge = bridge ?? MethodChannelGalaxyWatchBridge(),
        _isAndroid = isAndroid ?? (() => Platform.isAndroid),
        _now = now ?? DateTime.now;

  static final GalaxyWatchLink instance = GalaxyWatchLink();

  final GalaxyWatchBridge _bridge;
  final bool Function() _isAndroid;
  final DateTime Function() _now;

  bool _syncing = false;
  int _forgets = 0;

  /// Latest sync report for UI feedback, or null before the first run.
  final ValueNotifier<GalaxyWatchSyncReport?> lastReport = ValueNotifier(null);

  bool get isSyncing => _syncing;

  /// The `device` row for a linked Galaxy Watch, or null.
  static Future<Map<String, Object?>?> pairedRow() =>
      pairedRowOf(kGalaxyWatchId);

  /// Current status across Health Connect and the optional Samsung Data SDK.
  Future<GalaxyWatchStatus> getStatus() async {
    if (!_isAndroid()) return GalaxyWatchStatus.unsupportedPlatform;
    final hc = await _bridge.getHealthConnectStatus();
    final sdk = await _bridge.getSamsungSdkStatus();
    final row = await pairedRow();
    int? lastSync;
    if (row != null && row['id'] is String) {
      final raw = await LocalDb.getCursor(_lastSyncCursor(row['id']! as String));
      lastSync = raw == null ? null : int.tryParse(raw);
    }
    return GalaxyWatchStatus(
      platformSupported: true,
      healthConnect: hc,
      samsungSdk: sdk,
      lastSyncAtSec: lastSync,
    );
  }

  Future<bool> requestHealthConnectPermissions() async {
    if (!_isAndroid()) return false;
    return _bridge.requestHealthConnectPermissions();
  }

  Future<bool> requestSamsungSdkPermissions() async {
    if (!_isAndroid()) return false;
    return _bridge.requestSamsungSdkPermissions();
  }

  /// Create/refresh the linked Galaxy Watch row in `device`. Leaves
  /// `wearable_enabled:galaxy_watch` untouched (default-off per rule R6).
  Future<String> link({String label = 'Galaxy Watch'}) async {
    final id = '${kGalaxyWatchDevicePrefix}primary';
    await LocalDb.upsertDevice(
      id: id,
      adapterId: kGalaxyWatchId,
      remoteId: kSamsungHealthPackage,
      label: label,
      tier: 'wristOptical',
    );
    return id;
  }

  /// Unlink a Galaxy Watch row and drop its sync cursors. Historical rows keep
  /// their `device_id` and remain on the phone, matching other secondary links.
  static Future<bool> forget(String id) async {
    if (id == LocalDb.kPrimaryDeviceId) {
      debugPrint('[galaxy_watch] refusing to forget primary band from here.');
      return false;
    }
    instance._forgets++;
    await LocalDb.deleteCursor(_hcTokenCursor(id));
    await LocalDb.deleteCursor(_hcLastTsCursor(id));
    await LocalDb.deleteCursor(_shealthSinceCursor(id));
    await LocalDb.deleteCursor(_lastSyncCursor(id));
    await LocalDb.deleteDevice(id);
    return true;
  }

  /// Stop any in-flight work during data reset.
  Future<void> stop() async {
    _forgets++;
  }

  /// Pull new Galaxy Watch data through the single-owner plan. Safe to call
  /// headless from `syncPairedSensors()`: no-ops when unpaired or non-Android
  /// and never throws.
  Future<bool> sync() async {
    final report = await syncWithReport();
    return report.ok;
  }

  Future<GalaxyWatchSyncReport> syncWithReport() async {
    if (!_isAndroid()) {
      return const GalaxyWatchSyncReport(ok: true);
    }
    final row = await pairedRow();
    final deviceId = row?['id'] as String?;
    if (deviceId == null || deviceId.isEmpty) {
      return const GalaxyWatchSyncReport(ok: true);
    }
    if (_syncing) {
      return const GalaxyWatchSyncReport(ok: false, error: 'sync_in_progress');
    }
    _syncing = true;
    final startForgets = _forgets;
    final resetGen = ResetGate.generation;
    try {
      final status = await getStatus();
      final plan = selectGalaxyWatchSources(status);
      if (plan.sdkTypes.isEmpty && plan.hcTypes.isEmpty) {
        final r = const GalaxyWatchSyncReport(
          ok: false,
          error: 'no_permissions_granted',
        );
        lastReport.value = r;
        return r;
      }

      final nowMs = _now().millisecondsSinceEpoch;
      final floorMs = nowMs - kGalaxyWatchHcMaxWindow.inMilliseconds;

      GalaxyWatchBatch? sdkBatch;
      if (plan.sdkTypes.isNotEmpty) {
        final rawSince = await LocalDb.getCursor(_shealthSinceCursor(deviceId));
        final sinceMs = int.tryParse(rawSince ?? '') ?? floorMs;
        sdkBatch = await _bridge.readSamsungSdkChanges(
          sinceMs: sinceMs < floorMs ? floorMs : sinceMs,
          types: plan.sdkTypes,
        );
      }

      // If Data SDK failed (e.g. policy error 2003), fall back per-type to HC.
      final effectiveHcTypes = <String>{
        ...plan.hcTypes,
        if (sdkBatch != null && !sdkBatch.ok && status.healthConnect.available)
          for (final t in status.healthConnect.grantedPermissions)
            if (GalaxyWatchSourcePlan.overlappingTypes.contains(t)) t,
      };

      GalaxyWatchBatch? hcBatch;
      if (effectiveHcTypes.isNotEmpty) {
        final token = await LocalDb.getCursor(_hcTokenCursor(deviceId));
        final rawSince = await LocalDb.getCursor(_hcLastTsCursor(deviceId));
        final parsedSince = int.tryParse(rawSince ?? '');
        final fallbackSinceMs =
            parsedSince == null || parsedSince < floorMs ? floorMs : parsedSince;
        hcBatch = await _bridge.readHealthConnectChanges(
          changesToken: token,
          fallbackSinceMs: fallbackSinceMs,
          types: effectiveHcTypes,
        );
      }

      final activeBatches = <GalaxyWatchBatch>[
        if (sdkBatch != null && sdkBatch.ok) sdkBatch,
        if (hcBatch != null && hcBatch.ok) hcBatch,
      ];
      if (activeBatches.isEmpty) {
        final err = hcBatch?.error ?? sdkBatch?.error ?? 'read_failed';
        final r = GalaxyWatchSyncReport(ok: false, error: err);
        lastReport.value = r;
        return r;
      }

      final hrMap = <int, int>{};
      final tempMap = <int, double>{};
      final epochs = <VendorEpoch>[];
      final stepIntervals = <GalaxyWatchStepInterval>[];
      final spo2Readings = <GalaxyWatchSpo2Reading>[];
      final extraObs = <Observation>[];

      for (final b in activeBatches) {
        for (final s in b.heartRate) {
          hrMap[s.tsSec] = s.bpm;
        }
        for (final t in b.skinTemp) {
          tempMap[t.tsSec] = t.tempC;
        }
        epochs.addAll(b.sleepEpochs);
        stepIntervals.addAll(b.steps);
        spo2Readings.addAll(b.spo2);
        extraObs.addAll(b.extraObservations);
      }

      final allTs = <int>{...hrMap.keys, ...tempMap.keys}.toList()..sort();
      final neutrals = [
        for (final ts in allTs)
          NeutralSample(
            anchor: TimeAnchor.measured,
            tsEpoch: ts,
            hr: hrMap[ts],
            skinTempC: tempMap[ts],
          ),
      ];
      final obs = <Observation>[
        ...aggregateDailySteps(stepIntervals),
        ...aggregateDailySpo2(spo2Readings),
        ...extraObs,
      ];

      // COMMIT-BEFORE-CURSOR-ADVANCE: every durable write runs under the
      // reset commit gate before any cursor is updated.
      if (neutrals.isNotEmpty) {
        await LocalDb.commitSyncBatch(
          const [],
          const [],
          neutrals: neutrals,
          deviceId: deviceId,
          deviceFamily: kGalaxyWatchId,
          resetGeneration: resetGen,
        );
      }
      if (epochs.isNotEmpty) {
        epochs.sort((a, b) => a.startSec.compareTo(b.startSec));
        await LocalDb.putVendorSleepEpochs(
          epochs,
          deviceId: deviceId,
          source: kGalaxyWatchId,
          wholeNights: true,
          resetGeneration: resetGen,
        );
      }
      if (obs.isNotEmpty) {
        await LocalDb.putObservations(
          obs,
          deviceId: deviceId,
          resetGeneration: resetGen,
        );
      }

      if (startForgets != _forgets || ResetGate.changedSince(resetGen)) {
        final r = const GalaxyWatchSyncReport(ok: false, error: 'interrupted');
        lastReport.value = r;
        return r;
      }

      if (hcBatch != null && hcBatch.ok) {
        if (hcBatch.nextChangesToken != null &&
            hcBatch.nextChangesToken!.isNotEmpty) {
          await LocalDb.setCursor(
            _hcTokenCursor(deviceId),
            hcBatch.nextChangesToken!,
          );
        }
        await LocalDb.setCursor(_hcLastTsCursor(deviceId), '$nowMs');
      }
      if (sdkBatch != null && sdkBatch.ok) {
        final nextSince = sdkBatch.nextSinceMs ?? nowMs;
        await LocalDb.setCursor(_shealthSinceCursor(deviceId), '$nextSince');
      }
      await LocalDb.setCursor(_lastSyncCursor(deviceId), '${nowMs ~/ 1000}');

      final r = GalaxyWatchSyncReport(
        ok: true,
        hrSamples: neutrals.length,
        sleepEpochs: epochs.length,
        observations: obs.length,
      );
      lastReport.value = r;
      return r;
    } catch (e) {
      debugPrint('[galaxy_watch] sync failed: $e');
      final r = GalaxyWatchSyncReport(ok: false, error: '$e');
      lastReport.value = r;
      return r;
    } finally {
      _syncing = false;
    }
  }
}
