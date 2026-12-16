import 'package:flutter/services.dart';

import '../models/machine.dart';

/// Hardware-Eckdaten des Android-Geraets, um sinnvolle Grenzen anzubieten.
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

  /// Fallback, falls der Kanal nicht verfuegbar ist (z. B. in Tests).
  static const fallback = HostInfo(
    cpuCores: 8,
    totalRamMb: 8192,
    freeStorageGb: 64,
    abi: 'unknown',
  );
}

/// Bruecke zur nativen Android-Seite (MainActivity.kt).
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

  /// Startet eine Maschine. Wirft [PlatformException], solange das Backend
  /// noch nicht implementiert ist.
  Future<void> start(Machine machine) =>
      _channel.invokeMethod('start', machine.toJson());

  Future<void> stop(Machine machine) =>
      _channel.invokeMethod('stop', {'id': machine.id});
}
