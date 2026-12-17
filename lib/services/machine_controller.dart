import 'dart:async';
import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../models/machine.dart';
import 'host_platform.dart';
import 'machine_repository.dart';

/// Holds the machine list and runtime status, observable by the UI.
class MachineController extends ChangeNotifier {
  MachineController({required this._repository, required this._host});

  final MachineRepository _repository;
  final HostPlatform _host;

  List<Machine> _machines = [];
  final Map<String, MachineStatus> _status = {};
  Set<String> _installed = {};
  final Map<String, InstallProgress> _install = {};
  final Map<String, String> _errors = {};
  StreamSubscription<(String, InstallProgress)>? _events;
  StreamSubscription<StatusEvent>? _statusEvents;
  final Map<String, DesktopSession> _sessions = {};
  final Map<String, MachineStats> _stats = {};
  final Map<String, int> _diskMb = {};
  StreamSubscription<(String, MachineStats)>? _statsEvents;
  StreamSubscription<(String, int)>? _diskEvents;
  final Map<String, Uint8List> _previews = {};
  Timer? _previewTimer;
  AppLifecycleListener? _lifecycle;

  /// How often pictures of running desktops are renewed while the list shows.
  static const previewInterval = Duration(seconds: 3);
  HostInfo hostInfo = HostInfo.fallback;
  bool loaded = false;

  List<Machine> get machines => List.unmodifiable(_machines);

  MachineStatus statusOf(Machine m) => _status[m.id] ?? MachineStatus.stopped;

  bool isInstalled(Machine m) => _installed.contains(m.id);

  /// Desktop session of a running machine.
  DesktopSession? sessionOf(Machine m) => _sessions[m.id];

  /// Current resource usage of a running machine, once measured.
  MachineStats? statsOf(Machine m) => _stats[m.id];

  /// Picture of the machine's desktop (JPEG): live while it runs, else the
  /// last one it showed. None for protected machines.
  Uint8List? previewOf(Machine m) => m.protected ? null : _previews[m.id];

  /// Disk space the machine uses in MB, once measured.
  int? diskMbOf(Machine m) => _diskMb[m.id];

  /// Why the machine last stopped unexpectedly, if it did.
  String? errorOf(Machine m) => _errors[m.id];

  /// Current or last failed install of [m], or null if none.
  InstallProgress? installProgressOf(Machine m) => _install[m.id];

  bool isInstalling(Machine m) => _install[m.id]?.phase.active ?? false;

  Future<void> load() async {
    hostInfo = await _host.hostInfo();
    _machines = await _repository.loadAll();
    _installed = await _host.installedIds();
    for (final MapEntry(key: id, value: session)
        in (await _host.sessions()).entries) {
      _status[id] = MachineStatus.running;
      _sessions[id] = session;
    }
    _events ??= _host.installEvents().listen(_onInstallEvent);
    _statusEvents ??= _host.statusEvents().listen(_onStatusEvent);
    _statsEvents ??= _host.statsEvents().listen((e) {
      // A late sample of a machine that has stopped meanwhile is dropped.
      if (_status[e.$1] != MachineStatus.running) return;
      _stats[e.$1] = e.$2;
      notifyListeners();
    });
    _diskEvents ??= _host.diskEvents().listen((e) {
      _diskMb[e.$1] = e.$2;
      notifyListeners();
    });
    await _syncEncryption();
    loaded = true;
    notifyListeners();
    unawaited(_host.refreshDisk(_installed));
    for (final id in _installed) {
      unawaited(_refreshPreview(id));
    }
    // Only while the app (the machine list) is in front: taking pictures
    // costs time the desktop, when shown, needs more.
    _lifecycle ??= AppLifecycleListener(
      onResume: _startPreviews,
      onPause: () => _previewTimer?.cancel(),
    );
    _startPreviews();
  }

