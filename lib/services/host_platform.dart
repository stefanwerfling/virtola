import 'dart:convert';

import 'package:flutter/services.dart';

import '../models/machine.dart';
import '../models/machine_template.dart';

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

/// An exported machine the user picked, before it is unpacked.
class PickedImport {
  const PickedImport({
    required this.uri,
    required this.config,
    required this.configDigest,
    this.fileName,
    this.sizeBytes,
    this.freeBytes,
  });

  final String uri;

  /// The machine's settings as saved in the file.
  final Map<String, Object?> config;

  /// Identifies the settings' bytes: the import goes ahead only if the file
  /// still starts with exactly these.
  final String configDigest;

  /// The file's name and size, where the file's app tells them.
  final String? fileName;
  final int? sizeBytes;

  /// Free space on the phone when the file was picked.
  final int? freeBytes;
}

enum InstallPhase {
  queued,
  downloading,
  verifying,
  extracting,
  configuring,
  provisioning,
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

/// X display of a running machine.
class DesktopSession {
  const DesktopSession({
    required this.display,
    required this.width,
    required this.height,
  });

  factory DesktopSession.fromMap(Map<Object?, Object?> m) => DesktopSession(
    display: m['display'] as int,
    width: m['width'] as int,
    height: m['height'] as int,
  );

  final int display;
  final int width;
  final int height;
}

/// What a running machine currently uses.
class MachineStats {
  const MachineStats({
    required this.memoryMb,
    required this.processes,
    this.cpuPercent,
  });

  final int memoryMb;
  final int processes;

  /// Share of the whole device's CPU time, 0..100; null on the first sample.
  final double? cpuPercent;
}

/// Machine status change from the native side.
class StatusEvent {
  const StatusEvent(
    this.id, {
    required this.running,
    this.message,
    this.session,
  });

  final String id;
  final bool running;
  final String? message;
  final DesktopSession? session;
}

/// How pairing a Wii Remote ended (WiiRemotePairing.kt).
enum WiiPairingOutcome {
  paired,
  notFound,
  failed,
  cancelled,
  noBluetooth,
  bluetoothOff,
  permission,

  /// A Wii Remote is paired already; see [WiiPairing.connected].
  alreadyPaired,
}

class WiiPairing {
  const WiiPairing(this.outcome, {this.name, this.connected});

  final WiiPairingOutcome outcome;

  /// The remote's Bluetooth name, once found.
  final String? name;

  /// For [WiiPairingOutcome.alreadyPaired]: whether it is connected now
  /// (null if Android does not tell).
  final bool? connected;
}

/// Bridge to the native Android side (MainActivity.kt).
class HostPlatform {
  static const _channel = MethodChannel('app.virtola/host');
  static const _events = EventChannel('app.virtola/events');

  // One shared stream: a second receiveBroadcastStream() would replace the
  // native listener of the first.
  static final Stream<Map<String, Object?>> _eventStream = _events
      .receiveBroadcastStream()
      .map((e) => (e as Map).cast<String, Object?>())
      .asBroadcastStream();

  /// Install progress events, keyed by machine id.
  Stream<(String, InstallProgress)> installEvents() => _eventStream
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

  /// Status changes of machines.
  Stream<StatusEvent> statusEvents() => _eventStream
      .where((e) => e['type'] == 'status')
      .map(
        (e) => StatusEvent(
          e['id'] as String,
          running: e['running'] as bool,
          message: e['message'] as String?,
          session: e['session'] == null
              ? null
              : DesktopSession.fromMap(e['session'] as Map),
        ),
      );

  /// Resource usage of running machines, every few seconds.
  Stream<(String, MachineStats)> statsEvents() => _eventStream
      .where((e) => e['type'] == 'stats')
      .map(
        (e) => (
          e['id'] as String,
          MachineStats(
            memoryMb: e['memoryMb'] as int,
            processes: e['processes'] as int,
            cpuPercent: (e['cpuPercent'] as num?)?.toDouble(),
          ),
        ),
      );

  /// Disk space used by machines in MB, measured now and then.
  /// Export progress: state running (with fraction), done or error.
  Stream<({String id, String state, double? fraction, String? message})>
  exportEvents() => _eventStream
      .where((e) => e['type'] == 'export')
      .map(
        (e) => (
          id: e['id'] as String,
          state: e['state'] as String,
          fraction: (e['fraction'] as num?)?.toDouble(),
          message: e['message'] as String?,
        ),
      );

  /// Asks where to save [machine] and starts exporting it there; false if
  /// the user chose no file.
  Future<bool> exportMachine(Machine machine) async =>
      await _channel.invokeMethod<bool>('exportMachine', {
        'id': machine.id,
        'name': machine.name,
        'config': machine.toJson(),
      }) ??
      false;

