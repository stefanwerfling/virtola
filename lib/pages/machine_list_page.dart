import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import '../models/machine.dart';
import '../services/host_platform.dart';
import '../services/machine_controller.dart';
import 'machine_edit_page.dart';

class MachineListPage extends StatelessWidget {
  const MachineListPage({super.key, required this.controller});

  final MachineController controller;

  Future<void> _edit(BuildContext context, [Machine? machine]) async {
    if (machine != null &&
        await _unlock(context, machine, 'Unlock to change "${machine.name}"') ==
            null) {
      return;
    }
    final deviceSecure = await controller.deviceSecure();
    if (!context.mounted) return;
    var result = await Navigator.of(context).push<Machine>(
      MaterialPageRoute(
        builder: (_) => MachineEditPage(
          host: controller.hostInfo,
          machine: machine,
          deviceSecure: deviceSecure,
          installed: machine != null && controller.isInstalled(machine),
          onChangePassword: machine == null
              ? null
              : (pageContext) => _changePassword(pageContext, machine),
        ),
      ),
    );
    if (result == null || !context.mounted) return;
    // A new machine is set up right after saving.
    if (machine == null) await _checkBatteryOptimization(context);
    if (!context.mounted) return;
    if (machine != null && result.encrypted != machine.encrypted) {
      result = await _changeEncryption(context, machine, result);
    }
    await controller.save(result);
  }

  /// Encrypts or decrypts the home as [edited] asks; returns the machine as
  /// it ends up.
  Future<Machine> _changeEncryption(
    BuildContext context,
    Machine machine,
    Machine edited,
  ) async {
    final messenger = ScaffoldMessenger.of(context);
    if (edited.encrypted) {
      final password = await showDialog<String>(
        context: context,
        builder: (_) => const _NewPasswordDialog(),
      );
      if (password == null || !context.mounted) {
        return edited.copyWith(encrypted: false);
      }
      // Lets the Keystore key be made, for unlocking without the password.
      final deviceAuth =
          await controller.deviceSecure() &&
          await controller.authenticate(
            'Unlock with fingerprint or screen lock too',
            subtitle: 'Cancel to use only the password.',
          );
      if (!context.mounted) return edited.copyWith(encrypted: false);
      final error = await _withProgress(
        context,
        'Encrypting the home folder ...',
        () => controller.encryptHome(machine, password, deviceAuth: deviceAuth),
      );
      if (error == null) return edited;
      messenger.showSnackBar(SnackBar(content: Text(error)));
      return edited.copyWith(encrypted: false);
    }
    final unlock = await _unlock(
      context,
      machine,
      'Unlock to decrypt "${machine.name}"',
      needKey: true,
    );
    if (unlock == null || !context.mounted) {
      return edited.copyWith(encrypted: true);
    }
    final error = await _withProgress(
      context,
      'Decrypting the home folder ...',
      () => controller.decryptHome(machine, password: unlock.password),
    );
    if (error == null) return edited;
    messenger.showSnackBar(SnackBar(content: Text(error)));
    return edited.copyWith(encrypted: true);
  }

