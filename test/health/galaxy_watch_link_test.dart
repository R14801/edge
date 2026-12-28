import 'package:flutter_test/flutter_test.dart';
import 'package:openstrap_edge/ble/adapters/_registry.dart'
    show
        DeviceCategory,
        categoryOf,
        declaredSignals,
        kBandRegistry,
        kGalaxyWatchId,
        kHealthStoreLabels;
import 'package:openstrap_edge/ble/adapters/signals.dart' show InputSignal;
import 'package:openstrap_edge/compute/vendor_sleep.dart' show VendorEpoch;
import 'package:openstrap_edge/data/day_label.dart' show dayLabelOf;
import 'package:openstrap_edge/data/db.dart' show LocalDb, kDerivableSources;
import 'package:openstrap_edge/health/galaxy_watch_link.dart';
import 'package:path/path.dart' as p;
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

class _FakeBridge implements GalaxyWatchBridge {
  GalaxyWatchHcStatus hcStatus = const GalaxyWatchHcStatus(
    available: true,
    status: 'available',
    samsungHealthInstalled: true,
    grantedPermissions: {'heart_rate', 'sleep', 'steps', 'spo2'},
  );
  GalaxyWatchSdkStatus sdkStatus = GalaxyWatchSdkStatus.unbundled;
  GalaxyWatchWearStatus wearStatus = GalaxyWatchWearStatus.unavailable;

  GalaxyWatchBatch hcBatch = const GalaxyWatchBatch(ok: true);
  GalaxyWatchBatch sdkBatch = const GalaxyWatchBatch(ok: false, error: 'sdk_not_bundled');
  List<GalaxyWatchWearBatch> wearBatches = const [];
  final List<(int seqId, String nodeId)> ackedWear = <(int, String)>[];
  Future<void> Function(int seqId, String nodeId)? onAck;

  Set<String>? lastHcTypes;
  Set<String>? lastSdkTypes;
  String? lastHcToken;
  int? lastHcSinceMs;
  bool throwOnHcRead = false;

  @override
  Future<GalaxyWatchHcStatus> getHealthConnectStatus() async => hcStatus;

  @override
  Future<GalaxyWatchSdkStatus> getSamsungSdkStatus() async => sdkStatus;

  @override
  Future<GalaxyWatchWearStatus> getWearStatus() async => wearStatus;

  @override
  Future<bool> requestHealthConnectPermissions() async => true;

  @override
  Future<bool> requestSamsungSdkPermissions() async => sdkStatus.usable;

  @override
  Future<GalaxyWatchBatch> readHealthConnectChanges({
    String? changesToken,
    int? fallbackSinceMs,
    required Set<String> types,
  }) async {
    lastHcToken = changesToken;
    lastHcSinceMs = fallbackSinceMs;
    lastHcTypes = types;
    if (throwOnHcRead) {
      throw StateError('hc boom');
    }
    return hcBatch;
  }

  @override
  Future<GalaxyWatchBatch> readSamsungSdkChanges({
    int? sinceMs,
    required Set<String> types,
  }) async {
    lastSdkTypes = types;
    return sdkBatch;
  }

  @override
  Future<List<GalaxyWatchWearBatch>> drainWearBatches({int limit = 50}) async =>
      List<GalaxyWatchWearBatch>.of(wearBatches);

  @override
  Future<bool> ackWearBatch({required int seqId, required String nodeId}) async {
    if (onAck != null) {
      await onAck!(seqId, nodeId);
    }
    ackedWear.add((seqId, nodeId));
    return true;
  }
}

