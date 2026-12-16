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

/// Bridge to the native Android side (MainActivity.kt).
class HostPlatform {
  static const _channel = MethodChannel('app.virtola/host');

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
