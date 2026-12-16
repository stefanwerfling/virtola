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
  });

  final String id;
  final String name;
  final MachineBackend backend;
  final int cpuCores;
  final int ramMb;
  final int diskGb;
  final DateTime createdAt;

  Machine copyWith({
    String? name,
    MachineBackend? backend,
    int? cpuCores,
    int? ramMb,
    int? diskGb,
  }) => Machine(
    id: id,
    name: name ?? this.name,
    backend: backend ?? this.backend,
    cpuCores: cpuCores ?? this.cpuCores,
    ramMb: ramMb ?? this.ramMb,
    diskGb: diskGb ?? this.diskGb,
    createdAt: createdAt,
  );

  Map<String, Object?> toJson() => {
    'id': id,
    'name': name,
    'backend': backend.name,
    'cpuCores': cpuCores,
    'ramMb': ramMb,
    'diskGb': diskGb,
    'createdAt': createdAt.toIso8601String(),
  };

  factory Machine.fromJson(Map<String, Object?> json) => Machine(
    id: json['id'] as String,
    name: json['name'] as String,
    backend: MachineBackend.values.byName(json['backend'] as String),
    cpuCores: json['cpuCores'] as int,
    ramMb: json['ramMb'] as int,
    diskGb: json['diskGb'] as int,
    createdAt: DateTime.parse(json['createdAt'] as String),
  );
}
