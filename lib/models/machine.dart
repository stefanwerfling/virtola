/// Art, wie eine Maschine ausgefuehrt wird.
enum MachineBackend {
  /// proot-Container: nahezu native Geschwindigkeit, RAM/Speicher nur ueberwacht.
  container,

  /// QEMU-VM ohne KVM: echte Limits und Isolation, aber deutlich langsamer.
  vm;

  String get label => switch (this) {
    MachineBackend.container => 'Container (schnell)',
    MachineBackend.vm => 'Virtuelle Maschine (langsam)',
  };

  String get description => switch (this) {
    MachineBackend.container =>
      'Nahezu native Geschwindigkeit. RAM- und Speichergrenzen werden '
          'angezeigt und ueberwacht, aber nicht erzwungen. Kein Docker.',
    MachineBackend.vm =>
      'Vollstaendig emulierter ARM64-Rechner mit festen RAM-, Speicher- und '
          'CPU-Grenzen. Ohne KVM etwa 5-10x langsamer.',
  };
}

enum MachineStatus { stopped, starting, running, stopping, error }

/// Konfiguration einer Maschine. Unveraenderlich, Aenderungen ueber [copyWith].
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