  /// Asks to unlock a protected machine: fingerprint, face or screen lock,
  /// or the password of an encrypted home. Null if the user did not. With
  /// [needKey], an encrypted home must be opened now (not just recently).
  Future<_Unlock?> _unlock(
    BuildContext context,
    Machine m,
    String title, {
    bool needKey = false,
  }) async {
    if (!m.protected) return const _Unlock();
    if (!needKey && controller.unlockedRecently(m)) return const _Unlock();
    final secure = await controller.deviceSecure();
    if (!m.encrypted || !needKey) {
      // Opening, changing or deleting needs the user, not the key: the
      // screen lock is enough, the password the way out for encrypted homes.
      if (secure) {
        if (await controller.authenticate(
          title,
          subtitle: m.encrypted ? 'Cancel to use the password.' : null,
        )) {
          controller.markUnlocked(m);
          return const _Unlock();
        }
        if (!m.encrypted) return null;
      } else if (!m.encrypted) {
        // Without a screen lock there is nothing left to check against.
        return const _Unlock();
      }
    } else if (secure && await controller.hasDeviceKey(m)) {
      if (await controller.authenticate(
        title,
        subtitle: 'Cancel to use the password.',
      )) {
        if (await controller.checkHomeKey(m) == null) {
          controller.markUnlocked(m);
          return const _Unlock();
        }
        // The Keystore copy no longer works (screen lock changed).
      }
    }
    String? error;
    while (true) {
      if (!context.mounted) return null;
      final password = await showDialog<String>(
        context: context,
        builder: (_) => _PasswordDialog(title: title, error: error),
      );
      if (password == null) return null;
      final code = await controller.checkHomeKey(m, password: password);
      if (code == null) {
        controller.markUnlocked(m);
        return _Unlock(password: password);
      }
      error = code == 'WRONG_PASSWORD'
          ? 'Wrong password.'
          : 'Could not unlock ($code).';
    }
  }

  Future<T> _withProgress<T>(
    BuildContext context,
    String text,
    Future<T> Function() work,
  ) async {
    final navigator = Navigator.of(context, rootNavigator: true);
    unawaited(
      showDialog<void>(
        context: context,
        barrierDismissible: false,
        builder: (_) => PopScope(
          canPop: false,
          child: AlertDialog(
            content: Row(
              children: [
                const CircularProgressIndicator(),
                const SizedBox(width: 24),
                Expanded(child: Text(text)),
              ],
            ),
          ),
        ),
      ),
    );
    try {
      return await work();
    } finally {
      navigator.pop();
    }
  }

