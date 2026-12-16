import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:virtola/main.dart';
import 'package:virtola/models/machine.dart';
import 'package:virtola/services/host_platform.dart';
import 'package:virtola/services/machine_controller.dart';
import 'package:virtola/services/machine_repository.dart';

void main() {
  late Directory tmp;
  late MachineRepository repo;

  setUp(() {
    tmp = Directory.systemTemp.createTempSync('virtola_test');
    repo = MachineRepository(baseDir: () async => tmp);
  });
  tearDown(() => tmp.deleteSync(recursive: true));

  final sample = Machine(
    id: 'abc',
    name: 'Mint',
    backend: MachineBackend.vm,
    cpuCores: 4,
    ramMb: 4096,
    diskGb: 32,
    createdAt: DateTime(2026, 12, 16),
  );

  test('Machine JSON roundtrip', () {
    final copy = Machine.fromJson(sample.toJson());
    expect(copy.toJson(), sample.toJson());
  });

  test('Repository speichert und laedt', () async {
    expect(await repo.loadAll(), isEmpty);
    await repo.saveAll([sample]);
    final loaded = await repo.loadAll();
    expect(loaded.single.toJson(), sample.toJson());
  });

  testWidgets('Maschine anlegen ueber die Oberflaeche', (tester) async {
    tester.view.physicalSize = const Size(1600, 1000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    final controller = MachineController(
      repository: _MemoryRepository(),
      host: _FakeHost(),
    );
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    await tester.pumpAndSettle();

    expect(find.textContaining('Noch keine Maschine'), findsOneWidget);

    await tester.tap(find.text('Neue Maschine'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextFormField), 'Dev-Mint');
    await tester.tap(find.text('Speichern'));
    await tester.pumpAndSettle();

    expect(find.text('Dev-Mint'), findsOneWidget);
    expect(controller.machines.single.name, 'Dev-Mint');
    expect(controller.machines.single.backend, MachineBackend.container);
  });
}

class _MemoryRepository extends MachineRepository {
  List<Machine> _data = [];

  @override
  Future<List<Machine>> loadAll() async => List.of(_data);

  @override
  Future<void> saveAll(List<Machine> machines) async =>
      _data = List.of(machines);
}

/// Ohne MethodChannel: im Fake-Async-Zone des Widget-Tests wuerde ein
/// unbeantworteter Plattformaufruf den Test endlos blockieren.
class _FakeHost extends HostPlatform {
  @override
  Future<HostInfo> hostInfo() async => HostInfo.fallback;
}
