import 'dart:async';
import 'dart:math';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../models/machine.dart';
import '../models/machine_template.dart';
import 'host_platform.dart';
import 'machine_repository.dart';

/// Holds the machine list and runtime status, observable by the UI.
/// An exported machine picked for import, with the settings it will get.
class ImportPreview {
  const ImportPreview({
    required this.file,
    required this.machine,
    this.renamedFrom,
  });

  final PickedImport file;

  /// The machine as it will be added: a new id, and a new name if its own
  /// is taken.
  final Machine machine;

  /// The name in the file, when the machine is added under another one.
  final String? renamedFrom;
}

class MachineController extends ChangeNotifier {
  MachineController({required this._repository, required this._host});

  final MachineRepository _repository;
  final HostPlatform _host;

  List<Machine> _machines = [];
  final Map<String, MachineStatus> _status = {};
  Set<String> _installed = {};
  Set<String> _outdated = {};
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
  final Map<String, double?> _exports = {};
  final Set<String> _importing = {};
  StreamSubscription<
    ({String id, String state, double? fraction, String? message})
  >?
  _exportEvents;
  final _notices = StreamController<String>.broadcast();

  /// Short messages for the user, e.g. when an export has finished.
  Stream<String> get notices => _notices.stream;
  Timer? _previewTimer;
  AppLifecycleListener? _lifecycle;

  /// How often pictures of running desktops are renewed while the list shows.
  static const previewInterval = Duration(seconds: 3);
  HostInfo hostInfo = HostInfo.fallback;
  bool loaded = false;
  List<MachineTemplate> _templates = const [MachineTemplate.mint];

  /// The templates new machines can be set up from.
  List<MachineTemplate> get templates => List.unmodifiable(_templates);

  /// Reads the templates on the phone again, e.g. after a download.
  Future<void> reloadTemplates() async {
    _templates = await _host.templates();
    _outdated = await _host.outdatedIds();
    _installed = await _host.installedIds();
    notifyListeners();
  }

  Future<TemplateCatalog> templateCatalog({bool refresh = true}) =>
      _host.templateCatalog(refresh: refresh);

  /// Downloads or updates template [id]; null when done, else why not.
  Future<String?> downloadTemplate(String id) =>
      _templateCall(() => _host.downloadTemplate(id));

  /// Removes the downloaded template [id]; null when done, else why not.
  Future<String?> deleteTemplate(String id) =>
      _templateCall(() => _host.deleteTemplate(id));

  Future<String?> _templateCall(Future<void> Function() call) async {
    try {
      await call();
      return null;
    } on PlatformException catch (e) {
      return e.message ?? e.code;
    } finally {
      await reloadTemplates();
    }
  }

  /// Lets the user choose a template file: the template, or why it cannot
  /// be loaded (null for both when they chose none).
  Future<(PickedTemplate?, String?)> pickTemplateFile() async {
    try {
      return (await _host.pickTemplateFile(), null);
    } on PlatformException catch (e) {
      return (null, e.message ?? e.code);
    }
  }

  /// Stores a picked template file; null when done, else why not.
  Future<String?> loadTemplateFile(PickedTemplate t) =>
      _templateCall(() => _host.loadTemplateFile(t.uri));

  /// Machines set up from template [id].
  List<Machine> machinesFrom(String id) =>
      _machines.where((m) => m.template == id).toList();

  /// The template [m] is set up from, or null if it is not on this phone.
  MachineTemplate? templateOf(Machine m) =>
      _templates.where((t) => t.id == m.template).firstOrNull;

  List<Machine> get machines => List.unmodifiable(_machines);

  MachineStatus statusOf(Machine m) => _status[m.id] ?? MachineStatus.stopped;

  bool isInstalled(Machine m) => _installed.contains(m.id);

  /// Set up by an older version of Virtola; [install] updates it.
  bool isOutdated(Machine m) => _outdated.contains(m.id);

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

  Future<WiiPairing> pairWiiRemote({bool another = false}) =>
      _host.pairWiiRemote(another: another);
  Future<void> cancelWiiRemotePairing() => _host.cancelWiiRemotePairing();

  Future<bool> batteryOptimized() => _host.batteryOptimized();
  Future<bool> requestBatteryExemption() => _host.requestBatteryExemption();

  /// The end of [m]'s setup log, for following the setup.
  Future<String?> setupLog(Machine m) => _host.setupLog(m.id);

  bool isInstalling(Machine m) => _install[m.id]?.phase.active ?? false;

  /// Whether the machine is being exported.
  bool isExporting(Machine m) => _exports.containsKey(m.id);

  /// Export progress 0..1 (null if unknown) while exporting.
  double? exportProgressOf(Machine m) => _exports[m.id];

