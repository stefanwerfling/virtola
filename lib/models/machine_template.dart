/// What a machine is set up from: a base image and a provisioning script
/// (see Templates.kt). Linux Mint comes with the app; others will be
/// downloaded.
class MachineTemplate {
  const MachineTemplate({
    required this.id,
    required this.version,
    required this.name,
    required this.description,
    required this.baseImage,
    required this.builtIn,
  });

  /// The template of machines that have none recorded (set up before
  /// templates existed), and the one offered first.
  static const defaultId = 'mint';

  /// Linux Mint as built into the app; shown until the phone's list is read.
  static const mint = MachineTemplate(
    id: defaultId,
    version: '',
    name: 'Linux Mint',
    description:
        "Cinnamon with Linux Mint's tools and look (LMDE 7), on Debian 13.",
    baseImage: 'debian/trixie',
    builtIn: true,
  );

  final String id;

  /// The provisioning script's version; machines set up with another one
  /// are outdated.
  final String version;
  final String name;
  final String description;

  /// Image on linuxcontainers.org, e.g. "debian/trixie".
  final String baseImage;

  /// Comes with the app (nothing to download).
  final bool builtIn;

  factory MachineTemplate.fromMap(Map<String, Object?> m) => MachineTemplate(
    id: m['id'] as String,
    version: m['version'] as String? ?? '',
    name: m['name'] as String? ?? m['id'] as String,
    description: m['description'] as String? ?? '',
    baseImage: m['baseImage'] as String? ?? '',
    builtIn: m['builtIn'] as bool? ?? false,
  );
}

/// A template the catalog offers for download.
class CatalogTemplate {
  const CatalogTemplate({
    required this.id,
    required this.version,
    required this.name,
    required this.description,
    this.imageSize,
  });

  final String id;
  final String version;
  final String name;
  final String description;

  /// Size of its ready-made machine in bytes, if it has one.
  final int? imageSize;

  factory CatalogTemplate.fromMap(Map<String, Object?> m) => CatalogTemplate(
    id: m['id'] as String,
    version: m['version'] as String? ?? '',
    name: m['name'] as String? ?? m['id'] as String,
    description: m['description'] as String? ?? '',
    imageSize: (m['imageSize'] as num?)?.toInt(),
  );
}

/// The catalog as last read: [offline] when it is the copy kept on the
/// phone, with [error] saying why it could not be fetched.
class TemplateCatalog {
  const TemplateCatalog({
    required this.entries,
    required this.offline,
    this.error,
  });

  static const empty = TemplateCatalog(entries: [], offline: true);

  final List<CatalogTemplate> entries;
  final bool offline;
  final String? error;
}
