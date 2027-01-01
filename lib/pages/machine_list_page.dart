import 'dart:async';

import 'package:flutter/material.dart';

import '../models/machine.dart';
import '../services/machine_controller.dart';
import '../widgets/machine_widgets.dart';
import 'machine_actions.dart';
import 'machine_detail_page.dart';
import 'templates_page.dart';
import 'wii_remote_dialog.dart';

class MachineListPage extends StatelessWidget {
  const MachineListPage({super.key, required this.controller});

  final MachineController controller;

  MachineActions get _actions => MachineActions(controller);

  void _details(BuildContext context, Machine m) {
    Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (_) =>
            MachineDetailPage(controller: controller, machineId: m.id),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      floatingActionButton: FloatingActionButton.extended(
        onPressed: () => _actions.edit(context),
        icon: const Icon(Icons.add_rounded),
        label: const Text('New machine'),
      ),
      body: Notices(
        notices: controller.notices,
        child: ListenableBuilder(
          listenable: controller,
          builder: (context, _) {
            final machines = controller.machines;
            void openTemplates() => Navigator.of(context).push(
              MaterialPageRoute<void>(
                builder: (_) => TemplatesPage(controller: controller),
              ),
            );
            // Two labelled buttons do not fit a narrow phone's title bar.
            final narrow = MediaQuery.sizeOf(context).width < 420;
            final actions = [
              if (narrow)
                IconButton(
                  tooltip: 'Templates',
                  onPressed: openTemplates,
                  icon: const Icon(Icons.layers_outlined),
                )
              else
                TextButton.icon(
                  onPressed: openTemplates,
                  icon: const Icon(Icons.layers_outlined),
                  label: const Text('Templates'),
                ),
              IconButton(
                tooltip: 'Pair a Wii Remote',
                onPressed: () => pairWiiRemote(context, controller),
                icon: const Icon(Icons.sports_esports_outlined),
              ),
              TextButton.icon(
                onPressed: () => _actions.importMachine(context),
                icon: const Icon(Icons.download_outlined),
                label: const Text('Import'),
              ),
              const SizedBox(width: 8),
            ];
            // The large title only where there is height to spare, not on
            // a phone in landscape.
            final tall = MediaQuery.sizeOf(context).height >= 560;
            // Keep the title clear of the display cutout in landscape.
            return SafeArea(
              top: false,
              bottom: false,
              child: CustomScrollView(
                slivers: [
                  if (tall)
                    SliverAppBar.large(
                      title: const Text('Virtola'),
                      actions: actions,
                    )
                  else
                    SliverAppBar(
                      pinned: true,
                      title: const Text('Virtola'),
                      actions: actions,
                    ),
                  if (!controller.loaded)
                    const SliverFillRemaining(
                      child: Center(child: CircularProgressIndicator()),
                    )
                  else if (machines.isEmpty)
                    SliverFillRemaining(
                      hasScrollBody: false,
                      child: _EmptyState(
                        onCreate: () => _actions.edit(context),
                        onImport: () => _actions.importMachine(context),
                      ),
                    )
                  else
                    // Android 15 draws edge to edge: keep the cards clear of
                    // the navigation bar (at the side in landscape) and the
                    // display cutout.
                    SliverSafeArea(
                      top: false,
                      sliver: SliverPadding(
                        padding: const EdgeInsets.fromLTRB(16, 8, 16, 112),
                        sliver: SliverLayoutBuilder(
                          builder: (context, constraints) {
                            // One column on phones, two in landscape, up to
                            // three on tablets and DeX.
                            final width = constraints.crossAxisExtent;
                            final columns = width < 600
                                ? 1
                                : (width / 400).floor().clamp(2, 3);
                            final rows = [
                              for (var i = 0; i < machines.length; i += columns)
                                machines.sublist(
                                  i,
                                  (i + columns).clamp(0, machines.length),
                                ),
                            ];
                            return SliverList.separated(
                              itemCount: rows.length,
                              separatorBuilder: (_, _) =>
                                  const SizedBox(height: 16),
                              itemBuilder: (context, r) => Row(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  for (var c = 0; c < columns; c++) ...[
                                    if (c > 0) const SizedBox(width: 16),
                                    Expanded(
                                      child: c < rows[r].length
                                          ? _card(context, rows[r][c])
                                          : const SizedBox.shrink(),
                                    ),
                                  ],
                                ],
                              ),
                            );
                          },
                        ),
                      ),
                    ),
                ],
              ),
            );
          },
        ),
      ),
    );
  }

  Widget _card(BuildContext context, Machine m) => _MachineCard(
    view: MachineView(controller, m),
    onDetails: () => _details(context, m),
    onInstall: () => _actions.install(context, m),
    onToggle: () => _actions.toggle(context, m),
    onOpen: () => _actions.open(context, m),
    onEdit: () => _actions.edit(context, m),
    onExport: () => _actions.export(context, m),
    onDelete: () => _actions.delete(context, m),
  );
}

class _EmptyState extends StatelessWidget {
  const _EmptyState({required this.onCreate, required this.onImport});