  Future<void> _delete(BuildContext context, Machine m) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text('Delete "${m.name}"?'),
        content: const Text(
          'The machine and all data in it will be removed permanently.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('Delete'),
          ),
        ],
      ),
    );
    if (ok != true || !context.mounted) return;
    if (await _unlock(context, m, 'Unlock to delete "${m.name}"') == null ||
        !context.mounted) {
      return;
    }
    final messenger = ScaffoldMessenger.of(context);
    // Deleting a large machine takes a while; the dialog keeps its buttons
    // (start, delete again) out of reach meanwhile.
    final error = await _withProgress(
      context,
      'Deleting "${m.name}" ...',
      () => controller.delete(m),
    );
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  Future<void> _export(BuildContext context, Machine m) async {
    if (await _unlock(context, m, 'Unlock to export "${m.name}"') == null ||
        !context.mounted) {
      return;
    }
    final messenger = ScaffoldMessenger.of(context);
    final error = await controller.exportMachine(m);
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  Future<void> _import(BuildContext context) async {
    final messenger = ScaffoldMessenger.of(context);
    final error = await controller.importMachine();
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  /// Sets a new password for an encrypted home, and fingerprint / screen
  /// lock unlocking anew.
  Future<void> _changePassword(BuildContext context, Machine m) async {
    final unlock = await _unlock(
      context,
      m,
      'Unlock to change the password',
      needKey: true,
    );
    if (unlock == null || !context.mounted) return;
    final password = await showDialog<String>(
      context: context,
      builder: (_) => const _NewPasswordDialog(change: true),
    );
    if (password == null || !context.mounted) return;
    final deviceAuth =
        await controller.deviceSecure() &&
        await controller.authenticate(
          'Unlock with fingerprint or screen lock too',
          subtitle: 'Cancel to use only the password.',
        );
    if (!context.mounted) return;
    final messenger = ScaffoldMessenger.of(context);
    final error = await _withProgress(
      context,
      'Changing the password ...',
      () => controller.changeHomePassword(
        m,
        password: unlock.password,
        newPassword: password,
        deviceAuth: deviceAuth,
      ),
    );
    messenger.showSnackBar(
      SnackBar(content: Text(error ?? 'The password has been changed.')),
    );
  }

  Future<void> _install(BuildContext context, Machine m) async {
    final messenger = ScaffoldMessenger.of(context);
    await _checkBatteryOptimization(context);
    final error = await controller.install(m);
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  Future<void> _open(BuildContext context, Machine m) async {
    if (await _unlock(context, m, 'Unlock "${m.name}"') == null ||
        !context.mounted) {
      return;
    }
    final messenger = ScaffoldMessenger.of(context);
    final error = await controller.openDesktop(m);
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  Future<void> _toggle(BuildContext context, Machine m) async {
    final messenger = ScaffoldMessenger.of(context);
    final wasRunning = controller.statusOf(m) == MachineStatus.running;
    if (!wasRunning && m.backend == MachineBackend.container) {
      if (!await _checkChildProcessLimit(context) || !context.mounted) return;
      if (!await _checkStorageAccess(context, m) || !context.mounted) return;
    }
    String? password;
    if (!wasRunning) {
      final unlock = await _unlock(
        context,
        m,
        'Unlock to start "${m.name}"',
        needKey: true,
      );
      if (unlock == null || !context.mounted) return;
      password = unlock.password;
    }
    final error = wasRunning
        ? await controller.stop(m)
        : await controller.start(m, password: password);
    if (error != null) {
      messenger.showSnackBar(SnackBar(content: Text(error)));
    } else if (!wasRunning && context.mounted) {
      _open(context, m);
    }
  }

  /// Asks for "All files access" when the machine shares the phone storage.
  /// Returns whether to start now.
  Future<bool> _checkStorageAccess(BuildContext context, Machine m) async {
    if (!m.shareStorage || await controller.storageAccess()) return true;
    if (!context.mounted) return false;
    final choice = await showDialog<String>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: const Icon(Icons.folder_shared_outlined),
        title: const Text('Share phone storage?'),
        content: Text(
          '"${m.name}" shows the phone\'s files at /mnt/android. For that, '
          'Virtola needs "All files access".\n\n'
          'Allow it on the next screen, then start the machine again. '
          'You can turn sharing off in the machine settings.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, 'start'),
            child: const Text('Start without'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, 'allow'),
            child: const Text('Allow access'),
          ),
        ],
      ),
    );
    if (choice == 'allow') {
      await controller.requestStorageAccess();
      return false;
    }
    return choice == 'start';
  }

  /// Before a setup: asks to be left out of battery optimization, so the
  /// setup goes on with the screen off. Never stops the setup.
  Future<void> _checkBatteryOptimization(BuildContext context) async {
    if (!await controller.batteryOptimized() || !context.mounted) return;
    final allow = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: const Icon(Icons.battery_charging_full),
        title: const Text('Keep running with the screen off?'),
        content: const Text(
          'Setting up a machine takes a while. Android may pause Virtola to '
          'save battery when the screen is off, which can break the setup '
          'and stop running machines.\n\n'
          'Allow Virtola to run in the background without restrictions? You '
          'can change this later in the app settings under "Battery".',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('Not now'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('Allow'),
          ),
        ],
      ),
    );
    if (allow == true) await controller.requestBatteryExemption();
  }

  /// Warns when Android would kill the desktop for using too many processes.
  /// Returns whether to start anyway.
  Future<bool> _checkChildProcessLimit(BuildContext context) async {
    if (!await controller.childProcessesLimited() || !context.mounted) {
      return true;
    }
    final choice = await showDialog<String>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: const Icon(Icons.warning_amber),
        title: const Text('Android will stop the desktop'),
        content: const Text(
          'Android stops apps that run more than 32 background processes. '
          'A Linux desktop needs more, so it would be closed after about a '
          'minute.\n\n'
          'To fix this, turn on "Disable child process restrictions" in the '
          'developer options (section "Apps").\n\n'
          'If the developer options are hidden: Settings > About phone > '
          'Software information, tap "Build number" 7 times.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, 'start'),
            child: const Text('Start anyway'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, 'settings'),
            child: const Text('Open developer options'),
          ),
        ],
      ),
    );
    if (choice == 'settings') {
      final opened = await controller.openDeveloperOptions();
      if (!opened && context.mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('The developer options are not enabled yet.'),
          ),
        );
      }
      return false;
    }
    return choice == 'start';
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Virtola'),
        actions: [
          IconButton(
            tooltip: 'Import machine',
            onPressed: () => _import(context),
            icon: const Icon(Icons.unarchive_outlined),
          ),
          const SizedBox(width: 8),
        ],
      ),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: () => _edit(context),
        icon: const Icon(Icons.add),
        label: const Text('New machine'),
      ),
      // Android 15 draws edge to edge: keep the cards clear of the
      // navigation bar (at the side in landscape) and the display cutout.
      body: _Notices(
        notices: controller.notices,
        child: SafeArea(
          top: false,
          child: ListenableBuilder(
            listenable: controller,
            builder: (context, _) {
              if (!controller.loaded) {
                return const Center(child: CircularProgressIndicator());
              }
              final machines = controller.machines;
              if (machines.isEmpty) {
                return const Center(
                  child: Text(
                    'No machines yet.\n'
                    'Tap "New machine" to get started.',
                    textAlign: TextAlign.center,
                  ),
                );
              }
              return ListView(
                padding: const EdgeInsets.fromLTRB(16, 16, 16, 96),
                children: [
                  for (final m in machines)
                    _MachineCard(
                      machine: m,
                      status: controller.statusOf(m),
                      installed: controller.isInstalled(m),
                      outdated: controller.isOutdated(m),
                      error: controller.errorOf(m),
                      stats: controller.statsOf(m),
                      diskMb: controller.diskMbOf(m),
                      preview: controller.previewOf(m),
                      install: controller.installProgressOf(m),
                      loadSetupLog: () => controller.setupLog(m),
                      onInstall: () => _install(context, m),
                      onToggle: () => _toggle(context, m),
                      onOpen: controller.sessionOf(m) == null
                          ? null
                          : () => _open(context, m),
                      onEdit: () => _edit(context, m),
                      onDelete: () => _delete(context, m),
                      exportProgress: controller.exportProgressOf(m),
                      exporting: controller.isExporting(m),
                      onExport: () => _export(context, m),
                    ),
                ],
              );
            },
          ),
        ),
      ),
    );
  }
}

