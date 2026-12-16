import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import '../models/machine.dart';
import 'host_platform.dart';
import 'machine_repository.dart';

/// Haelt die Maschinenliste und den Laufzeitstatus, fuer die UI beobachtbar.
class MachineController extends ChangeNotifier {
  MachineController({required this._repository, required this._host});

  final MachineRepository _repository;
  final HostPlatform _host;

  List<Machine> _machines = [];
  final Map<String, MachineStatus> _status = {};
  HostInfo hostInfo = HostInfo.fallback;
  bool loaded = false;

  List<Machine> get machines => List.unmodifiable(_machines);

  MachineStatus statusOf(Machine m) => _status[m.id] ?? MachineStatus.stopped;

  Future<void> load() async {
    hostInfo = await _host.hostInfo();
    _machines = await _repository.loadAll();
    loaded = true;
    notifyListeners();
  }

  Future<void> save(Machine machine) async {
    final i = _machines.indexWhere((m) => m.id == machine.id);
    if (i >= 0) {
      _machines[i] = machine;
    } else {
      _machines.add(machine);
    }
    await _repository.saveAll(_machines);
    notifyListeners();
  }

  Future<void> delete(Machine machine) async {
    _machines.removeWhere((m) => m.id == machine.id);
    _status.remove(machine.id);
    await _repository.saveAll(_machines);
    notifyListeners();
  }

  /// Startet die Maschine. Gibt eine Fehlermeldung zurueck oder null.
  Future<String?> start(Machine machine) => _transition(
    machine,
    MachineStatus.starting,
    MachineStatus.running,
    () => _host.start(machine),
  );

  Future<String?> stop(Machine machine) => _transition(
    machine,
    MachineStatus.stopping,
    MachineStatus.stopped,
    () => _host.stop(machine),
  );

  Future<String?> _transition(
    Machine m,
    MachineStatus during,
    MachineStatus after,
    Future<void> Function() action,
  ) async {
    final before = statusOf(m);
    _status[m.id] = during;
    notifyListeners();
    try {
      await action();
      _status[m.id] = after;
      return null;
    } on PlatformException catch (e) {
      _status[m.id] = before;
      return e.message ?? e.code;
    } on MissingPluginException {
      _status[m.id] = before;
      return 'Native Laufzeit nicht verfuegbar.';
    } finally {
      notifyListeners();
    }
  }

  static String newId() {
    final r = Random.secure();
    return List.generate(12, (_) => r.nextInt(16).toRadixString(16)).join();
  }
}
