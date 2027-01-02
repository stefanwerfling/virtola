import 'dart:typed_data';
import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:virtola/main.dart';
import 'package:virtola/pages/machine_actions.dart';
import 'package:virtola/widgets/machine_widgets.dart';
import 'package:virtola/models/machine.dart';
import 'package:virtola/models/machine_template.dart';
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

  test('Settings survive JSON and default for older machines', () {
    final json = sample.copyWith(screenMargin: ScreenMargin.large).toJson();
    expect(Machine.fromJson(json).screenMargin, ScreenMargin.large);
    final old = sample.toJson()
      ..remove('screenMargin')
      ..remove('shareStorage')
      ..remove('useGpu')
      ..remove('locked')
      ..remove('encrypted');
    expect(Machine.fromJson(old).screenMargin, ScreenMargin.auto);
    expect(Machine.fromJson(old).shareStorage, isTrue);
    final off = sample.copyWith(shareStorage: false).toJson();
    expect(Machine.fromJson(off).shareStorage, isFalse);
    expect(Machine.fromJson(old).useGpu, isTrue);
    final cpu = sample.copyWith(useGpu: false).toJson();
    expect(Machine.fromJson(cpu).useGpu, isFalse);
    expect(Machine.fromJson(old).protected, isFalse);
    final locked = Machine.fromJson(sample.copyWith(locked: true).toJson());
    expect(
      (locked.locked, locked.encrypted, locked.protected),
      (true, false, true),
    );
    final sealed = Machine.fromJson(sample.copyWith(encrypted: true).toJson());
    expect((sealed.encrypted, sealed.protected), (true, true));
  });

  test('The template survives JSON; older machines are Linux Mint', () {
    expect(sample.template, MachineTemplate.defaultId);
    final debian = sample.copyWith(template: 'debian-minimal');
    expect(Machine.fromJson(debian.toJson()).template, 'debian-minimal');
    final old = sample.toJson()..remove('template');
    expect(Machine.fromJson(old).template, 'mint');
    // Changing other settings keeps it.
    expect(debian.copyWith(cpuCores: 2).template, 'debian-minimal');
  });

  test('Templates read from the phone, with defaults for missing fields', () {
    final t = MachineTemplate.fromMap({'id': 'debian-minimal'});
    expect(
      (t.id, t.name, t.builtIn, t.version),
      ('debian-minimal', 'debian-minimal', false, ''),
    );
  });

  test('Language follows the phone unless set, and can be reset', () {
    expect(Machine.fromJson(sample.toJson()).language, isNull);
    final german = sample.copyWith(language: 'de_DE.UTF-8');
    expect(Machine.fromJson(german.toJson()).language, 'de_DE.UTF-8');
    // copyWith without the argument keeps it; null resets to the phone's.
    expect(german.copyWith(cpuCores: 2).language, 'de_DE.UTF-8');
    expect(german.copyWith(language: null).language, isNull);
  });

  test('Repository saves and loads', () async {
    expect(await repo.loadAll(), isEmpty);
    await repo.saveAll([sample]);
    final loaded = await repo.loadAll();
    expect(loaded.single.toJson(), sample.toJson());
  });

  testWidgets('Create a machine through the UI', (tester) async {
    tester.view.physicalSize = const Size(1600, 1000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    final host = _FakeHost();
    final controller = MachineController(
      repository: _MemoryRepository(),
      host: host,
    );
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    await tester.pumpAndSettle();

    expect(find.textContaining('No machines yet'), findsOneWidget);

    await tester.tap(find.text('New machine'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextFormField), 'Dev-Mint');
    await tester.tap(find.text('Save'));
    // The setup progress bar animates forever, so pumpAndSettle would time out.
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));

    expect(find.text('Dev-Mint'), findsOneWidget);
    expect(controller.machines.single.name, 'Dev-Mint');
    final machine = controller.machines.single;
    expect(machine.backend, MachineBackend.container);

    // A new container machine is set up right away.
    expect(host.installCalls, [machine.id]);
    expect(find.text('Preparing setup ...'), findsOneWidget);

    host.events.add((
      machine.id,
      const InstallProgress(InstallPhase.downloading, fraction: 0.42),
    ));
    await tester.pump();
    expect(find.text('Downloading Debian 42 %'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsOneWidget);

    host.events.add((machine.id, const InstallProgress(InstallPhase.done)));
    await tester.pump();
    expect(controller.isInstalled(machine), isTrue);
    expect(find.text('Start'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsNothing);

    controller.dispose();
  });

  testWidgets('A new machine is set up from the chosen template', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(1000, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    const debian = MachineTemplate(
      id: 'debian-minimal',
      version: '1',
      name: 'Debian (XFCE)',
      description: 'Lean',
      baseImage: 'debian/trixie',
      builtIn: false,
    );
    final host = _FakeHost()..templateList = [MachineTemplate.mint, debian];
    final controller = MachineController(
      repository: _MemoryRepository(),
      host: host,
    );
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    await tester.pumpAndSettle();

    await tester.tap(find.text('New machine'));
    await tester.pumpAndSettle();
    expect(find.text('Linux Mint'), findsOneWidget);
    await tester.tap(find.text('Debian (XFCE)'));
    await tester.pump();
    // The name still at its default follows the template.
    expect(find.widgetWithText(TextFormField, 'Debian (XFCE)'), findsOneWidget);
    await tester.tap(find.text('Save'));
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));

    final machine = controller.machines.single;
    expect(machine.template, 'debian-minimal');
    expect(host.installTemplates, ['debian-minimal']);
    controller.dispose();
  });

  test('Failed setup can be retried', () async {
    final host = _FakeHost();
    final controller = MachineController(
      repository: _MemoryRepository(),
      host: host,
    );
    await controller.load();
    await controller.save(sample.copyWith(backend: MachineBackend.container));
    final m = controller.machines.single;

    host.events.add((
      m.id,
      const InstallProgress(InstallPhase.error, message: 'offline'),
    ));
    await Future<void>.delayed(Duration.zero);
    expect(controller.isInstalling(m), isFalse);
    expect(controller.installProgressOf(m)?.message, 'offline');

    expect(await controller.install(m), isNull);
    expect(host.installCalls, [m.id, m.id]);
    expect(controller.isInstalling(m), isTrue);
    controller.dispose();
  });

  group('Import', () {
    late _FakeHost host;
    late MachineController controller;
    final exported = sample.copyWith(backend: MachineBackend.container);

    setUp(() async {
      host = _FakeHost()
        ..picked = PickedImport(
          uri: 'content://file',
          config: exported.toJson(),
          configDigest: 'digest',
          fileName: 'Mint.virtola.tar.gz',
          sizeBytes: 3 << 30,
          freeBytes: 2 << 30,
        );
      controller = MachineController(
        repository: _MemoryRepository(),
        host: host,
      );
      await controller.load();
      await controller.save(exported); // same name as the import
    });
    tearDown(() => controller.dispose());

    test('adds the machine under a new id once unpacked', () async {
      final notices = <String>[];
      controller.notices.listen(notices.add);
      final (:preview, :error) = await controller.pickImport();
      expect(error, isNull);
      // Nothing is added before the user agrees.
      expect(controller.machines, hasLength(1));
      expect(host.importCalls, isEmpty);
      expect(preview!.renamedFrom, 'Mint');
      expect(await controller.importMachine(preview), isNull);
      final m = controller.machines.last;
      expect(m.id, isNot(exported.id));
      expect(m.name, 'Mint (imported)');
      expect(host.importCalls, [(m.id, 'content://file', 'digest')]);
      expect(controller.isInstalling(m), isTrue);
      // The installer does not set it up from scratch.
      expect(host.installCalls, [exported.id]);

      host.events.add((m.id, const InstallProgress(InstallPhase.done)));
      await Future<void>.delayed(Duration.zero);
      await Future<void>.delayed(Duration.zero);
      expect(controller.isInstalled(m), isTrue);
      expect(notices, ['"Mint (imported)" has been imported.']);
    });

    test('drops the machine when unpacking fails', () async {
      final notices = <String>[];
      controller.notices.listen(notices.add);
      await controller.importMachine((await controller.pickImport()).preview!);
      final id = controller.machines.last.id;
      host.events.add((
        id,
        const InstallProgress(InstallPhase.error, message: 'damaged'),
      ));
      await Future<void>.delayed(Duration.zero);
      expect(controller.machines.map((m) => m.id), [exported.id]);
      expect(notices, ['Import of "Mint (imported)" failed: damaged']);
    });

    testWidgets('shows what is in the file before importing', (tester) async {
      final (:preview, error: _) = await controller.pickImport();
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: ImportDialog(
              preview: preview!,
              host: const HostInfo(
                cpuCores: 8,
                totalRamMb: 2048,
                freeStorageGb: 2,
                abi: 'arm64-v8a',
              ),
            ),
          ),
        ),
      );
      expect(find.text('Import "Mint (imported)"?'), findsOneWidget);
      expect(find.text('Mint.virtola.tar.gz · 3.0 GB'), findsOneWidget);
      expect(find.textContaining('exists already'), findsOneWidget);
      expect(find.textContaining('this phone has 2.0 GB'), findsOneWidget);
      expect(find.textContaining('Not enough free space'), findsOneWidget);
      expect(find.textContaining('cores; this phone'), findsNothing);
    });
  });

  group('Start and stop', () {
    late _FakeHost host;
    late MachineController controller;
    final m = sample.copyWith(backend: MachineBackend.container);

    setUp(() async {
      host = _FakeHost()..installed = {m.id};
      final repo = _MemoryRepository();
      await repo.saveAll([m]);
      controller = MachineController(repository: repo, host: host);
      await controller.load();
    });
    tearDown(() => controller.dispose());

    test('start and stop change the status', () async {
      expect(await controller.start(m), isNull);
      expect(controller.statusOf(m), MachineStatus.running);
      expect(await controller.stop(m), isNull);
      expect(controller.statusOf(m), MachineStatus.stopped);
    });

    test('a crash right after start is not overwritten', () async {
      host.onStart = (m) =>
          host.status.add(StatusEvent(m.id, running: false, message: 'exit 1'));
      await controller.start(m);
      expect(controller.statusOf(m), MachineStatus.error);
      expect(controller.errorOf(m), 'exit 1');
    });

    test('a crash while running shows the error', () async {
      await controller.start(m);
      host.status.add(StatusEvent(m.id, running: false, message: 'killed'));
      await Future<void>.delayed(Duration.zero);
      expect(controller.statusOf(m), MachineStatus.error);
      expect(controller.errorOf(m), 'killed');

      // Starting again clears the error.
      await controller.start(m);
      expect(controller.errorOf(m), isNull);
      expect(controller.statusOf(m), MachineStatus.running);
    });

    test('the desktop session follows the status', () async {
      const session = DesktopSession(display: 1, width: 1920, height: 1080);
      host.status.add(StatusEvent(m.id, running: true, session: session));
      await Future<void>.delayed(Duration.zero);
      expect(controller.statusOf(m), MachineStatus.running);
      expect(controller.sessionOf(m)?.width, 1920);

      host.status.add(StatusEvent(m.id, running: false));
      await Future<void>.delayed(Duration.zero);
      expect(controller.sessionOf(m), isNull);
    });

    test('usage is shown while running and cleared on stop', () async {
      await controller.start(m);
      host.stats.add((m.id, const MachineStats(memoryMb: 1500, processes: 40)));
      host.disk.add((m.id, 3000));
      await Future<void>.delayed(Duration.zero);
      expect(controller.statsOf(m)?.memoryMb, 1500);
      expect(controller.diskMbOf(m), 3000);

      host.status.add(StatusEvent(m.id, running: false));
      await Future<void>.delayed(Duration.zero);
      expect(controller.statsOf(m), isNull);
      // Disk usage stays known while stopped.
      expect(controller.diskMbOf(m), 3000);

      // A late sample after the stop is dropped.
      host.stats.add((m.id, const MachineStats(memoryMb: 1, processes: 1)));
      await Future<void>.delayed(Duration.zero);
      expect(controller.statsOf(m), isNull);
    });

    test('machines that are not set up cannot start', () async {
      host.installed.clear();
      final c = MachineController(repository: _MemoryRepository(), host: host);
      await c.load();
      expect(await c.start(m), isNotNull);
      c.dispose();
    });
  });

  testWidgets('Warns about the child process limit before starting', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(1600, 1000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    final m = sample.copyWith(backend: MachineBackend.container);
    final host = _FakeHost()
      ..installed = {m.id}
      ..limited = true;
    final repo = _MemoryRepository();
    await repo.saveAll([m]);
    final controller = MachineController(repository: repo, host: host);
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    await tester.pumpAndSettle();

    // "Open developer options" does not start the machine.
    await tester.tap(find.text('Start'));
    await tester.pumpAndSettle();
    expect(find.text('Android will stop the desktop'), findsOneWidget);
    await tester.tap(find.text('Open developer options'));
    await tester.pumpAndSettle();
    expect(host.developerOptionsCalls, 1);
    expect(controller.statusOf(m), MachineStatus.stopped);

    // "Start anyway" does.
    await tester.tap(find.text('Start'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Start anyway'));
    await tester.pumpAndSettle();
    expect(controller.statusOf(m), MachineStatus.running);
    expect(host.openCalls, [m.id]);
    controller.dispose();
  });

  testWidgets('A machine from an older setup offers an update', (tester) async {
    tester.view.physicalSize = const Size(1600, 1000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    final m = sample.copyWith(backend: MachineBackend.container);
    final host = _FakeHost()..outdated = {m.id};
    final repo = _MemoryRepository();
    await repo.saveAll([m]);
    final controller = MachineController(repository: repo, host: host);
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    await tester.pumpAndSettle();

    expect(find.text('Update needed'), findsOneWidget);
    expect(find.text('Not set up'), findsNothing);
    await tester.tap(find.text('Update'));
    // Not pumpAndSettle: the setup's progress indicator keeps animating.
    await tester.pump();
    expect(host.installCalls, [m.id]);

    host.events.add((m.id, const InstallProgress(InstallPhase.done)));
    await tester.pumpAndSettle();
    expect(find.text('Update needed'), findsNothing);
    expect(find.text('Start'), findsOneWidget);
    controller.dispose();
  });

  testWidgets('Templates are downloaded, updated and removed', (tester) async {
    tester.view.physicalSize = const Size(1000, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    const debian = MachineTemplate(
      id: 'debian-minimal',
      version: '1',
      name: 'Debian (XFCE)',
      description: 'Lean',
      baseImage: 'debian/trixie',
      builtIn: false,
    );
    final host = _FakeHost()
      ..catalog = const TemplateCatalog(
        entries: [
          CatalogTemplate(
            id: 'debian-minimal',
            version: '1',
            name: 'Debian (XFCE)',
            description: 'Lean',
          ),
        ],
        offline: false,
      );
    host.onDownload = (id) =>
        host.templateList = [MachineTemplate.mint, debian];
    final repo = _MemoryRepository();
    final controller = MachineController(repository: repo, host: host);
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    await tester.pumpAndSettle();

    await tester.tap(find.text('Templates'));
    await tester.pumpAndSettle();
    expect(find.text('Linux Mint'), findsOneWidget);
    expect(find.text('Comes with Virtola'), findsOneWidget);
    expect(find.text('Available to download'), findsOneWidget);

    await tester.tap(find.text('Download'));
    await tester.pumpAndSettle();
    expect(host.templateCalls, ['download debian-minimal']);
    expect(find.text('Available to download'), findsNothing);
    expect(find.text('Version 1'), findsOneWidget);
    expect(find.textContaining('Update to'), findsNothing);

    // A newer version in the catalog: offered as an update.
    host.catalog = const TemplateCatalog(
      entries: [
        CatalogTemplate(
          id: 'debian-minimal',
          version: '2',
          name: 'Debian (XFCE)',
          description: 'Lean',
        ),
      ],
      offline: false,
    );
    await tester.tap(find.byTooltip('Check for templates'));
    await tester.pumpAndSettle();
    expect(find.text('Update to 2'), findsOneWidget);

    host.onDelete = (id) => host.templateList = [MachineTemplate.mint];
    await tester.tap(find.byTooltip('Remove'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, 'Remove'));
    await tester.pumpAndSettle();
    expect(host.templateCalls.last, 'delete debian-minimal');
    expect(find.text('Available to download'), findsOneWidget);
    controller.dispose();
  });

  testWidgets('A template is loaded from a file after a warning', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(1000, 1600);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    final host = _FakeHost()
      ..pickedTemplate = const PickedTemplate(
        uri: 'content://x/mine.virtola-template',
        id: 'mine',
        version: '3',
        name: 'My desktop',
        description: 'Mine',
      );
    host.onDownload = (_) => host.templateList = [
      MachineTemplate.mint,
      const MachineTemplate(
        id: 'mine',
        version: '3',
        name: 'My desktop',
        description: 'Mine',
        baseImage: 'debian/trixie',
        builtIn: false,
        fromFile: true,
      ),
    ];
    final controller = MachineController(
      repository: _MemoryRepository(),
      host: host,
    );
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Templates'));
    await tester.pumpAndSettle();

    await tester.tap(find.byTooltip('Load from a file'));
    await tester.pumpAndSettle();
    expect(find.text('Load My desktop?'), findsOneWidget);
    expect(find.textContaining('nothing vouches for it'), findsOneWidget);
    await tester.tap(find.widgetWithText(FilledButton, 'Load'));
    await tester.pumpAndSettle();
    expect(host.templateCalls, ['load content://x/mine.virtola-template']);
    expect(find.text('Version 3, from a file'), findsOneWidget);
    controller.dispose();
  });

  testWidgets('Usage over the limit is marked', (tester) async {
    tester.view.physicalSize = const Size(1600, 1000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    final m = sample.copyWith(backend: MachineBackend.container, ramMb: 2048);
    final host = _FakeHost()..installed = {m.id};
    final repo = _MemoryRepository();
    await repo.saveAll([m]);
    final controller = MachineController(repository: repo, host: host);
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    // Not controller.start(): its awaited timer never fires in fake async.
    host.status.add(StatusEvent(m.id, running: true));
    await tester.pump();
    host.stats.add((
      m.id,
      const MachineStats(memoryMb: 3072, processes: 58, cpuPercent: 12),
    ));
    host.disk.add((m.id, 4096));
    await tester.pumpAndSettle();

    expect(find.textContaining('Memory  3.0 / 2.0 GB - over limit'), findsOne);
    expect(find.textContaining('CPU  12 %'), findsOne);
    expect(find.textContaining('Disk  4.0 / 32 GB'), findsOne);
    expect(find.textContaining('Processes  58'), findsOne);
    controller.dispose();
  });

  testWidgets('A machine\'s page shows it and can delete it', (tester) async {
    tester.view.physicalSize = const Size(1600, 1000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    final m = sample.copyWith(backend: MachineBackend.container);
    final host = _FakeHost()..installed = {m.id};
    final repo = _MemoryRepository();
    await repo.saveAll([m]);
    final controller = MachineController(repository: repo, host: host);
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    await tester.pumpAndSettle();

    await tester.tap(find.text('Mint'));
    await tester.pumpAndSettle();
    expect(find.text('Configuration'), findsOneWidget);
    expect(find.text('4 cores'), findsOneWidget);
    expect(find.text('Phone language'), findsOneWidget);

    // The page is one box: everything is built, but not all on screen.
    await tester.ensureVisible(find.text('Delete'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Delete'));
    await tester.pumpAndSettle();
    expect(find.text('Delete "Mint"?'), findsOneWidget);
    await tester.tap(find.widgetWithText(FilledButton, 'Delete'));
    await tester.pumpAndSettle();

    expect(controller.machines, isEmpty);
    expect(find.textContaining('No machines yet'), findsOneWidget);
    controller.dispose();
  });

  testWidgets('Pages fit a narrow phone', (tester) async {
    tester.view.physicalSize = const Size(320, 640);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    final m = sample.copyWith(
      backend: MachineBackend.container,
      name: 'A machine with a rather long name for a phone',
    );
    final host = _FakeHost()..installed = {m.id};
    final repo = _MemoryRepository();
    await repo.saveAll([m]);
    final controller = MachineController(repository: repo, host: host);
    await controller.load();
    await tester.pumpWidget(VirtolaApp(controller: controller));
    host.status.add(StatusEvent(m.id, running: true));
    host.stats.add((
      m.id,
      const MachineStats(memoryMb: 1024, processes: 40, cpuPercent: 30),
    ));
    host.disk.add((m.id, 2048));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);

    await tester.tap(find.text(m.name));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    expect(find.text('Usage'), findsOneWidget);

    await tester.pageBack();
    await tester.pumpAndSettle();
    await tester.tap(find.text('New machine'));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    expect(find.text('Template'), findsOneWidget);
    await tester.scrollUntilVisible(
      find.text('Resources'),
      200,
      scrollable: find
          .descendant(
            of: find.byType(ListView),
            matching: find.byType(Scrollable),
          )
          .first,
    );
    expect(tester.takeException(), isNull);
    controller.dispose();
  });

  test('A JPEG\'s size is read from its frame header', () {
    final jpeg = Uint8List.fromList([
      0xFF, 0xD8, // start of image
      0xFF, 0xE0, 0x00, 0x04, 0x00, 0x00, // APP0, skipped
      0xFF, 0xC4, 0x00, 0x04, 0x00, 0x00, // DHT, not a frame
      0xFF, 0xC0, 0x00, 0x11, 0x08, // SOF0, 8 bit
      0x04, 0x38, 0x09, 0x0C, // 1080 x 2316
      0x03, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    ]);
    expect(jpegSize(jpeg), const Size(2316, 1080));
    expect(jpegSize(Uint8List.fromList([0xFF, 0xD8, 0x00])), isNull);
  });

  test('VM machines are not set up automatically', () async {
    final host = _FakeHost();
    final controller = MachineController(
      repository: _MemoryRepository(),
      host: host,
    );
    await controller.load();
    await controller.save(sample);
    expect(host.installCalls, isEmpty);
    expect(await controller.install(sample), isNotNull);
    controller.dispose();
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

/// No MethodChannel: in the widget test's fake-async zone an unanswered
/// platform call would block the test forever.
class _FakeHost extends HostPlatform {
  @override
  Future<bool> batteryOptimized() async => false;

  @override
  Future<({bool encrypted, bool deviceKey})> homeInfo(String id) async =>
      (encrypted: false, deviceKey: false);

  @override
  Future<bool> deviceSecure() async => false;

  @override
  Future<Uint8List?> preview(String id) async => null;

  final events = StreamController<(String, InstallProgress)>.broadcast();
  final status = StreamController<StatusEvent>.broadcast();
  final installCalls = <String>[];
  Set<String> installed = {};

  /// Called inside start(), e.g. to emit a crash before start() returns.
  void Function(Machine)? onStart;

  @override
  Future<HostInfo> hostInfo() async => HostInfo.fallback;

  List<MachineTemplate> templateList = const [MachineTemplate.mint];

  @override
  Future<List<MachineTemplate>> templates() async => templateList;

  TemplateCatalog catalog = TemplateCatalog.empty;
  final templateCalls = <String>[];
  void Function(String id)? onDownload;
  void Function(String id)? onDelete;

  @override
  Future<TemplateCatalog> templateCatalog({bool refresh = true}) async =>
      catalog;

  @override
  Future<void> downloadTemplate(String id) async {
    templateCalls.add('download $id');
    onDownload?.call(id);
  }

  PickedTemplate? pickedTemplate;

  @override
  Future<PickedTemplate?> pickTemplateFile() async => pickedTemplate;

  @override
  Future<void> loadTemplateFile(String uri) async {
    templateCalls.add('load $uri');
    onDownload?.call(uri);
  }

  @override
  Future<void> deleteTemplate(String id) async {
    templateCalls.add('delete $id');
    onDelete?.call(id);
  }

  bool limited = false;
  int developerOptionsCalls = 0;

  @override
  Future<bool> childProcessesLimited() async => limited;

  @override
  Future<bool> storageAccess() async => true;

  @override
  Future<bool> openDeveloperOptions() async {
    developerOptionsCalls++;
    return true;
  }

  @override
  Stream<(String, InstallProgress)> installEvents() => events.stream;

  @override
  Stream<StatusEvent> statusEvents() => status.stream;

  final stats = StreamController<(String, MachineStats)>.broadcast();
  final disk = StreamController<(String, int)>.broadcast();

  @override
  Stream<(String, MachineStats)> statsEvents() => stats.stream;

  @override
  Stream<(String, int)> diskEvents() => disk.stream;

  @override
  Future<void> refreshDisk(Iterable<String> ids) async {}

  @override
  Future<Set<String>> installedIds() async => installed;

  Set<String> outdated = {};

  @override
  Future<Set<String>> outdatedIds() async => outdated;

  @override
  Future<Map<String, DesktopSession>> sessions() async => {};

  @override
  Future<void> start(Machine machine, {String? password}) async {
    onStart?.call(machine);
    await Future<void>.delayed(Duration.zero);
  }

  @override
  Future<void> stop(Machine machine) async {}

  final openCalls = <String>[];

  @override
  Future<void> openDesktop(Machine machine) async => openCalls.add(machine.id);

  final installTemplates = <String>[];

  @override
  Future<void> install(Machine machine) async {
    installCalls.add(machine.id);
    installTemplates.add(machine.template);
  }

  @override
  Future<void> deleteFiles(Machine machine) async {}

  PickedImport? picked;
  final importCalls = <(String, String, String)>[];

  @override
  Future<PickedImport?> pickImport() async => picked;

  @override
  Future<void> importMachine(
    String id,
    String uri,
    String configDigest,
  ) async => importCalls.add((id, uri, configDigest));

  @override
  Stream<({String id, String state, double? fraction, String? message})>
  exportEvents() => const Stream.empty();
}