class _MachineCard extends StatelessWidget {
  const _MachineCard({
    required this.machine,
    required this.status,
    required this.installed,
    this.outdated = false,
    required this.error,
    required this.install,
    required this.loadSetupLog,
    this.stats,
    this.diskMb,
    this.preview,
    required this.onInstall,
    required this.onToggle,
    required this.onOpen,
    required this.onEdit,
    required this.onDelete,
    required this.onExport,
    this.exporting = false,
    this.exportProgress,
  });

  final Machine machine;
  final MachineStatus status;
  final bool installed;

  /// Set up by an older version of Virtola; setting it up again updates it.
  final bool outdated;
  final String? error;
  final InstallProgress? install;
  final Future<String?> Function() loadSetupLog;
  final MachineStats? stats;
  final int? diskMb;
  final Uint8List? preview;
  final VoidCallback onInstall;
  final VoidCallback onToggle;
  final VoidCallback? onOpen;
  final VoidCallback onEdit;
  final VoidCallback onDelete;
  final VoidCallback onExport;
  final bool exporting;
  final double? exportProgress;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final installing = install?.phase.active ?? false;
    final installFailed = install?.phase == InstallPhase.error;
    final busy =
        installing ||
        exporting ||
        status == MachineStatus.starting ||
        status == MachineStatus.stopping;
    final running = status == MachineStatus.running;
    final (statusText, statusColor) = switch (status) {
      _ when installing => (_installText(install!), theme.colorScheme.tertiary),
      _ when exporting => (
        'Exporting${exportProgress == null ? ' ...' : ' ${(exportProgress! * 100).toStringAsFixed(0)} %'}',
        theme.colorScheme.tertiary,
      ),
      _ when installFailed => (
        'Setup failed: ${install!.message ?? 'unknown error'}',
        theme.colorScheme.error,
      ),
      _ when !installed && outdated => (
        'Update needed',
        theme.colorScheme.tertiary,
      ),
      _ when !installed => ('Not set up', theme.colorScheme.outline),
      MachineStatus.stopped => ('Stopped', theme.colorScheme.outline),
      MachineStatus.starting => ('Starting ...', theme.colorScheme.tertiary),
      MachineStatus.running => ('Running', Colors.green),
      MachineStatus.stopping => ('Stopping ...', theme.colorScheme.tertiary),
      MachineStatus.error => (error ?? 'Error', theme.colorScheme.error),
    };

