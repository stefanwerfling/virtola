import 'package:flutter/material.dart';

import '../models/machine.dart';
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
        title: Text('"${m.name}" loeschen?'),
        content: const Text(
          'Die Maschine und alle Daten darin werden unwiderruflich entfernt.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('Abbrechen'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('Loeschen'),
          ),
        ],
      ),
    );
    if (ok == true) await controller.delete(m);
  }

  Future<void> _toggle(BuildContext context, Machine m) async {
    final messenger = ScaffoldMessenger.of(context);
    final running = controller.statusOf(m) == MachineStatus.running;
    final error = running
        ? await controller.stop(m)
        : await controller.start(m);
    if (error != null) {
      messenger.showSnackBar(SnackBar(content: Text(error)));
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Virtola')),
      floatingActionButton: FloatingActionButton.extended(
        onPressed: () => _edit(context),
        icon: const Icon(Icons.add),
        label: const Text('Neue Maschine'),
      ),
      body: ListenableBuilder(
        listenable: controller,
        builder: (context, _) {
          if (!controller.loaded) {
            return const Center(child: CircularProgressIndicator());
          }
          final machines = controller.machines;
          if (machines.isEmpty) {
            return const Center(
              child: Text(
                'Noch keine Maschine angelegt.\n'
                'Mit "Neue Maschine" geht es los.',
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
                  onToggle: () => _toggle(context, m),
                  onEdit: () => _edit(context, m),
                  onDelete: () => _delete(context, m),
                ),
            ],
          );
        },
      ),
    );
  }
}

class _MachineCard extends StatelessWidget {
  const _MachineCard({
    required this.machine,
    required this.status,
    required this.onToggle,
    required this.onEdit,
    required this.onDelete,
  });

  final Machine machine;
  final MachineStatus status;
  final VoidCallback onToggle;
  final VoidCallback onEdit;
  final VoidCallback onDelete;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final busy =
        status == MachineStatus.starting || status == MachineStatus.stopping;
    final running = status == MachineStatus.running;
    final (statusText, statusColor) = switch (status) {
      MachineStatus.stopped => ('Gestoppt', theme.colorScheme.outline),
      MachineStatus.starting => ('Startet ...', theme.colorScheme.tertiary),
      MachineStatus.running => ('Laeuft', Colors.green),
      MachineStatus.stopping => ('Stoppt ...', theme.colorScheme.tertiary),
      MachineStatus.error => ('Fehler', theme.colorScheme.error),
    };

    final info = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(machine.name, style: theme.textTheme.titleLarge),
        const SizedBox(height: 4),
        Text(
          '${machine.backend.label} · ${machine.cpuCores} Kerne · '
          '${(machine.ramMb / 1024).toStringAsFixed(1)} GB RAM · '
          '${machine.diskGb} GB',
          style: theme.textTheme.bodyMedium,
        ),
        const SizedBox(height: 4),
        Row(
          children: [
            Icon(Icons.circle, size: 10, color: statusColor),
            const SizedBox(width: 6),
            Text(statusText, style: theme.textTheme.bodySmall),
          ],
        ),
      ],
    );
    final actions = Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        IconButton(
          tooltip: 'Bearbeiten',
          onPressed: running || busy ? null : onEdit,
          icon: const Icon(Icons.tune),
        ),
        IconButton(
          tooltip: 'Loeschen',
          onPressed: running || busy ? null : onDelete,
          icon: const Icon(Icons.delete_outline),
        ),
        const SizedBox(width: 8),
        FilledButton.icon(
          onPressed: busy ? null : onToggle,
          icon: Icon(running ? Icons.stop : Icons.play_arrow),
          label: Text(running ? 'Stoppen' : 'Starten'),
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
        // Schmal (Handy hochkant): Aktionen unter den Text; breit (DeX): daneben.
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
