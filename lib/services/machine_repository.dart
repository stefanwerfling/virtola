import 'dart:convert';
import 'dart:io';

import 'package:path_provider/path_provider.dart';

import '../models/machine.dart';

/// Speichert die Maschinen-Konfigurationen als JSON-Datei.
class MachineRepository {
  MachineRepository({Future<Directory> Function()? baseDir})
    : _baseDir = baseDir ?? getApplicationSupportDirectory;

  final Future<Directory> Function() _baseDir;

  Future<File> _file() async =>
      File('${(await _baseDir()).path}/machines.json');

  Future<List<Machine>> loadAll() async {
    final file = await _file();
    if (!await file.exists()) return [];
    final data = jsonDecode(await file.readAsString()) as List<dynamic>;
    return data
        .map((e) => Machine.fromJson((e as Map).cast<String, Object?>()))
        .toList();
  }

  Future<void> saveAll(List<Machine> machines) async {
    final file = await _file();
    await file.parent.create(recursive: true);
    // Erst in Temp-Datei schreiben und dann umbenennen, damit ein Absturz
    // waehrend des Schreibens die Konfiguration nicht zerstoert.
    final tmp = File('${file.path}.tmp');
    await tmp.writeAsString(
      const JsonEncoder.withIndent('  ')
          .convert(machines.map((m) => m.toJson()).toList()),
    );
    await tmp.rename(file.path);
  }
}