  Future<void> load() async {
    hostInfo = await _host.hostInfo();
    _templates = await _host.templates();
    _machines = await _repository.loadAll();
    _installed = await _host.installedIds();
    _outdated = await _host.outdatedIds();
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
    _exportEvents ??= _host.exportEvents().listen(_onExportEvent);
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

  /// An imported home may be encrypted; the native side knows.
  Future<void> _afterImport(String id) async {
    final info = await _host.homeInfo(id);
    final i = _machines.indexWhere((m) => m.id == id);
    if (i < 0) return;
    _machines[i] = _machines[i].copyWith(encrypted: info.encrypted);
    await _repository.saveAll(_machines);
    _notices.add('"${_machines[i].name}" has been imported.');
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

  void _onExportEvent(
    ({String id, String state, double? fraction, String? message}) e,
  ) {
    final name = _machines.where((m) => m.id == e.id).firstOrNull?.name;
    switch (e.state) {
      case 'running':
        _exports[e.id] = e.fraction;
      case 'done':
        _exports.remove(e.id);
        _notices.add('"$name" has been exported.');
      default:
        _exports.remove(e.id);
        _notices.add('Export of "$name" failed: ${e.message}');
    }
    notifyListeners();
  }

  /// Asks where to save the stopped machine and exports it there.
  /// Returns an error message or null.
  Future<String?> exportMachine(Machine m) async {
    if (statusOf(m) != MachineStatus.stopped) return 'Stop the machine first.';
    try {
      if (await _host.exportMachine(m)) {
        _exports[m.id] = 0;
        notifyListeners();
      }
      return null;
    } on PlatformException catch (e) {
      return e.message ?? e.code;
    }
  }

  /// Asks for an exported machine and reads its settings without unpacking
  /// it. Returns what to show before importing, or an error message, or
  /// neither if the user picked no file.
  Future<({ImportPreview? preview, String? error})> pickImport() async {
    try {
      final picked = await _host.pickImport();
      if (picked == null) return (preview: null, error: null);
      if (picked.config['backend'] != MachineBackend.container.name) {
        return (
          preview: null,
          error: 'Only container machines can be imported.',
        );
      }
      final exported = Machine.fromJson({...picked.config, 'id': newId()});
      final taken = _machines.any((m) => m.name == exported.name);
      return (
        preview: ImportPreview(
          file: picked,
          machine: taken
              ? exported.copyWith(name: '${exported.name} (imported)')
              : exported,
          renamedFrom: taken ? exported.name : null,
        ),
        error: null,
      );
    } on PlatformException catch (e) {
      return (preview: null, error: e.message ?? e.code);
    } on FormatException {
      return (preview: null, error: 'The file is damaged.');
    }
  }

  /// Adds the machine of [preview] and unpacks it. Returns an error message
  /// or null.
  Future<String?> importMachine(ImportPreview preview) async {
    final machine = preview.machine;
    try {
      _machines.add(machine);
      await _repository.saveAll(_machines);
      _importing.add(machine.id);
      _install[machine.id] = const InstallProgress(
        InstallPhase.extracting,
        fraction: 0,
      );
      notifyListeners();
      await _host.importMachine(
        machine.id,
        preview.file.uri,
        preview.file.configDigest,
      );
      return null;
    } on PlatformException catch (e) {
      // Nothing was unpacked: drop the machine again.
      _importing.remove(machine.id);
      _install.remove(machine.id);
      _machines.removeWhere((m) => m.id == machine.id);
      unawaited(_repository.saveAll(_machines));
      notifyListeners();
      return e.message ?? e.code;
    }
  }

  Future<String?> changeHomePassword(
    Machine m, {
    String? password,
    required String newPassword,
    required bool deviceAuth,
  }) async {
    try {
      await _host.changeHomePassword(
        m.id,
        password: password,
        newPassword: newPassword,
        deviceAuth: deviceAuth,
      );
      return null;
    } on PlatformException catch (e) {
      return e.message ?? e.code;
    }
  }

  void _onInstallEvent((String, InstallProgress) event) {
    final (id, progress) = event;
    if (_importing.contains(id) && !progress.phase.active) {
      _importing.remove(id);
      if (progress.phase == InstallPhase.error) {
        // Nothing was kept of a failed import: drop the machine again.
        final name = _machines.where((m) => m.id == id).firstOrNull?.name;
        _machines.removeWhere((m) => m.id == id);
        _install.remove(id);
        unawaited(_repository.saveAll(_machines));
        _notices.add('Import of "$name" failed: ${progress.message}');
        notifyListeners();
        return;
      }
      unawaited(_afterImport(id));
    }
    if (progress.phase == InstallPhase.done) {
      _install.remove(id);
      _installed.add(id);
      _outdated.remove(id);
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
    _outdated.remove(machine.id);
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
    _exportEvents?.cancel();
    _notices.close();
    _previewTimer?.cancel();
    _lifecycle?.dispose();
    super.dispose();
  }

  static String newId() {
    final r = Random.secure();
    return List.generate(12, (_) => r.nextInt(16).toRadixString(16)).join();
  }
}
