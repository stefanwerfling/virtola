import 'machine_template.dart';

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

  String get shortLabel => switch (this) {
    MachineBackend.container => 'Container',
    MachineBackend.vm => 'Virtual machine',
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

/// Marks a [Machine.copyWith] argument that was not given (null is a value).
const Object _keep = Object();

/// Languages offered for Linux, as locale and the language's own name.
const machineLanguages = <(String, String)>[
  ('en_US.UTF-8', 'English (US)'),
  ('en_GB.UTF-8', 'English (UK)'),
  ('de_DE.UTF-8', 'Deutsch (Deutschland)'),
  ('de_AT.UTF-8', 'Deutsch (Österreich)'),
  ('de_CH.UTF-8', 'Deutsch (Schweiz)'),
  ('fr_FR.UTF-8', 'Français'),
  ('es_ES.UTF-8', 'Español'),
  ('it_IT.UTF-8', 'Italiano'),
  ('nl_NL.UTF-8', 'Nederlands'),
  ('pt_PT.UTF-8', 'Português (Portugal)'),
  ('pt_BR.UTF-8', 'Português (Brasil)'),
  ('pl_PL.UTF-8', 'Polski'),
  ('cs_CZ.UTF-8', 'Čeština'),
  ('da_DK.UTF-8', 'Dansk'),
  ('sv_SE.UTF-8', 'Svenska'),
  ('nb_NO.UTF-8', 'Norsk bokmål'),
  ('fi_FI.UTF-8', 'Suomi'),
  ('tr_TR.UTF-8', 'Türkçe'),
  ('ru_RU.UTF-8', 'Русский'),
  ('uk_UA.UTF-8', 'Українська'),
  ('ja_JP.UTF-8', '日本語'),
  ('ko_KR.UTF-8', '한국어'),
  ('zh_CN.UTF-8', '中文（简体）'),
];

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
    this.language,
    this.locked = false,
    this.encrypted = false,
    this.template = MachineTemplate.defaultId,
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

  /// Linux's language as a locale such as "de_DE.UTF-8"; null follows the
  /// phone's language.
  final String? language;

  /// Ask for fingerprint, face or the screen lock before starting, opening,
  /// changing or deleting the machine.
  final bool locked;

  /// /home and /root are encrypted while the machine is stopped. The native
  /// side holds the actual state; this follows it.
  final bool encrypted;

  /// Id of the template the machine is set up from (see [MachineTemplate]);
  /// chosen when it is created, fixed after that.
  final String template;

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
    Object? language = _keep,
    bool? locked,
    bool? encrypted,
    String? template,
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
    language: identical(language, _keep) ? this.language : language as String?,
    locked: locked ?? this.locked,
    encrypted: encrypted ?? this.encrypted,
    template: template ?? this.template,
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
    'language': language,
    'locked': locked,
    'encrypted': encrypted,
    'template': template,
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
    language: json['language'] as String?,
    locked: json['locked'] as bool? ?? false,
    encrypted: json['encrypted'] as bool? ?? false,
    // Machines from before templates are all Linux Mint.
    template: json['template'] as String? ?? MachineTemplate.defaultId,
  );
}
