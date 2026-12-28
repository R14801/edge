// Galaxy Watch link screen — configures the Android phone-side Health Connect
// reader (30-day foreground window) and surfaces status for the optional
// Samsung Health Data SDK AAR and future Wear OS companion app.
//
// Honesty rule: every layer reports its real state (available, needs update,
// SDK not bundled, policy error 2003, or Android-only on iOS) and explicitly
// states which metrics do NOT arrive via Health Connect (HRV, resting HR,
// respiratory rate, stress, and skin temperature without the Data SDK).

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:lucide_icons_flutter/lucide_icons.dart';
import 'package:provider/provider.dart';

import '../../health/galaxy_watch_link.dart';
import '../../state/app_state.dart';
import '../ui2.dart';
import 'profile.dart' show SetRow, settingsGroup;

class GalaxyWatchLinkScreen extends StatefulWidget {
  const GalaxyWatchLinkScreen({super.key, this.link});

  /// Test seam; defaults to [GalaxyWatchLink.instance].
  final GalaxyWatchLink? link;

  @override
  State<GalaxyWatchLinkScreen> createState() => _GalaxyWatchLinkScreenState();
}

class _GalaxyWatchLinkScreenState extends State<GalaxyWatchLinkScreen>
    with WidgetsBindingObserver {
  GalaxyWatchLink get _link => widget.link ?? GalaxyWatchLink.instance;

  GalaxyWatchStatus? _status;
  Map<String, Object?>? _pairedRow;
  bool _busy = false;
  String? _message;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    unawaited(_refresh());
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) unawaited(_refresh());
  }

  Future<void> _refresh() async {
    try {
      final status = await _link.getStatus();
      final row = await GalaxyWatchLink.pairedRow();
      if (!mounted) return;
      setState(() {
        _status = status;
        _pairedRow = row;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _message = 'Could not read Galaxy Watch status: $e';
      });
    }
  }

  Future<void> _run(Future<void> Function() action) async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _message = null;
    });
    try {
      await action();
    } catch (e) {
      if (mounted) {
        setState(() => _message = '$e');
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _grantHc() => _run(() async {
        final ok = await _link.requestHealthConnectPermissions();
        if (!mounted) return;
        await _refresh();
        if (!mounted) return;
        setState(() {
          _message = ok
              ? 'Health Connect permissions updated.'
              : 'Health Connect permissions were not granted.';
        });
      });

  Future<void> _requestSdk() => _run(() async {
        final ok = await _link.requestSamsungSdkPermissions();
        if (!mounted) return;
        await _refresh();
        if (!mounted) return;
        setState(() {
          _message = ok
              ? 'Samsung Health Data SDK permissions granted.'
              : 'Samsung Health Data SDK permissions were not granted (check Developer Mode for Data Read in Samsung Health).';
        });
      });

  Future<void> _linkWatch() => _run(() async {
        final app = context.read<AppState>();
        await _link.link();
        await app.refreshSensors();
        await _refresh();
        if (!mounted) return;
        setState(() => _message = 'Galaxy Watch linked.');
      });

  Future<void> _syncNow() => _run(() async {
        final report = await _link.syncWithReport();
        await _refresh();
        if (!mounted) return;
        setState(() {
          if (!report.ok) {
            _message = _friendlySyncError(report.error);
          } else {
            final parts = <String>[
              if (report.hrSamples > 0) '${report.hrSamples} HR samples',
              if (report.sleepEpochs > 0) '${report.sleepEpochs} sleep stages',
              if (report.observations > 0) '${report.observations} daily readings',
              if (report.wearBatches > 0)
                '${report.wearSamples} watch samples (${report.wearRrBeats} beats)',
            ];
            _message = parts.isEmpty
                ? 'Synced — no new Galaxy Watch data.'
                : 'Synced ${parts.join(', ')}.';
          }
        });
      });

  Future<void> _unlink() async {
    final id = _pairedRow?['id'] as String?;
    if (id == null) return;
    final ok = await showDialog<bool>(
      context: context,
      builder: (d) => AlertDialog(
        title: const Text('Unlink Galaxy Watch?'),
        content: const Text(
          'Stops reading Samsung Health data for this watch. '
          'History already saved on this phone stays.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(d).pop(false),
            child: const Text('Keep linked'),
          ),
          TextButton(
            onPressed: () => Navigator.of(d).pop(true),
            child: const Text('Unlink'),
          ),
        ],
      ),
    );
    if (ok != true || !mounted) return;
    await _run(() async {
      final app = context.read<AppState>();
      await GalaxyWatchLink.forget(id);
      await app.refreshSensors();
      await _refresh();
      if (!mounted) return;
      setState(() => _message = 'Galaxy Watch unlinked.');
    });
  }

  static String _friendlySyncError(String? err) => switch (err) {
        'no_permissions_granted' =>
          'Grant Health Connect read access first.',
        'sync_in_progress' => 'A sync is already running.',
        'health_connect_unavailable' => 'Health Connect is unavailable.',
        null || '' => 'Could not sync Galaxy Watch data.',
        _ => 'Sync failed: $err',
      };

  static String _hcSub(GalaxyWatchHcStatus hc) {
    if (hc.status == 'unsupportedPlatform') {
      return 'Android only. iOS cannot read Samsung Health directly.';
    }
    if (!hc.available) {
      return hc.status == 'needsUpdate'
          ? 'Health Connect needs an update before it can be read.'
          : 'Health Connect is not available on this phone.';
    }
    if (!hc.samsungHealthInstalled) {
      return 'Samsung Health is not installed on this phone.';
    }
    if (hc.grantedPermissions.isEmpty) {
      return 'Tap to grant read access (30-day foreground window; HR, sleep, steps, SpO2).';
    }
    final list = hc.grantedPermissions.toList()..sort();
    return 'Granted: ${list.join(', ')}. Filtered strictly to Samsung Health.';
  }

  static String _sdkSub(GalaxyWatchSdkStatus sdk) {
    if (!sdk.sdkBundled) {
      return 'Optional AAR not bundled in this build — using Health Connect automatically.';
    }
    if (!sdk.apiSupported) {
      return 'Requires Android 10 (API 29) or later. Using Health Connect on this phone.';
    }
    if (!sdk.samsungHealthInstalled) {
      return 'Install Samsung Health (6.30.2+) to use the Data SDK.';
    }
    if (sdk.lastErrorCode == '2003') {
      return 'Policy error 2003: enable Developer Mode for Data Read in Samsung Health (or register partner signature). Falling back to Health Connect.';
    }
    if (sdk.grantedTypes.isEmpty) {
      return 'SDK v1.1.0 bundled. Tap to grant access for skin temperature, sleep score, Energy Score, body composition, and rhythm alerts.';
    }
    final list = sdk.grantedTypes.toList()..sort();
    return 'Active (${list.length} types): ${list.join(', ')}.';
  }

  static String _wearSub(GalaxyWatchWearStatus wear) {
    if (!wear.wearApiAvailable) {
      return 'Wearable Data Layer unavailable on this device. '
          'Install the Edge Watch companion on a paired Wear OS 3+ watch for continuous HR & IBI.';
    }
    final ack = wear.lastAckedSeq != null ? ' · last ACK #${wear.lastAckedSeq}' : '';
    if (wear.connectedNodeCount == 0 && wear.pendingBatches == 0) {
      return 'No watch node connected right now. Open Edge Watch on your Galaxy Watch to stream HR & IBI$ack.';
    }
    return '${wear.connectedNodeCount} watch node(s) connected · '
        '${wear.pendingBatches} pending batch(es)$ack.';
  }

  static String _formatLastSync(int? epochSec) {
    if (epochSec == null) return 'Never synced';
    final dt = DateTime.fromMillisecondsSinceEpoch(epochSec * 1000).toLocal();
    final hh = dt.hour.toString().padLeft(2, '0');
    final mm = dt.minute.toString().padLeft(2, '0');
    return 'Last synced ${dt.year}-${dt.month.toString().padLeft(2, '0')}-${dt.day.toString().padLeft(2, '0')} $hh:$mm';
  }

  @override
  Widget build(BuildContext c) {
    final p = P.of(c);
    final status = _status;
    final linked = _pairedRow != null;
    final unsupported = status != null && !status.platformSupported;

    return Scaffold(
      backgroundColor: p.bg,
      body: SafeArea(
        child: Column(
          children: [
            const Padding(
              padding: EdgeInsets.symmetric(horizontal: S.x4),
              child: NavBar('Galaxy Watch'),
            ),
            Expanded(
              child: ListView(
                padding: const EdgeInsets.fromLTRB(S.x4, 0, S.x4, S.x10),
                      children: [
                        if (unsupported)
                          const StatusCard(
                            'Android only',
                            'Samsung Health has no cloud API and does not run on iOS. '
                                'Linking a Galaxy Watch requires an Android phone with Health Connect '
                                '(and optionally the Samsung Health Data SDK).',
                            icon: LucideIcons.smartphone,
                          ),
                        if (_message != null) ...[
                          const SizedBox(height: S.x3),
                          StatusCard(
                            'Galaxy Watch',
                            _message!,
                            icon: LucideIcons.info,
                          ),
                        ],
                        settingsGroup(c, 'Data routes', [
                          SetRow(
                            LucideIcons.heartPulse,
                            status?.healthConnect.grantedPermissions.isNotEmpty ==
                                    true
                                ? C.green
                                : C.blue,
                            'Health Connect',
                            sub: status == null
                                ? 'Checking…'
                                : _hcSub(status.healthConnect),
                            chevron: !unsupported &&
                                status?.healthConnect.available == true,
                            onTap: _busy ||
                                    unsupported ||
                                    status?.healthConnect.available != true
                                ? null
                                : _grantHc,
                          ),
                          SetRow(
                            LucideIcons.layers,
                            status?.samsungSdk.usable == true
                                ? C.green
                                : C.orange,
                            'Samsung Health Data SDK',
                            sub: status == null
                                ? 'Checking…'
                                : _sdkSub(status.samsungSdk),
                            chevron: !unsupported &&
                                status?.samsungSdk.sdkBundled == true,
                            onTap: _busy ||
                                    unsupported ||
                                    status?.samsungSdk.sdkBundled != true
                                ? null
                                : _requestSdk,
                          ),
                          SetRow(
                            LucideIcons.watch,
                            status != null &&
                                    status.wear.connectedNodeCount > 0
                                ? C.green
                                : C.indigo,
                            'Wear OS companion (HRV & raw beats)',
                            sub: status == null
                                ? 'Checking…'
                                : _wearSub(status.wear),
                            chevron: false,
                          ),
                        ]),
                        settingsGroup(c, 'What syncs today', const [
                          SetRow(
                            LucideIcons.check,
                            C.green,
                            'Available via Health Connect',
                            sub: 'Heart rate, sleep stages, daily steps, and SpO2 '
                                '(Samsung Health origin only; 30-day window).',
                            chevron: false,
                          ),
                          SetRow(
                            LucideIcons.minus,
                            C.orange,
                            'Not reported yet (abstained)',
                            sub: 'HRV (RMSSD), resting HR, respiratory rate, '
                                'skin temperature (needs Data SDK AAR), and stress.',
                            chevron: false,
                          ),
                        ]),
                        if (!unsupported) ...[
                          const SizedBox(height: S.x4),
                          if (!linked)
                            BigButton(
                              'Link Galaxy Watch',
                              icon: LucideIcons.link,
                              onTap: _busy ? null : _linkWatch,
                            )
                          else ...[
                            Padding(
                              padding: const EdgeInsets.only(bottom: S.x2),
                              child: Text(
                                _formatLastSync(status?.lastSyncAtSec),
                                style: F.cap.copyWith(color: p.ink3),
                              ),
                            ),
                            BigButton(
                              'Sync now',
                              icon: LucideIcons.refreshCw,
                              onTap: _busy ? null : _syncNow,
                            ),
                            const SizedBox(height: S.x3),
                            BigButton(
                              'Unlink Galaxy Watch',
                              color: C.red,
                              soft: true,
                              onTap: _busy ? null : _unlink,
                            ),
                          ],
                          const SizedBox(height: S.x3),
                          Text(
                            'All data stays on this device. OpenStrap never '
                            'blends Galaxy Watch readings into a paired WHOOP '
                            'band’s day, and Galaxy Watch starts off by default '
                            'until enabled in Developer toggles.',
                            style: F.cap.copyWith(color: p.ink3),
                          ),
                        ],
                      ],
                    ),
            ),
          ],
        ),
      ),
    );
  }
}