    final info = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Flexible(
              child: Text(machine.name, style: theme.textTheme.titleLarge),
            ),
            if (machine.protected) ...[
              const SizedBox(width: 8),
              Tooltip(
                message: machine.encrypted
                    ? 'Locked, home folder encrypted'
                    : 'Locked',
                child: Icon(
                  machine.encrypted ? Icons.enhanced_encryption : Icons.lock,
                  size: 20,
                ),
              ),
            ],
          ],
        ),
        const SizedBox(height: 4),
        Text(
          '${machine.backend.label} · ${machine.cpuCores} cores · '
          '${(machine.ramMb / 1024).toStringAsFixed(1)} GB RAM · '
          '${machine.diskGb} GB',
          style: theme.textTheme.bodyMedium,
        ),
        const SizedBox(height: 4),
        Row(
          children: [
            Icon(Icons.circle, size: 10, color: statusColor),
            const SizedBox(width: 6),
            Flexible(child: Text(statusText, style: theme.textTheme.bodySmall)),
          ],
        ),
        if (installing) ...[
          const SizedBox(height: 8),
          LinearProgressIndicator(value: install!.fraction),
        ],
        if (exporting) ...[
          const SizedBox(height: 8),
          LinearProgressIndicator(value: exportProgress),
        ],
        if (installed && !installing) ..._usage(theme, running),
      ],
    );
    final actions = Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        IconButton(
          tooltip: 'Edit',
          onPressed: running || busy ? null : onEdit,
          icon: const Icon(Icons.tune),
        ),
        IconButton(
          tooltip: 'Export to a file',
          onPressed: !installed || running || busy ? null : onExport,
          icon: const Icon(Icons.archive_outlined),
        ),
        IconButton(
          tooltip: 'Delete',
          onPressed: running || busy ? null : onDelete,
          icon: const Icon(Icons.delete_outline),
        ),
        const SizedBox(width: 8),
        if (running && onOpen != null) ...[
          FilledButton.tonalIcon(
            onPressed: onOpen,
            icon: const Icon(Icons.desktop_windows_outlined),
            label: const Text('Open'),
          ),
          const SizedBox(width: 8),
        ],
        if (installed)
          FilledButton.icon(
            onPressed: busy ? null : onToggle,
            icon: Icon(running ? Icons.stop : Icons.play_arrow),
            label: Text(running ? 'Stop' : 'Start'),
          )
        else
          FilledButton.icon(
            onPressed: busy ? null : onInstall,
            icon: Icon(outdated ? Icons.system_update_alt : Icons.download),
            label: Text(outdated ? 'Update' : 'Set up'),
          ),
      ],
    );
    final icon = preview == null
        ? Icon(
            machine.backend == MachineBackend.vm
                ? Icons.memory
                : Icons.inventory_2_outlined,
            size: 40,
          )
        : _Preview(
            jpeg: preview!,
            live: running,
            onTap: running ? onOpen : null,
          );

    final layout = LayoutBuilder(
      builder: (context, c) => c.maxWidth < 560
          ? Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Row(
                  children: [
                    icon,
                    const SizedBox(width: 16),
                    Expanded(child: info),
                  ],
                ),
                const SizedBox(height: 8),
                // Running machines have one button more; on the
                // narrowest phones the row shrinks a little instead of
                // overflowing.
                Align(
                  alignment: Alignment.centerRight,
                  child: FittedBox(fit: BoxFit.scaleDown, child: actions),
                ),
              ],
            )
          : Row(
              children: [
                icon,
                const SizedBox(width: 16),
                Expanded(child: info),
                actions,
              ],
            ),
    );

    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      child: Padding(
        padding: const EdgeInsets.all(16),
        // Narrow (phone portrait): actions below the text; wide (DeX): beside it.
        child: installing || installFailed
            ? Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  layout,
                  _SetupLog(load: loadSetupLog, live: installing),
                ],
              )
            : layout,
      ),
    );
  }
}