  void _startPreviews() {
    void refreshRunning() {
      for (final MapEntry(key: id, value: status) in _status.entries) {
        if (status == MachineStatus.running) unawaited(_refreshPreview(id));
      }
    }

    _previewTimer?.cancel();
    _previewTimer = Timer.periodic(previewInterval, (_) => refreshRunning());
    refreshRunning();
  }

  Future<void> _refreshPreview(String id) async {
    if (_machines.any((m) => m.id == id && m.protected)) return;
    final jpeg = await _host.preview(id);
    if (jpeg == null || !_installed.contains(id)) return;
    _previews[id] = jpeg;
    notifyListeners();
  }

  /// Takes whether homes are encrypted from the native side, which knows.
  Future<void> _syncEncryption() async {
    var changed = false;
    for (final (i, m) in _machines.indexed) {
      if (!_installed.contains(m.id)) continue;
      final info = await _host.homeInfo(m.id);
      if (info.encrypted != m.encrypted) {
        _machines[i] = m.copyWith(encrypted: info.encrypted);
        changed = true;
      }
    }
    if (changed) await _repository.saveAll(_machines);
  }

  // --- Locking and encryption ---------------------------------------------

  final Map<String, DateTime> _unlockedAt = {};

  /// After unlocking, opening or changing the machine does not ask again
  /// for this long.
  static const unlockGrace = Duration(minutes: 1);

  bool unlockedRecently(Machine m) {
    final at = _unlockedAt[m.id];
    return at != null && DateTime.now().difference(at) < unlockGrace;
  }

  void markUnlocked(Machine m) => _unlockedAt[m.id] = DateTime.now();

  Future<bool> deviceSecure() => _host.deviceSecure();

  Future<bool> authenticate(String title, {String? subtitle}) =>
      _host.authenticate(title, subtitle: subtitle);

  Future<bool> hasDeviceKey(Machine m) async =>
      (await _host.homeInfo(m.id)).deviceKey;

  /// Null if [password] (or the unlock just given) opens the home, else the
  /// error code (WRONG_PASSWORD, DEVICE_KEY_INVALID, NEED_AUTH, FAILED).
  Future<String?> checkHomeKey(Machine m, {String? password}) async {
    try {
      await _host.checkHomeKey(m.id, password: password);
      return null;
    } on PlatformException catch (e) {
      return e.code;
    }
  }

  /// Encrypts the home of a stopped machine. Returns an error message or null.
  Future<String?> encryptHome(
    Machine m,
    String password, {
    required bool deviceAuth,
  }) async {
    try {
      await _host.encryptHome(m.id, password, deviceAuth: deviceAuth);
      _previews.remove(m.id);
      return null;
    } on PlatformException catch (e) {
      return e.message ?? e.code;
    }
  }

  /// Decrypts the home of a stopped machine for good.
  Future<String?> decryptHome(Machine m, {String? password}) async {
    try {
      await _host.decryptHome(m.id, password: password);
      return null;
    } on PlatformException catch (e) {
      return e.message ?? e.code;
    }
  }

  void _onInstallEvent((String, InstallProgress) event) {
    final (id, progress) = event;
    if (progress.phase == InstallPhase.done) {
      _install.remove(id);
      _installed.add(id);
      unawaited(_host.refreshDisk([id]));
    } else {
      _install[id] = progress;
    }
    notifyListeners();
  }

  void _onStatusEvent(StatusEvent event) {
    final StatusEvent(:id, :running, :message) = event;
    if (running && event.session != null) {
      _sessions[id] = event.session!;
    } else if (!running) {
      _sessions.remove(id);
      _stats.remove(id);
      // The picture saved when it stopped.
      unawaited(_refreshPreview(id));
    }
    final current = _status[id];
    // Ignore the "running" echo while start() is still waiting, and the
    // "stopped" echo while stop() is; _transition sets the final state.
    if (running && current == MachineStatus.starting) return;
    if (!running && current == MachineStatus.stopping) return;
    if (message != null) {
      _errors[id] = message;
      _status[id] = MachineStatus.error;
    } else {
      _status[id] = running ? MachineStatus.running : MachineStatus.stopped;
    }
    notifyListeners();
  }