  /// Asks for an exported machine; its file and settings, or null.
  Future<PickedImport?> pickImport() async {
    final m = await _channel.invokeMapMethod<String, Object?>('pickImport');
    if (m == null) return null;
    return PickedImport(
      uri: m['uri'] as String,
      config: (jsonDecode(m['config'] as String) as Map)
          .cast<String, Object?>(),
      configDigest: m['configDigest'] as String,
      fileName: m['fileName'] as String?,
      sizeBytes: (m['size'] as num?)?.toInt(),
      freeBytes: (m['freeBytes'] as num?)?.toInt(),
    );
  }

  /// Unpacks the exported machine in [uri] as machine [id]; progress comes
  /// as install events. [configDigest] is the one [pickImport] returned.
  Future<void> importMachine(String id, String uri, String configDigest) =>
      _channel.invokeMethod('importMachine', {
        'id': id,
        'uri': uri,
        'configDigest': configDigest,
      });

  Future<void> changeHomePassword(
    String id, {
    String? password,
    required String newPassword,
    required bool deviceAuth,
  }) => _channel.invokeMethod('changeHomePassword', {
    'id': id,
    'password': password,
    'newPassword': newPassword,
    'deviceAuth': deviceAuth,
  });

  Stream<(String, int)> diskEvents() => _eventStream
      .where((e) => e['type'] == 'disk')
      .map((e) => (e['id'] as String, e['diskMb'] as int));

  /// The end of a machine's setup log, or null if there is none.
  Future<String?> setupLog(String id) async {
    try {
      return await _channel.invokeMethod<String>('setupLog', {'id': id});
    } on MissingPluginException {
      return null; // No native side (tests).
    }
  }

  /// Asks for the disk usage of [ids]; answers arrive via [diskEvents].
  Future<void> refreshDisk(Iterable<String> ids) async {
    try {
      await _channel.invokeMethod('refreshDisk', {'ids': ids.toList()});
    } on MissingPluginException {
      // No native side (tests).
    }
  }

  /// Running machines and their desktop sessions, keyed by machine id.
  Future<Map<String, DesktopSession>> sessions() async {
    try {
      final list = await _channel.invokeListMethod<Map>('sessions');
      return {
        for (final m in list ?? const <Map>[])
          m['id'] as String: DesktopSession.fromMap(m),
      };
    } on MissingPluginException {
      return {};
    }
  }

  /// A JPEG picture of the machine's desktop: current while it runs, else
  /// the last one; null if there is none.
  Future<Uint8List?> preview(String id) async {
    try {
      return await _channel.invokeMethod<Uint8List>('preview', {'id': id});
    } on MissingPluginException {
      return null;
    }
  }

  /// Ids of machines whose root filesystem is fully set up.
  Future<Set<String>> installedIds() async {
    try {
      final ids = await _channel.invokeListMethod<String>('installedIds');
      return {...?ids};
    } on MissingPluginException {
      return {};
    }
  }

  /// Ids of machines set up by an older version of Virtola: setting them up
  /// again brings them up to date.
  Future<Set<String>> outdatedIds() async {
    try {
      final ids = await _channel.invokeListMethod<String>('outdatedIds');
      return {...?ids};
    } on MissingPluginException {
      return {};
    }
  }

  /// Starts downloading and setting up the machine in the background.
  Future<void> install(Machine machine) => _channel.invokeMethod('install', {
    'id': machine.id,
    'language': machine.language,
    'template': machine.template,
  });

  /// The template catalog, fetched now unless [refresh] is false (then the
  /// copy kept on the phone).
  Future<TemplateCatalog> templateCatalog({bool refresh = true}) async {
    try {
      final m = await _channel.invokeMapMethod<String, Object?>(
        'templateCatalog',
        {'refresh': refresh},
      );
      if (m == null) return TemplateCatalog.empty;
      return TemplateCatalog(
        entries: [
          for (final e in (m['entries'] as List? ?? const []))
            CatalogTemplate.fromMap((e as Map).cast<String, Object?>()),
        ],
        offline: m['offline'] as bool? ?? true,
        error: m['error'] as String?,
      );
    } on MissingPluginException {
      return TemplateCatalog.empty;
    }
  }

  /// Downloads (or updates) template [id] from the catalog.
  Future<void> downloadTemplate(String id) =>
      _channel.invokeMethod('downloadTemplate', {'id': id});

  /// Lets the user choose a template file; null if they did not. Throws
  /// a PlatformException if the file is not a template.
  Future<PickedTemplate?> pickTemplateFile() async {
    final m = await _channel.invokeMapMethod<String, Object?>(
      'pickTemplateFile',
    );
    return m == null ? null : PickedTemplate.fromMap(m);
  }

  /// Stores the template in the file [uri] (from [pickTemplateFile]).
  Future<void> loadTemplateFile(String uri) =>
      _channel.invokeMethod('loadTemplateFile', {'uri': uri});

  /// Removes the downloaded template [id].
  Future<void> deleteTemplate(String id) =>
      _channel.invokeMethod('deleteTemplate', {'id': id});