/// The setup's output, folded away until asked for. While the setup runs
/// it is read again every second and follows the end, unless the user has
/// scrolled up to read.
class _SetupLog extends StatefulWidget {
  const _SetupLog({required this.load, required this.live});

  final Future<String?> Function() load;
  final bool live;

  @override
  State<_SetupLog> createState() => _SetupLogState();
}

class _SetupLogState extends State<_SetupLog> {
  static const _maxLines = 400;

  final _scroll = ScrollController();
  bool _open = false;
  String _text = '';
  Timer? _timer;

  @override
  void didUpdateWidget(_SetupLog old) {
    super.didUpdateWidget(old);
    if (old.live != widget.live) _follow();
  }

  @override
  void dispose() {
    _timer?.cancel();
    _scroll.dispose();
    super.dispose();
  }

  void _toggle() {
    setState(() => _open = !_open);
    _follow();
  }

  /// Reads the log now and, while open and the setup runs, every second.
  void _follow() {
    _timer?.cancel();
    _timer = null;
    if (!_open) return;
    _refresh();
    if (widget.live) {
      _timer = Timer.periodic(const Duration(seconds: 1), (_) => _refresh());
    }
  }

  Future<void> _refresh() async {
    final text = await widget.load();
    if (!mounted || text == null || text == _text) return;
    final atEnd =
        !_scroll.hasClients ||
        _scroll.position.pixels >= _scroll.position.maxScrollExtent - 24;
    final lines = text.trimRight().split('\n');
    setState(() {
      _text = lines.length > _maxLines
          ? lines.sublist(lines.length - _maxLines).join('\n')
          : lines.join('\n');
    });
    if (atEnd) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (_scroll.hasClients) {
          _scroll.jumpTo(_scroll.position.maxScrollExtent);
        }
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Align(
          alignment: Alignment.centerLeft,
          child: TextButton.icon(
            onPressed: _toggle,
            icon: Icon(_open ? Icons.expand_less : Icons.expand_more),
            label: Text(_open ? 'Hide setup log' : 'Show setup log'),
          ),
        ),
        if (_open)
          Container(
            height: 260,
            padding: const EdgeInsets.all(8),
            decoration: BoxDecoration(
              color: theme.colorScheme.surfaceContainerHighest,
              borderRadius: BorderRadius.circular(8),
            ),
            child: SingleChildScrollView(
              controller: _scroll,
              child: SelectableText(
                _text.isEmpty ? 'No output yet.' : _text,
                style: theme.textTheme.bodySmall?.copyWith(
                  fontFamily: 'monospace',
                  fontSize: 11,
                  height: 1.3,
                ),
              ),
            ),
          ),
      ],
    );
  }
}

/// Picture of a machine's desktop; dimmed when it is not running.
class _Preview extends StatelessWidget {
  const _Preview({required this.jpeg, required this.live, this.onTap});

  final Uint8List jpeg;
  final bool live;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    final width = MediaQuery.sizeOf(context).width < 600 ? 120.0 : 160.0;
    final image = Image.memory(
      jpeg,
      width: width,
      fit: BoxFit.contain,
      // Keep showing the old picture while the new one decodes.
      gaplessPlayback: true,
      filterQuality: FilterQuality.medium,
      semanticLabel: live ? 'Desktop' : 'Desktop when last running',
    );
    final picture = ClipRRect(
      borderRadius: BorderRadius.circular(8),
      child: live ? image : Opacity(opacity: 0.45, child: image),
    );
    if (onTap == null) return picture;
    return Tooltip(
      message: 'Open desktop',
      child: GestureDetector(onTap: onTap, child: picture),
    );
  }
}

