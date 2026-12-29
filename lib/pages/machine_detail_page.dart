import 'package:flutter/material.dart';

import '../models/machine.dart';
import '../services/machine_controller.dart';
import '../widgets/machine_widgets.dart';
import 'machine_actions.dart';

/// One machine: its desktop, what it is doing, what it uses, how it is set
/// up, and what can be done with it.
class MachineDetailPage extends StatelessWidget {
  const MachineDetailPage({
    super.key,
    required this.controller,
    required this.machineId,
  });

  final MachineController controller;
  final String machineId;

  @override
  Widget build(BuildContext context) {
    final actions = MachineActions(controller);
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        final m = controller.machines
            .where((m) => m.id == machineId)
            .firstOrNull;
        // Deleted meanwhile; the page is about to close.
        if (m == null) return Scaffold(appBar: AppBar());
        final v = MachineView(controller, m);
        final theme = Theme.of(context);
        final meters = v.installed && !v.installing
            ? usageMeters(v)
            : const <Widget>[];

        final status = Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            StatusPill(v),
            if (v.installing || v.exporting) ...[
              const SizedBox(height: 12),
              LinearProgressIndicator(
                value: v.installing ? v.install!.fraction : v.exportProgress,
              ),
            ],
            const SizedBox(height: 16),
            MachinePrimaryActions(
              v,
              onInstall: () => actions.install(context, m),
              onToggle: () => actions.toggle(context, m),
              onOpen: () => actions.open(context, m),
            ),
          ],
        );
        final preview = MachinePreview(
          v,
          borderRadius: BorderRadius.circular(28),
          onTap: v.canOpen ? () => actions.open(context, m) : null,
        );

        final barActions = [
          IconButton(
            tooltip: 'Settings',
            onPressed: v.canEdit ? () => actions.edit(context, m) : null,
            icon: const Icon(Icons.tune_rounded),
          ),
          const SizedBox(width: 8),
        ];
        final tall = MediaQuery.sizeOf(context).height >= 560;
        return Scaffold(
          body: SafeArea(
            top: false,
            bottom: false,
            child: CustomScrollView(
              slivers: [
                if (tall)
                  SliverAppBar.medium(title: Text(m.name), actions: barActions)
                else
                  SliverAppBar(
                    pinned: true,
                    title: Text(m.name),
                    actions: barActions,
                  ),
                SliverSafeArea(
                  top: false,
                  sliver: SliverPadding(
                    padding: const EdgeInsets.fromLTRB(16, 8, 16, 32),
                    sliver: SliverToBoxAdapter(
                      child: Center(
                        child: ConstrainedBox(
                          constraints: const BoxConstraints(maxWidth: 880),
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.stretch,
                            children: [
                              LayoutBuilder(
                                builder: (context, c) => c.maxWidth < 640
                                    ? Column(
                                        crossAxisAlignment:
                                            CrossAxisAlignment.stretch,
                                        children: [
                                          preview,
                                          const SizedBox(height: 16),
                                          status,
                                        ],
                                      )
                                    : Row(
                                        crossAxisAlignment:
                                            CrossAxisAlignment.start,
                                        children: [
                                          Expanded(flex: 3, child: preview),
                                          const SizedBox(width: 24),
                                          Expanded(flex: 2, child: status),
                                        ],
                                      ),
                              ),
                              if (meters.isNotEmpty)
                                _Section(
                                  title: 'Usage',
                                  child: Padding(
                                    padding: const EdgeInsets.all(20),
                                    child: LayoutBuilder(
                                      builder: (context, c) {
                                        // Two columns, four on wide screens.
                                        final columns = c.maxWidth < 600
                                            ? 2
                                            : 4;
                                        final width =
                                            (c.maxWidth - 24 * (columns - 1)) /
                                            columns;
                                        return Wrap(
                                          spacing: 24,
                                          runSpacing: 20,
                                          children: [
                                            for (final meter in usageMeters(
                                              v,
                                              width: width,
                                            ))
                                              meter,
                                          ],
                                        );
                                      },
                                    ),
                                  ),
                                ),
                              if (v.installing ||
                                  v.installFailed ||
                                  v.installed)
                                _Section(
                                  title: 'Setup',
                                  child: Padding(
                                    padding: const EdgeInsets.all(12),
                                    child: SetupLog(
                                      load: () => controller.setupLog(m),
                                      live: v.installing,
                                      initiallyOpen: v.installFailed,
                                    ),
                                  ),
                                ),
                              _Section(
                                title: 'Configuration',
                                child: _Configuration(
                                  m,
                                  template: controller.templateOf(m)?.name,
                                ),
                              ),
                              _Section(
                                title: 'Manage',
                                child: Column(
                                  children: [
                                    ListTile(
                                      leading: const Icon(Icons.tune_rounded),
                                      title: const Text('Settings'),
                                      subtitle: Text(
                                        v.canEdit
                                            ? 'Resources, display, language, security'
                                            : 'Stop the machine to change them',
                                      ),
                                      enabled: v.canEdit,
                                      onTap: () => actions.edit(context, m),
                                    ),
                                    ListTile(
                                      leading: const Icon(
                                        Icons.archive_outlined,
                                      ),
                                      title: const Text('Export to a file'),
                                      subtitle: const Text(
                                        'A copy to keep or to move to another phone',
                                      ),
                                      enabled: v.canExport,
                                      onTap: () => actions.export(context, m),
                                    ),
                                    ListTile(
                                      leading: Icon(
                                        Icons.delete_outline_rounded,
                                        color: v.canEdit
                                            ? theme.colorScheme.error
                                            : null,
                                      ),
                                      title: Text(
                                        'Delete',
                                        style: v.canEdit
                                            ? TextStyle(
                                                color: theme.colorScheme.error,
                                              )
                                            : null,
                                      ),
                                      subtitle: const Text(
                                        'Removes the machine and all its files',
                                      ),
                                      enabled: v.canEdit,
                                      onTap: () async {
                                        if (await actions.delete(context, m) &&
                                            context.mounted) {
                                          Navigator.of(context).pop();
                                        }
                                      },
                                    ),
                                  ],
                                ),
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }
}

/// A titled group of the page, in a card.
class _Section extends StatelessWidget {
  const _Section({required this.title, required this.child});

  final String title;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.only(top: 28),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: const EdgeInsets.only(left: 16, bottom: 8),
            child: Text(
              title,
              style: theme.textTheme.titleSmall?.copyWith(
                color: theme.colorScheme.primary,
              ),
            ),
          ),
          Card(child: child),
        ],
      ),
    );
  }
}

/// How the machine is set up, at a glance.
class _Configuration extends StatelessWidget {
  const _Configuration(this.m, {this.template});

  final Machine m;

  /// The template's name; null if it is not on this phone.
  final String? template;

  @override
  Widget build(BuildContext context) {
    final container = m.backend == MachineBackend.container;
    final language = m.language == null
        ? 'Phone language'
        : machineLanguages
                  .where((l) => l.$1 == m.language)
                  .map((l) => l.$2)
                  .firstOrNull ??
              m.language!;
    final items = <(IconData, String, String)>[
      (
        Icons.layers_outlined,
        'Template',
        template ?? '${m.template} (not on this phone)',
      ),
      (Icons.inventory_2_outlined, 'Type', m.backend.label),
      (Icons.developer_board_outlined, 'Processor', '${m.cpuCores} cores'),
      (
        Icons.memory_rounded,
        'Memory',
        '${gb(m.ramMb)} GB${container ? ' (watched, not enforced)' : ''}',
      ),
      (Icons.storage_rounded, 'Disk space', '${m.diskGb} GB'),
      (Icons.crop_free_rounded, 'Screen edge margin', m.screenMargin.label),
      if (container) ...[
        (
          Icons.view_in_ar_outlined,
          'Graphics',
          m.useGpu ? "The phone's GPU" : 'The CPU',
        ),
        (
          Icons.folder_shared_outlined,
          'Phone storage',
          m.shareStorage ? 'Shared at /mnt/android' : 'Not shared',
        ),
        (Icons.translate_rounded, 'Language', language),
        (
          m.protected ? Icons.lock_outline_rounded : Icons.lock_open_rounded,
          'Security',
          m.encrypted
              ? 'Locked, home folder encrypted'
              : m.locked
              ? 'Locked'
              : 'Not locked',
        ),
      ],
    ];
    return LayoutBuilder(
      builder: (context, c) {
        final columns = c.maxWidth < 560 ? 1 : 2;
        final width = c.maxWidth / columns;
        return Padding(
          padding: const EdgeInsets.symmetric(vertical: 8),
          child: Wrap(
            children: [
              for (final (icon, label, value) in items)
                SizedBox(
                  width: width,
                  child: ListTile(
                    dense: true,
                    leading: Icon(icon),
                    title: Text(label),
                    subtitle: Text(
                      value,
                      style: Theme.of(context).textTheme.bodyMedium,
                    ),
                  ),
                ),
            ],
          ),
        );
      },
    );
  }
}