  final VoidCallback onCreate;
  final VoidCallback onImport;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    return Center(
      child: Padding(
        padding: const EdgeInsets.fromLTRB(32, 0, 32, 96),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 420),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Container(
                width: 112,
                height: 112,
                decoration: BoxDecoration(
                  color: scheme.primaryContainer,
                  borderRadius: BorderRadius.circular(36),
                ),
                child: Icon(
                  Icons.desktop_windows_outlined,
                  size: 56,
                  color: scheme.onPrimaryContainer,
                ),
              ),
              const SizedBox(height: 24),
              Text(
                'No machines yet.',
                style: theme.textTheme.headlineSmall,
                textAlign: TextAlign.center,
              ),
              const SizedBox(height: 8),
              Text(
                'A machine is a Linux desktop (Debian with Linux Mint\'s '
                'Cinnamon) that runs right on this phone. Tap "New machine" '
                'to get started.',
                style: theme.textTheme.bodyMedium?.copyWith(
                  color: scheme.onSurfaceVariant,
                ),
                textAlign: TextAlign.center,
              ),
              const SizedBox(height: 24),
              OutlinedButton.icon(
                onPressed: onImport,
                icon: const Icon(Icons.download_outlined),
                label: const Text('Import a machine'),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

class _MachineCard extends StatelessWidget {
  const _MachineCard({
    required this.view,
    required this.onDetails,
    required this.onInstall,
    required this.onToggle,
    required this.onOpen,
    required this.onEdit,
    required this.onExport,
    required this.onDelete,
  });

  final MachineView view;
  final VoidCallback onDetails;
  final VoidCallback onInstall;
  final VoidCallback onToggle;
  final VoidCallback onOpen;
  final VoidCallback onEdit;
  final VoidCallback onExport;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final meters = view.installed && !view.installing
        ? usageMeters(view)
        : const <Widget>[];
    return Card(
      child: InkWell(
        onTap: onDetails,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            MachinePreview(view),
            Padding(
              padding: const EdgeInsets.fromLTRB(20, 12, 8, 16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Expanded(
                        child: Text(
                          view.machine.name,
                          style: theme.textTheme.titleLarge,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                      _MoreMenu(
                        view: view,
                        onEdit: onEdit,
                        onExport: onExport,
                        onDelete: onDelete,
                      ),
                    ],
                  ),
                  Padding(
                    padding: const EdgeInsets.only(right: 12),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          machineSpecs(view.machine),
                          style: theme.textTheme.bodyMedium?.copyWith(
                            color: theme.colorScheme.onSurfaceVariant,
                          ),
                        ),
                        const SizedBox(height: 12),
                        StatusPill(view),
                        if (view.installing || view.exporting) ...[
                          const SizedBox(height: 12),
                          LinearProgressIndicator(
                            value: view.installing
                                ? view.install!.fraction
                                : view.exportProgress,
                          ),
                        ],
                        if (meters.isNotEmpty) ...[
                          const SizedBox(height: 16),
                          Wrap(spacing: 16, runSpacing: 12, children: meters),
                        ],
                        const SizedBox(height: 16),
                        Align(
                          alignment: Alignment.centerRight,
                          child: MachinePrimaryActions(
                            view,
                            onInstall: onInstall,
                            onToggle: onToggle,
                            onOpen: onOpen,
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// Settings, export and delete, the actions needed less often.
class _MoreMenu extends StatelessWidget {
  const _MoreMenu({
    required this.view,
    required this.onEdit,
    required this.onExport,
    required this.onDelete,
  });

  final MachineView view;
  final VoidCallback onEdit;
  final VoidCallback onExport;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final error = Theme.of(context).colorScheme.error;
    return PopupMenuButton<VoidCallback>(
      tooltip: 'More',
      icon: const Icon(Icons.more_vert_rounded),
      onSelected: (action) => action(),
      itemBuilder: (_) => [
        PopupMenuItem(
          value: onEdit,
          enabled: view.canEdit,
          child: ListTile(
            enabled: view.canEdit,
            leading: const Icon(Icons.tune_rounded),
            title: const Text('Settings'),
          ),
        ),
        PopupMenuItem(
          value: onExport,
          enabled: view.canExport,
          child: ListTile(
            enabled: view.canExport,
            leading: const Icon(Icons.archive_outlined),
            title: const Text('Export to a file'),
          ),
        ),
        PopupMenuItem(
          value: onDelete,
          enabled: view.canEdit,
          child: ListTile(
            enabled: view.canEdit,
            leading: Icon(
              Icons.delete_outline_rounded,
              color: view.canEdit ? error : null,
            ),
            title: Text(
              'Delete',
              style: view.canEdit ? TextStyle(color: error) : null,
            ),
          ),
        ),
      ],
    );
  }
}

/// Shows the controller's notices (e.g. a finished export) as snack bars.
class Notices extends StatefulWidget {
  const Notices({super.key, required this.notices, required this.child});

  final Stream<String> notices;
  final Widget child;

  @override
  State<Notices> createState() => _NoticesState();
}

class _NoticesState extends State<Notices> {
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