void main() {
  sqfliteFfiInit();
  databaseFactory = databaseFactoryFfi;

  group('registry & honesty invariants', () {
    test('stays outside kBandRegistry and kDerivableSources', () {
      expect(kBandRegistry.any((e) => e.id == kGalaxyWatchId), isFalse);
      expect(kDerivableSources.contains(kGalaxyWatchId), isFalse);
      expect(categoryOf(kGalaxyWatchId), DeviceCategory.wearable);
      expect(kHealthStoreLabels[kGalaxyWatchId], 'Galaxy Watch');
    });

    test('declares only signals delivered in Stage 1', () {
      final signals = declaredSignals(kGalaxyWatchId);
      expect(signals, containsAll(<InputSignal>[
        InputSignal.hrSparse,
        InputSignal.steps,
        InputSignal.deviceStages,
        InputSignal.deviceSpo2,
        InputSignal.vendorScalars,
      ]));
      expect(signals, isNot(contains(InputSignal.rrIntervals)));
      expect(signals, isNot(contains(InputSignal.deviceHrv)));
      expect(signals, isNot(contains(InputSignal.deviceResp)));
      expect(signals, isNot(contains(InputSignal.deviceStress)));
      expect(signals, isNot(contains(InputSignal.skinTempC)));
    });
  });

  group('single-owner source arbitration', () {
    test('uses Health Connect for all granted types when SDK is unbundled', () {
      final plan = selectGalaxyWatchSources(const GalaxyWatchStatus(
        platformSupported: true,
        healthConnect: GalaxyWatchHcStatus(
          available: true,
          status: 'available',
          samsungHealthInstalled: true,
          grantedPermissions: {'heart_rate', 'sleep', 'steps', 'spo2'},
        ),
        samsungSdk: GalaxyWatchSdkStatus.unbundled,
      ));
      expect(plan.sdkTypes, isEmpty);
      expect(plan.hcTypes, {'heart_rate', 'sleep', 'steps', 'spo2'});
    });

    test('excludes SDK-owned overlapping types from Health Connect', () {
      final plan = selectGalaxyWatchSources(const GalaxyWatchStatus(
        platformSupported: true,
        healthConnect: GalaxyWatchHcStatus(
          available: true,
          status: 'available',
          samsungHealthInstalled: true,
          grantedPermissions: {'heart_rate', 'sleep', 'steps', 'spo2'},
        ),
        samsungSdk: GalaxyWatchSdkStatus(
          sdkBundled: true,
          apiSupported: true,
          samsungHealthInstalled: true,
          grantedTypes: {'heart_rate', 'sleep', 'skin_temp'},
        ),
      ));
      expect(plan.sdkTypes, {'heart_rate', 'sleep', 'skin_temp'});
      expect(plan.hcTypes, {'steps', 'spo2'});
    });

    test('falls back completely to Health Connect on Samsung policy error 2003', () {
      final plan = selectGalaxyWatchSources(const GalaxyWatchStatus(
        platformSupported: true,
        healthConnect: GalaxyWatchHcStatus(
          available: true,
          status: 'available',
          samsungHealthInstalled: true,
          grantedPermissions: {'heart_rate', 'sleep', 'steps', 'spo2'},
        ),
        samsungSdk: GalaxyWatchSdkStatus(
          sdkBundled: true,
          apiSupported: true,
          samsungHealthInstalled: true,
          grantedTypes: {'heart_rate', 'sleep', 'skin_temp'},
          lastErrorCode: '2003',
        ),
      ));
      expect(plan.sdkTypes, isEmpty);
      expect(plan.hcTypes, {'heart_rate', 'sleep', 'steps', 'spo2'});
    });
  });

  group('pure mappers & local-day rollups', () {
    test('parseGalaxyWatchBatch drops malformed and out-of-range records', () {
      final batch = parseGalaxyWatchBatch(<Object?, Object?>{
        'ok': true,
        'heartRate': [
          {'tsSec': 1700000000, 'bpm': 62},
          {'tsSec': 1700000060, 'bpm': 0},
          {'tsSec': 1700000120, 'bpm': 300},
          {'tsSec': 0, 'bpm': 70},
        ],
        'sleepEpochs': [
          {'startSec': 1700000000, 'endSec': 1700000600, 'stage': 'deep'},
          {'startSec': 1700000600, 'endSec': 1700000600, 'stage': 'rem'},
          {'startSec': 1700000600, 'endSec': 1700001200, 'stage': 'mystery'},
        ],
        'steps': [
          {'startSec': 1700000000, 'endSec': 1700000300, 'count': 420},
          {'startSec': 1700000300, 'endSec': 1700000600, 'count': 0},
          {'startSec': 1700000900, 'endSec': 1700000600, 'count': 50},
        ],
        'spo2': [
          {'tsSec': 1700000000, 'pct': 97.5},
          {'tsSec': 1700000060, 'pct': 42.0},
          {'tsSec': 1700000120, 'pct': 102.0},
          {'tsSec': 1700000180, 'pct': double.nan},
        ],
        'skinTemp': [
          {'tsSec': 1700000000, 'tempC': 33.4},
          {'tsSec': 1700000060, 'tempC': 12.0},
          {'tsSec': 1700000120, 'tempC': 50.0},
        ],
        'vendorObservations': [
          {'vendorKey': 'sleep_score', 'value': 84.0, 'unit': null, 'tsSec': 1700000000},
          {'vendorKey': 'energy_score', 'value': 79.0, 'unit': null, 'tsSec': 1700000000},
          {'key': 'weight', 'value': 72.5, 'unit': 'kg', 'tsSec': 1700000000},
          {'value': 10.0, 'tsSec': 1700000000}, // missing both key & vendorKey
          {'vendorKey': 'bad', 'value': double.infinity, 'tsSec': 1700000000},
        ],
        'nextChangesToken': 'tok-1',
      });

      expect(batch.ok, isTrue);
      expect(batch.heartRate.length, 1);
      expect(batch.heartRate.single.bpm, 62);
      expect(batch.sleepEpochs.length, 1);
      expect(batch.sleepEpochs.single.stage, 'deep');
      expect(batch.steps.length, 1);
      expect(batch.steps.single.count, 420);
      expect(batch.spo2.length, 1);
      expect(batch.spo2.single.pct, 97.5);
      expect(batch.skinTemp.length, 1);
      expect(batch.skinTemp.single.tempC, 33.4);
      expect(batch.extraObservations.length, 3);
      expect(batch.extraObservations.first.vendorKey, 'sleep_score');
      expect(batch.extraObservations.first.attribution, kSamsungHealthAttribution);
      expect(batch.nextChangesToken, 'tok-1');
    });

    test('aggregateDailySteps dedupes identical intervals and uses local day', () {
      final localMorning = DateTime(2026, 11, 10, 9, 0);
      final s1 = localMorning.millisecondsSinceEpoch ~/ 1000;
      final obs = aggregateDailySteps([
        GalaxyWatchStepInterval(startSec: s1, endSec: s1 + 60, count: 100),
        GalaxyWatchStepInterval(startSec: s1, endSec: s1 + 60, count: 100),
        GalaxyWatchStepInterval(startSec: s1 + 60, endSec: s1 + 120, count: 250),
      ]);
      expect(obs.length, 1);
      expect(obs.single.key, 'steps');
      expect(obs.single.value, 350);
      expect(obs.single.attribution, kSamsungHealthAttribution);
      expect(obs.single.date, dayLabelOf(localMorning));
    });

    test('aggregateDailySpo2 returns empty when no readings exist', () {
      expect(aggregateDailySpo2(const []), isEmpty);
      final at = DateTime(2026, 11, 10, 7, 0);
      final s = at.millisecondsSinceEpoch ~/ 1000;
      final obs = aggregateDailySpo2([
        GalaxyWatchSpo2Reading(tsSec: s, pct: 96),
        GalaxyWatchSpo2Reading(tsSec: s + 60, pct: 98),
      ]);
      expect(obs.length, 1);
      expect(obs.single.vendorKey, 'spo2_avg');
      expect(obs.single.value, 97.0);
    });
  });

  group('GalaxyWatchLink persistence & cursor safety', () {
    late _FakeBridge bridge;
    late GalaxyWatchLink link;
    final now = DateTime(2026, 11, 10, 12, 0);

    setUp(() async {
      await LocalDb.close();
      LocalDb.dbName = 'galaxy_watch_link_test.db';
      final dir = await databaseFactory.getDatabasesPath();
      await databaseFactory.deleteDatabase(p.join(dir, LocalDb.dbName));
      bridge = _FakeBridge();
      link = GalaxyWatchLink(
        bridge: bridge,
        isAndroid: () => true,
        now: () => now,
      );
    });

    test('commits data before advancing cursors and is idempotent on re-sync', () async {
      final id = await link.link();
      final day = DateTime(2026, 11, 10, 2, 0).millisecondsSinceEpoch ~/ 1000;
      bridge.hcBatch = GalaxyWatchBatch(
        ok: true,
        heartRate: [
          GalaxyWatchHrSample(tsSec: day, bpm: 54),
          GalaxyWatchHrSample(tsSec: day + 60, bpm: 53),
        ],
        sleepEpochs: [
          VendorEpoch(day, day + 1800, 'light'),
          VendorEpoch(day + 1800, day + 3600, 'deep'),
        ],
        steps: [
          GalaxyWatchStepInterval(startSec: day + 20000, endSec: day + 20600, count: 600),
        ],
        spo2: [
          GalaxyWatchSpo2Reading(tsSec: day + 300, pct: 97),
        ],
        nextChangesToken: 'tok-abc',
      );

      final r1 = await link.syncWithReport();
      expect(r1.ok, isTrue);
      expect(r1.hrSamples, 2);
      expect(r1.sleepEpochs, 2);
      expect(r1.observations, 2);
      expect(await LocalDb.getCursor('galaxy_watch_hc_token:$id'), 'tok-abc');
      expect(await LocalDb.getCursor('galaxy_watch_last_sync:$id'), isNotNull);

      final db = await LocalDb.instance;
      final hrRows = await db.query('decoded_onehz', where: 'device_id = ?', whereArgs: [id]);
      expect(hrRows.length, 2);
      expect(hrRows.first['device_family'], kGalaxyWatchId);

      // Re-sync with the same payload leaves row counts unchanged.
      bridge.hcBatch = GalaxyWatchBatch(
        ok: true,
        heartRate: bridge.hcBatch.heartRate,
        sleepEpochs: bridge.hcBatch.sleepEpochs,
        steps: bridge.hcBatch.steps,
        spo2: bridge.hcBatch.spo2,
        nextChangesToken: 'tok-def',
      );
      final r2 = await link.syncWithReport();
      expect(r2.ok, isTrue);
      expect(bridge.lastHcToken, 'tok-abc');
      expect(
        (await db.query('decoded_onehz', where: 'device_id = ?', whereArgs: [id])).length,
        2,
      );
    });

    test('falls back to Health Connect when SDK read fails without advancing SDK cursor', () async {
      final id = await link.link();
      bridge.sdkStatus = const GalaxyWatchSdkStatus(
        sdkBundled: true,
        apiSupported: true,
        samsungHealthInstalled: true,
        grantedTypes: {'heart_rate', 'sleep'},
      );
      bridge.sdkBatch = const GalaxyWatchBatch(ok: false, error: '2003');
      final t = DateTime(2026, 11, 10, 3, 0).millisecondsSinceEpoch ~/ 1000;
      bridge.hcBatch = GalaxyWatchBatch(
        ok: true,
        heartRate: [GalaxyWatchHrSample(tsSec: t, bpm: 58)],
        nextChangesToken: 'hc-fallback-tok',
      );

      final report = await link.syncWithReport();
      expect(report.ok, isTrue);
      expect(bridge.lastSdkTypes, {'heart_rate', 'sleep'});
      expect(bridge.lastHcTypes, {'heart_rate', 'sleep', 'steps', 'spo2'});
      expect(await LocalDb.getCursor('galaxy_watch_shealth_since:$id'), isNull);
      expect(await LocalDb.getCursor('galaxy_watch_hc_token:$id'), 'hc-fallback-tok');
    });

    test('clears syncing latch when bridge throws', () async {
      await link.link();
      bridge.throwOnHcRead = true;
      final failed = await link.syncWithReport();
      expect(failed.ok, isFalse);
      expect(link.isSyncing, isFalse);

      bridge.throwOnHcRead = false;
      bridge.hcBatch = const GalaxyWatchBatch(ok: true, nextChangesToken: 'tok-ok');
      final recovered = await link.syncWithReport();
      expect(recovered.ok, isTrue);
    });

    test('forget removes device row and cursors', () async {
      final id = await link.link();
      await LocalDb.setCursor('galaxy_watch_hc_token:$id', 'tok-1');
      await LocalDb.setCursor('galaxy_watch_last_sync:$id', '1700000000');

      expect(await GalaxyWatchLink.forget(id), isTrue);
      expect(await LocalDb.deviceRow(id), isNull);
      expect(await LocalDb.getCursor('galaxy_watch_hc_token:$id'), isNull);
      expect(await LocalDb.getCursor('galaxy_watch_last_sync:$id'), isNull);
    });

    test('no-ops safely on non-Android platforms', () async {
      final iosLink = GalaxyWatchLink(
        bridge: bridge,
        isAndroid: () => false,
        now: () => now,
      );
      final status = await iosLink.getStatus();
      expect(status.platformSupported, isFalse);
      final report = await iosLink.syncWithReport();
      expect(report.ok, isTrue);
      expect(report.hrSamples, 0);
    });

    test('parseWearBatchJson enforces bounds, drops malformed entries, and merges per second', () {
      expect(parseWearBatchJson('not json'), isEmpty);
      expect(parseWearBatchJson('{"seqId":1}'), isEmpty);

      final parsed = parseWearBatchJson('''
      {
        "seqId": 7,
        "samples": [
          {"tsSec": 1700000000, "hr": 61, "rrMs": [980, 120, 1005, 3100]},
          {"tsSec": 1700000000, "skinTempC": 33.2},
          {"tsSec": 1700000001, "hr": 0, "skinTempC": 10.0, "rrMs": [100]},
          {"tsSec": 0, "hr": 70},
          {"tsSec": 1700000002, "hr": 261, "skinTempC": 49.0},
          {"tsSec": 1700000003, "hr": 58}
        ]
      }
      ''');

      expect(parsed.length, 2);
      expect(parsed[0].tsEpoch, 1700000000);
      expect(parsed[0].hr, 61);
      expect(parsed[0].rrMs, [980, 1005]);
      expect(parsed[0].skinTempC, 33.2);
      expect(parsed[1].tsEpoch, 1700000003);
      expect(parsed[1].hr, 58);
      expect(parsed[1].rrMs, isEmpty);
    });

    test('commits Wear OS HR + IBI batches to SQLite BEFORE sending ACK', () async {
      final id = await link.link();
      bridge.hcStatus = GalaxyWatchHcStatus.unavailable;
      final t = DateTime(2026, 11, 10, 4, 0).millisecondsSinceEpoch ~/ 1000;
      bridge.wearBatches = [
        GalaxyWatchWearBatch(
          seqId: 2,
          nodeId: 'watch-1',
          payloadJson: '{"seqId":2,"samples":[{"tsSec":${t + 1},"hr":56,"rrMs":[1040,1060]}]}',
        ),
        GalaxyWatchWearBatch(
          seqId: 1,
          nodeId: 'watch-1',
          payloadJson: '{"seqId":1,"samples":[{"tsSec":$t,"hr":55,"rrMs":[1080],"skinTempC":33.1}]}',
        ),
      ];

      final rowsAtAck = <int, int>{};
      final beatsAtAck = <int, int>{};
      bridge.onAck = (seqId, nodeId) async {
        final db = await LocalDb.instance;
        final hrRows = await db.query('decoded_onehz', where: 'device_id = ?', whereArgs: [id]);
        final rrRows = await db.query('decoded_rr', where: 'device_id = ?', whereArgs: [id]);
        rowsAtAck[seqId] = hrRows.length;
        beatsAtAck[seqId] = rrRows.length;
      };

      final report = await link.syncWithReport();
      expect(report.ok, isTrue);
      expect(report.wearBatches, 2);
      expect(report.wearSamples, 2);
      expect(report.wearRrBeats, 3);
      // Ascending seqId order and rows already durable at ACK time.
      expect(bridge.ackedWear, [(1, 'watch-1'), (2, 'watch-1')]);
      expect(rowsAtAck[1], 1);
      expect(beatsAtAck[1], 1);
      expect(rowsAtAck[2], 2);
      expect(beatsAtAck[2], 3);
    });

    test('does not ACK Wear OS batches if sync fails before commit', () async {
      await link.link();
      bridge.throwOnHcRead = true;
      bridge.wearBatches = const [
        GalaxyWatchWearBatch(
          seqId: 5,
          nodeId: 'watch-1',
          payloadJson: '{"seqId":5,"samples":[{"tsSec":1700000000,"hr":60,"rrMs":[990]}]}',
        ),
      ];

      final report = await link.syncWithReport();
      expect(report.ok, isFalse);
      expect(bridge.ackedWear, isEmpty);
      expect(link.isSyncing, isFalse);
    });
  });
}
