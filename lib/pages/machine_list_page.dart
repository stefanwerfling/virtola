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
      if (!await _checkStorageAccess(context, m) || !context.mounted) return;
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
                    stats: controller.statsOf(m),
                    diskMb: controller.diskMbOf(m),
                    preview: controller.previewOf(m),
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
    this.stats,
    this.diskMb,
    this.preview,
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
  final MachineStats? stats;
  final int? diskMb;
  final Uint8List? preview;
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