extension on _MachineCard {
  /// Usage against the configured limits. Container limits are not
  /// enforced, so going over is shown, not prevented.
  List<Widget> _usage(ThemeData theme, bool running) {
    final s = running ? stats : null;
    final meters = [
      if (s != null)
        _UsageMeter(
          label: 'Memory',
          value: '${_gb(s.memoryMb)} / ${_gb(machine.ramMb)} GB',
          fraction: s.memoryMb / machine.ramMb,
        ),
      if (s != null)
        _UsageMeter(
          label: 'CPU',
          value: s.cpuPercent == null
              ? '...'
              : '${s.cpuPercent!.toStringAsFixed(0)} %',
          fraction: (s.cpuPercent ?? 0) / 100,
          tooltip: 'Share of all ${machine.cpuCores} cores of the device',
        ),
      if (diskMb != null)
        _UsageMeter(
          label: 'Disk',
          value: '${_gb(diskMb!)} / ${machine.diskGb} GB',
          fraction: diskMb! / (machine.diskGb * 1024),
        ),
      if (s != null)
        _UsageMeter(
          label: 'Processes',
          value: '${s.processes}',
          tooltip:
              'Android may stop apps with more than 32 processes '
              'unless child process restrictions are disabled.',
        ),
    ];
    if (meters.isEmpty) return const [];
    return [
      const SizedBox(height: 8),
      Wrap(spacing: 16, runSpacing: 8, children: meters),
    ];
  }
}

String _gb(int mb) => (mb / 1024).toStringAsFixed(1);

/// One usage value with an optional bar; red when over the limit.
class _UsageMeter extends StatelessWidget {
  const _UsageMeter({
    required this.label,
    required this.value,
    this.fraction,
    this.tooltip,
  });

  final String label;
  final String value;
  final double? fraction;
  final String? tooltip;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final over = (fraction ?? 0) > 1;
    final color = over ? theme.colorScheme.error : null;
    final meter = SizedBox(
      width: 140,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            '$label  $value${over ? ' - over limit' : ''}',
            style: theme.textTheme.bodySmall?.copyWith(color: color),
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
          ),
          if (fraction != null) ...[
            const SizedBox(height: 4),
            LinearProgressIndicator(
              value: fraction!.clamp(0, 1).toDouble(),
              color: color,
              minHeight: 4,
              borderRadius: BorderRadius.circular(2),
            ),
          ],
        ],
      ),
    );
    return tooltip == null ? meter : Tooltip(message: tooltip!, child: meter);
  }
}

String _installText(InstallProgress p) {
  final percent = p.fraction == null
      ? ''
      : ' ${(p.fraction! * 100).clamp(0, 100).toStringAsFixed(0)} %';
  return switch (p.phase) {
    InstallPhase.queued => 'Preparing setup ...',
    InstallPhase.downloading => 'Downloading Debian$percent',
    InstallPhase.verifying => 'Verifying download ...',
    InstallPhase.extracting => 'Extracting$percent',
    InstallPhase.configuring => 'Configuring ...',
    InstallPhase.provisioning =>
      'Installing desktop: ${p.message ?? '...'}$percent',
    InstallPhase.done => 'Done',
    InstallPhase.error => 'Setup failed',
  };
}

/// How a protected machine was unlocked: [password] for an encrypted home
/// opened with it, else null (fingerprint, face, screen lock or not needed).
class _Unlock {
  const _Unlock({this.password});

  final String? password;
}

/// Asks for the password of an encrypted home.
class _PasswordDialog extends StatefulWidget {
  const _PasswordDialog({required this.title, this.error});