  /// Saves [machine]; a new container machine is set up right away.
  Future<void> save(Machine machine) async {
    final i = _machines.indexWhere((m) => m.id == machine.id);
    if (i >= 0) {
      _machines[i] = machine;
    } else {
      _machines.add(machine);
    }
    await _repository.saveAll(_machines);
    notifyListeners();
    if (i < 0 && machine.backend == MachineBackend.container) {
      await install(machine);
    }
  }

  /// Downloads and sets up the machine. Returns an error message or null.
  Future<String?> install(Machine machine) async {
    if (machine.backend != MachineBackend.container) {
      return 'Virtual machines are not supported yet.';
    }
    if (isInstalling(machine) || isInstalled(machine)) return null;
    _install[machine.id] = const InstallProgress(InstallPhase.queued);
    notifyListeners();
    try {
      await _host.install(machine);
      return null;
    } on PlatformException catch (e) {
      return _failInstall(machine, e.message ?? e.code);
    } on MissingPluginException {
      return _failInstall(machine, 'Native runtime not available.');
    }
  }

  String _failInstall(Machine m, String message) {
    _install[m.id] = InstallProgress(InstallPhase.error, message: message);
    notifyListeners();
    return message;
  }

  /// Deletes the machine and its files. Returns an error message or null.
  Future<String?> delete(Machine machine) async {
    if (isInstalling(machine)) return 'Wait until the setup has finished.';
    try {
      await _host.deleteFiles(machine);
    } on PlatformException catch (e) {
      return e.message ?? e.code;
    } on MissingPluginException {
      // No native side (tests): nothing on disk to remove.
    }
    _machines.removeWhere((m) => m.id == machine.id);
    _status.remove(machine.id);
    _install.remove(machine.id);
    _installed.remove(machine.id);
    _stats.remove(machine.id);
    _diskMb.remove(machine.id);
    _previews.remove(machine.id);
    await _repository.saveAll(_machines);
    notifyListeners();
    return null;
  }

  /// See [HostPlatform.childProcessesLimited]; checked before every start,
  /// since the user may change the setting at any time.
  Future<bool> childProcessesLimited() => _host.childProcessesLimited();

  Future<bool> openDeveloperOptions() => _host.openDeveloperOptions();

  Future<bool> storageAccess() => _host.storageAccess();

  Future<void> requestStorageAccess() => _host.requestStorageAccess();

  /// Starts the machine. Returns an error message or null.
  Future<String?> start(Machine machine, {String? password}) async {
    if (!isInstalled(machine)) return 'The machine is not set up yet.';
    _errors.remove(machine.id);
    return _transition(
      machine,
      MachineStatus.starting,
      MachineStatus.running,
      () => _host.start(machine, password: password),
    );
  }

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
      // A status event (e.g. an immediate crash) may have arrived meanwhile.
      if (_status[m.id] == during) _status[m.id] = after;
      return null;
    } on PlatformException catch (e) {
      _status[m.id] = before;
      return e.message ?? e.code;
    } on MissingPluginException {
      _status[m.id] = before;
      return 'Native runtime not available.';
    } finally {
      notifyListeners();
    }
  }

  /// Opens the desktop of a running machine. Returns an error message or null.
  Future<String?> openDesktop(Machine machine) async {
    try {
      await _host.openDesktop(machine);
      return null;
    } on PlatformException catch (e) {
      return e.message ?? e.code;
    } on MissingPluginException {
      return 'Native runtime not available.';
    }
  }

  @override
  void dispose() {
    _events?.cancel();
    _statusEvents?.cancel();
    _statsEvents?.cancel();
    _diskEvents?.cancel();
    _previewTimer?.cancel();
    _lifecycle?.dispose();
    super.dispose();
  }

  static String newId() {
    final r = Random.secure();
    return List.generate(12, (_) => r.nextInt(16).toRadixString(16)).join();
  }
}
