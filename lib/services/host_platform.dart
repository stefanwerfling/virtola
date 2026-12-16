import 'package:flutter/services.dart';

import '../models/machine.dart';

/// Hardware facts of the Android device, used to offer sensible limits.
class HostInfo {
  const HostInfo({
    required this.cpuCores,
    required this.totalRamMb,
    required this.freeStorageGb,
    required this.abi,
  });

  final int cpuCores;
  final int totalRamMb;
  final int freeStorageGb;
  final String abi;

  /// Fallback when the channel is unavailable (e.g. in tests).
  static const fallback = HostInfo(
    cpuCores: 8,
    totalRamMb: 8192,
    freeStorageGb: 64,
    abi: 'unknown',
  );
}

enum InstallPhase {
  queued,
  downloading,
  verifying,
  extracting,
  configuring,
  done,
  error;

  bool get active => this != done && this != error;
}

/// Progress of setting up a machine's root filesystem.
class InstallProgress {
  const InstallProgress(this.phase, {this.fraction, this.message});

  final InstallPhase phase;

  /// 0..1 within [phase], or null if unknown.
  final double? fraction;
  final String? message;
}

/// Bridge to the native Android side (MainActivity.kt).
class HostPlatform {
  static const _channel = MethodChannel('app.virtola/host');
  static const _events = EventChannel('app.virtola/events');

  /// Install progress events, keyed by machine id.
  Stream<(String, InstallProgress)> installEvents() => _events
      .receiveBroadcastStream()
      .map((e) => (e as Map).cast<String, Object?>())
      .where((e) => e['type'] == 'install')
      .map(
        (e) => (
          e['id'] as String,
          InstallProgress(
            InstallPhase.values.byName(e['phase'] as String),
            fraction: (e['fraction'] as num?)?.toDouble(),
            message: e['message'] as String?,
          ),
        ),
      );

  /// Ids of machines whose root filesystem is fully set up.
  Future<Set<String>> installedIds() async {
    try {
      final ids = await _channel.invokeListMethod<String>('installedIds');
      return {...?ids};
    } on MissingPluginException {
      return {};
    }
  }

  /// Starts downloading and setting up the machine in the background.
  Future<void> install(Machine machine) =>
      _channel.invokeMethod('install', {'id': machine.id});

  /// Removes all files of the machine.
  Future<void> deleteFiles(Machine machine) =>
      _channel.invokeMethod('delete', {'id': machine.id});

  Future<HostInfo> hostInfo() async {
    try {
      final r = await _channel.invokeMapMethod<String, Object?>('hostInfo');
      if (r == null) return HostInfo.fallback;
      return HostInfo(
        cpuCores: r['cpuCores'] as int,
        totalRamMb: r['totalRamMb'] as int,
        freeStorageGb: r['freeStorageGb'] as int,
        abi: r['abi'] as String,
      );
    } on MissingPluginException {
      return HostInfo.fallback;
    }
  }

  /// Starts a machine. Throws [PlatformException] while the backend is not
  /// implemented yet.
  Future<void> start(Machine machine) =>
      _channel.invokeMethod('start', machine.toJson());

  Future<void> stop(Machine machine) =>
      _channel.invokeMethod('stop', {'id': machine.id});
}
