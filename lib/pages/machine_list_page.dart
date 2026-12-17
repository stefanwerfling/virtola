import 'package:flutter/material.dart';

import '../models/machine.dart';
import '../services/host_platform.dart';
import '../services/machine_controller.dart';
import 'machine_edit_page.dart';

class MachineListPage extends StatelessWidget {
  const MachineListPage({super.key, required this.controller});

  final MachineController controller;

  Future<void> _edit(BuildContext context, [Machine? machine]) async {
    final result = await Navigator.of(context).push<Machine>(
      MaterialPageRoute(
        builder: (_) =>
            MachineEditPage(host: controller.hostInfo, machine: machine),
      ),
    );
    if (result != null) await controller.save(result);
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
    final messenger = ScaffoldMessenger.of(context);
    final error = await controller.delete(m);
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  Future<void> _install(BuildContext context, Machine m) async {
    final messenger = ScaffoldMessenger.of(context);
    final error = await controller.install(m);
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  Future<void> _open(BuildContext context, Machine m) async {
    final messenger = ScaffoldMessenger.of(context);
    final error = await controller.openDesktop(m);
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  Future<void> _toggle(BuildContext context, Machine m) async {
    final messenger = ScaffoldMessenger.of(context);
    final wasRunning = controller.statusOf(m) == MachineStatus.running;
    if (!wasRunning && m.backend == MachineBackend.container) {
      if (!await _checkChildProcessLimit(context) || !context.mounted) return;
    }
    final error = wasRunning
        ? await controller.stop(m)
        : await controller.start(m);
    if (error != null) {
      messenger.showSnackBar(SnackBar(content: Text(error)));
    } else if (!wasRunning && context.mounted) {
      _open(context, m);
    }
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
      appBar: AppBar(title: const Text('Virtola')),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: () => _edit(context),
        icon: const Icon(Icons.add),
        label: const Text('New machine'),
      ),
      // Android 15 draws edge to edge: keep the cards clear of the
      // navigation bar (at the side in landscape) and the display cutout.
      body: SafeArea(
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
                    error: controller.errorOf(m),
                    install: controller.installProgressOf(m),
                    onInstall: () => _install(context, m),
                    onToggle: () => _toggle(context, m),
                    onOpen: controller.sessionOf(m) == null
                        ? null
                        : () => _open(context, m),
                    onEdit: () => _edit(context, m),
                    onDelete: () => _delete(context, m),
                  ),
              ],
            );
          },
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
    required this.error,
    required this.install,
    required this.onInstall,
    required this.onToggle,
    required this.onOpen,
    required this.onEdit,
    required this.onDelete,
  });

  final Machine machine;
  final MachineStatus status;
  final bool installed;
  final String? error;
  final InstallProgress? install;
  final VoidCallback onInstall;
  final VoidCallback onToggle;
  final VoidCallback? onOpen;
  final VoidCallback onEdit;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final installing = install?.phase.active ?? false;
    final installFailed = install?.phase == InstallPhase.error;
    final busy =
        installing ||
        status == MachineStatus.starting ||
        status == MachineStatus.stopping;
    final running = status == MachineStatus.running;
    final (statusText, statusColor) = switch (status) {
      _ when installing => (_installText(install!), theme.colorScheme.tertiary),
      _ when installFailed => (
        'Setup failed: ${install!.message ?? 'unknown error'}',
        theme.colorScheme.error,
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
        Text(machine.name, style: theme.textTheme.titleLarge),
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
            icon: const Icon(Icons.download),
            label: const Text('Set up'),
          ),
      ],
    );
    final icon = Icon(
      machine.backend == MachineBackend.vm
          ? Icons.memory
          : Icons.inventory_2_outlined,
      size: 40,
    );

    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      child: Padding(
        padding: const EdgeInsets.all(16),
        // Narrow (phone portrait): actions below the text; wide (DeX): beside it.
        child: LayoutBuilder(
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
                    Align(alignment: Alignment.centerRight, child: actions),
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
        ),
      ),
    );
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