  final String title;
  final String? error;

  @override
  State<_PasswordDialog> createState() => _PasswordDialogState();
}

class _PasswordDialogState extends State<_PasswordDialog> {
  final _password = TextEditingController();

  @override
  void dispose() {
    _password.dispose();
    super.dispose();
  }

  void _submit() => Navigator.pop(context, _password.text);

  @override
  Widget build(BuildContext context) => AlertDialog(
    // Room for the keyboard in landscape.
    scrollable: true,
    icon: const Icon(Icons.enhanced_encryption),
    title: Text(widget.title),
    content: TextField(
      controller: _password,
      autofocus: true,
      obscureText: true,
      enableSuggestions: false,
      autocorrect: false,
      decoration: InputDecoration(
        labelText: 'Password of the home folder',
        errorText: widget.error,
      ),
      onSubmitted: (_) => _submit(),
    ),
    actions: [
      TextButton(
        onPressed: () => Navigator.pop(context),
        child: const Text('Cancel'),
      ),
      FilledButton(onPressed: _submit, child: const Text('Unlock')),
    ],
  );
}

/// Asks for a new password for an encrypted home, twice.
class _NewPasswordDialog extends StatefulWidget {
  const _NewPasswordDialog({this.change = false});

  /// Changing the password of an encrypted home, not encrypting one.
  final bool change;

  @override
  State<_NewPasswordDialog> createState() => _NewPasswordDialogState();
}

class _NewPasswordDialogState extends State<_NewPasswordDialog> {
  static const _minLength = 6;
  final _form = GlobalKey<FormState>();
  final _password = TextEditingController();
  final _repeat = TextEditingController();

  @override
  void dispose() {
    _password.dispose();
    _repeat.dispose();
    super.dispose();
  }

  void _submit() {
    if (_form.currentState!.validate()) Navigator.pop(context, _password.text);
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
    // Room for the keyboard in landscape.
    scrollable: true,
    icon: const Icon(Icons.enhanced_encryption),
    title: Text(widget.change ? 'Change password' : 'Encrypt home folder'),
    content: Form(
      key: _form,
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(
            'Choose ${widget.change ? 'the new' : 'a'} password for the home '
            'folder. Keep it safe: if it is '
            'lost and fingerprint or screen lock unlocking stops working '
            '(for example after changing the screen lock), the files in the '
            'home folder cannot be recovered.',
          ),
          const SizedBox(height: 16),
          TextFormField(
            controller: _password,
            autofocus: true,
            obscureText: true,
            enableSuggestions: false,
            autocorrect: false,
            textInputAction: TextInputAction.next,
            decoration: const InputDecoration(labelText: 'Password'),
            validator: (v) => (v ?? '').length < _minLength
                ? 'At least $_minLength characters.'
                : null,
          ),
          TextFormField(
            controller: _repeat,
            obscureText: true,
            enableSuggestions: false,
            autocorrect: false,
            decoration: const InputDecoration(labelText: 'Repeat password'),
            validator: (v) =>
                v != _password.text ? 'The passwords differ.' : null,
            onFieldSubmitted: (_) => _submit(),
          ),
        ],
      ),
    ),
    actions: [
      TextButton(
        onPressed: () => Navigator.pop(context),
        child: const Text('Cancel'),
      ),
      FilledButton(
        onPressed: _submit,
        child: Text(widget.change ? 'Change' : 'Encrypt'),
      ),
    ],
  );
}

/// Shows the controller's notices (e.g. a finished export) as snack bars.
class _Notices extends StatefulWidget {
  const _Notices({required this.notices, required this.child});

  final Stream<String> notices;
  final Widget child;

  @override
  State<_Notices> createState() => _NoticesState();
}

class _NoticesState extends State<_Notices> {
  StreamSubscription<String>? _subscription;

  @override
  void initState() {
    super.initState();
    _subscription = widget.notices.listen((text) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));
    });
  }

  @override
  void dispose() {
    _subscription?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => widget.child;
}
