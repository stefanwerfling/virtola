/// How a machine is executed.
enum MachineBackend {
  /// proot container: near-native speed, RAM/disk limits only monitored.
  container,

  /// QEMU VM without KVM: real limits and isolation, but much slower.
  vm;

  String get label => switch (this) {
    MachineBackend.container => 'Container (fast)',
    MachineBackend.vm => 'Virtual machine (slow)',
  };

  String get description => switch (this) {
    MachineBackend.container =>
      'Near-native speed. RAM and disk limits are shown and monitored, '
          'but not enforced. No Docker.',
    MachineBackend.vm =>
      'Fully emulated ARM64 computer with fixed RAM, disk and CPU limits. '
          'About 5-10x slower without KVM.',
  };
}

/// Free space around the desktop, so panels and menus stay clear of rounded
/// screen corners. Takes effect when the machine starts.
enum ScreenMargin {
  auto,
  none,
  small,
  medium,
  large;

  String get label => switch (this) {
    ScreenMargin.auto => 'Auto',
    ScreenMargin.none => 'None',
    ScreenMargin.small => 'Small',
    ScreenMargin.medium => 'Medium',
    ScreenMargin.large => 'Large',
  };
}

enum MachineStatus { stopped, starting, running, stopping, error }

/// Machine configuration. Immutable; change it via [copyWith].
class Machine {
  const Machine({
    required this.id,
    required this.name,
    required this.backend,
    required this.cpuCores,
    required this.ramMb,
    required this.diskGb,
    required this.createdAt,
    this.screenMargin = ScreenMargin.auto,
    this.shareStorage = true,
    this.useGpu = true,
    this.locked = false,
    this.encrypted = false,
  });

  final String id;
  final String name;
  final MachineBackend backend;
  final int cpuCores;
  final int ramMb;
  final int diskGb;
  final DateTime createdAt;
  final ScreenMargin screenMargin;

  /// Mount the phone's shared storage at /mnt/android (container only).
  final bool shareStorage;

  /// Draw OpenGL on the phone's GPU instead of the CPU (container only).
  final bool useGpu;

  /// Ask for fingerprint, face or the screen lock before starting, opening,
  /// changing or deleting the machine.
  final bool locked;

  /// /home and /root are encrypted while the machine is stopped. The native
  /// side holds the actual state; this follows it.
  final bool encrypted;

  /// Whether the user has to unlock before using the machine.
  bool get protected => locked || encrypted;

  Machine copyWith({
    String? name,
    MachineBackend? backend,
    int? cpuCores,
    int? ramMb,
    int? diskGb,
    ScreenMargin? screenMargin,
    bool? shareStorage,
    bool? useGpu,
    bool? locked,
    bool? encrypted,
  }) => Machine(
    id: id,
    name: name ?? this.name,
    backend: backend ?? this.backend,
    cpuCores: cpuCores ?? this.cpuCores,
    ramMb: ramMb ?? this.ramMb,
    diskGb: diskGb ?? this.diskGb,
    createdAt: createdAt,
    screenMargin: screenMargin ?? this.screenMargin,
    shareStorage: shareStorage ?? this.shareStorage,
    useGpu: useGpu ?? this.useGpu,
    locked: locked ?? this.locked,
    encrypted: encrypted ?? this.encrypted,
  );

  Map<String, Object?> toJson() => {
    'id': id,
    'name': name,
    'backend': backend.name,
    'cpuCores': cpuCores,
    'ramMb': ramMb,
    'diskGb': diskGb,
    'createdAt': createdAt.toIso8601String(),
    'screenMargin': screenMargin.name,
    'shareStorage': shareStorage,
    'useGpu': useGpu,
    'locked': locked,
    'encrypted': encrypted,
  };

  factory Machine.fromJson(Map<String, Object?> json) => Machine(
    id: json['id'] as String,
    name: json['name'] as String,
    backend: MachineBackend.values.byName(json['backend'] as String),
    cpuCores: json['cpuCores'] as int,
    ramMb: json['ramMb'] as int,
    diskGb: json['diskGb'] as int,
    createdAt: DateTime.parse(json['createdAt'] as String),
    // Missing in machines saved by older versions.
    screenMargin:
        ScreenMargin.values.asNameMap()[json['screenMargin']] ??
        ScreenMargin.auto,
    shareStorage: json['shareStorage'] as bool? ?? true,
    useGpu: json['useGpu'] as bool? ?? true,
    locked: json['locked'] as bool? ?? false,
    encrypted: json['encrypted'] as bool? ?? false,
  );
}