  /// The templates machines can be set up from on this phone.
  Future<List<MachineTemplate>> templates() async {
    try {
      final list = await _channel.invokeListMethod<Map>('templates');
      return [
        for (final m in list ?? const <Map>[])
          MachineTemplate.fromMap(m.cast<String, Object?>()),
      ];
    } on MissingPluginException {
      return const [MachineTemplate.mint];
    }
  }

  /// Searches for a Wii Remote made discoverable with 1 and 2 and pairs it
  /// with the phone, answering its PIN request (which Android's dialog
  /// cannot). Ends when it is paired, or after about a minute. If one is
  /// paired already it ends at once with [WiiPairingOutcome.alreadyPaired],
  /// unless [another] asks to pair one more.
  Future<WiiPairing> pairWiiRemote({bool another = false}) async {
    final m = await _channel.invokeMapMethod<String, Object?>('pairWiiRemote', {
      'another': another,
    });
    return WiiPairing(
      WiiPairingOutcome.values.byName(m?['outcome'] as String? ?? 'failed'),
      name: m?['name'] as String?,
      connected: m?['connected'] as bool?,
    );
  }

  /// Stops [pairWiiRemote]; it then ends as cancelled.
  Future<void> cancelWiiRemotePairing() =>
      _channel.invokeMethod('cancelWiiRemotePairing');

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

  /// Whether Android kills apps with many child processes (32 at most).
  /// A desktop session needs more, so it would be killed after a minute.
  Future<bool> childProcessesLimited() async {
    try {
      return await _channel.invokeMethod<bool>('childProcessesLimited') ??
          false;
    } on MissingPluginException {
      return false;
    }
  }

  /// Whether machines may mount the phone's shared storage ("All files access").
  Future<bool> storageAccess() async {
    try {
      return await _channel.invokeMethod<bool>('storageAccess') ?? false;
    } on MissingPluginException {
      return false;
    }
  }

  /// Opens the Android page where the user grants "All files access".
  Future<void> requestStorageAccess() =>
      _channel.invokeMethod('requestStorageAccess');

  /// Opens Android's developer options. Returns false if that is not possible.
  /// Whether Android may put Virtola to sleep when the screen is off.
  Future<bool> batteryOptimized() async {
    try {
      return await _channel.invokeMethod<bool>('batteryOptimized') ?? false;
    } on MissingPluginException {
      return false;
    }
  }

  /// Shows Android's dialog to leave Virtola out of battery optimization.
  Future<bool> requestBatteryExemption() async =>
      await _channel.invokeMethod<bool>('requestBatteryExemption') ?? false;

  Future<bool> openDeveloperOptions() async =>
      await _channel.invokeMethod<bool>('openDeveloperOptions') ?? false;

  /// Starts a machine. Throws [PlatformException] if it cannot be started.
  /// Starts the machine; an encrypted home is opened with [password], or
  /// without one with the fingerprint / screen lock given just before.
  Future<void> start(Machine machine, {String? password}) => _channel
      .invokeMethod('start', {...machine.toJson(), 'password': password});

  /// Shows the desktop of a running machine (native DesktopActivity).
  Future<void> openDesktop(Machine machine) => _channel.invokeMethod(
    'openDesktop',
    {'id': machine.id, 'locked': machine.protected},
  );

  /// Whether the phone has a screen lock, needed to lock machines.
  Future<bool> deviceSecure() async {
    try {
      return await _channel.invokeMethod<bool>('deviceSecure') ?? false;
    } on MissingPluginException {
      return false;
    }
  }

  /// Asks for fingerprint, face or the screen lock; true if given.
  Future<bool> authenticate(String title, {String? subtitle}) async =>
      await _channel.invokeMethod<bool>('authenticate', {
        'title': title,
        'subtitle': subtitle,
      }) ??
      false;

  /// Whether the machine's home is encrypted, and can be opened with
  /// fingerprint / screen lock besides the password.
  Future<({bool encrypted, bool deviceKey})> homeInfo(String id) async {
    try {
      final m = await _channel.invokeMapMethod<String, Object?>('homeInfo', {
        'id': id,
      });
      return (
        encrypted: m?['encrypted'] as bool? ?? false,
        deviceKey: m?['deviceKey'] as bool? ?? false,
      );
    } on MissingPluginException {
      return (encrypted: false, deviceKey: false);
    }
  }

  Future<void> encryptHome(
    String id,
    String password, {
    required bool deviceAuth,
  }) => _channel.invokeMethod('encryptHome', {
    'id': id,
    'password': password,
    'deviceAuth': deviceAuth,
  });

  Future<void> decryptHome(String id, {String? password}) =>
      _channel.invokeMethod('decryptHome', {'id': id, 'password': password});

  /// Checks that [password] (or, if null, the unlock just given) opens the
  /// home; throws a PlatformException with code WRONG_PASSWORD,
  /// DEVICE_KEY_INVALID or NEED_AUTH otherwise.
  Future<void> checkHomeKey(String id, {String? password}) =>
      _channel.invokeMethod('checkHomeKey', {'id': id, 'password': password});

  Future<void> stop(Machine machine) =>
      _channel.invokeMethod('stop', {'id': machine.id});
}
