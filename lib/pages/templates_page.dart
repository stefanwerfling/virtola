import 'package:flutter/material.dart';

import '../models/machine_template.dart';
import '../services/machine_controller.dart';

/// The templates on this phone and those the catalog offers: download,
/// update and remove them. Linux Mint comes with the app.
class TemplatesPage extends StatefulWidget {
  const TemplatesPage({super.key, required this.controller});

  final MachineController controller;

  @override
  State<TemplatesPage> createState() => _TemplatesPageState();
}

class _TemplatesPageState extends State<TemplatesPage> {
  TemplateCatalog? _catalog;
  bool _loading = false;
  final Set<String> _busy = {};

  MachineController get _c => widget.controller;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() => _loading = true);
    final catalog = await _c.templateCatalog();
    await _c.reloadTemplates();
    if (!mounted) return;
    setState(() {
      _catalog = catalog;
      _loading = false;
    });
  }

  Future<void> _run(String id, Future<String?> Function() call) async {
    setState(() => _busy.add(id));
    final error = await call();
    if (!mounted) return;
    setState(() => _busy.remove(id));
    if (error != null) {
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text(error)));
    }
  }

  Future<void> _delete(MachineTemplate t) async {
    final users = _c.machinesFrom(t.id);
    final ok = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text('Remove ${t.name}?'),
        content: Text(
          users.isEmpty
              ? 'It can be downloaded again at any time.'
              : '${users.map((m) => m.name).join(', ')} '
                    '${users.length == 1 ? 'keeps' : 'keep'} running, but cannot '
                    'be set up again until the template is downloaded again.',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('Remove'),
          ),
        ],
      ),
    );
    if (ok == true) await _run(t.id, () => _c.deleteTemplate(t.id));
  }

  Future<void> _loadFile() async {
    final (picked, error) = await _c.pickTemplateFile();
    if (!mounted) return;
    if (error != null) {
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text('Not loaded: $error')));
      return;
    }
    if (picked == null) return;
    final existing = _c.templates.where((t) => t.id == picked.id).firstOrNull;
    final ok = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text('Load ${picked.name}?'),
        content: Text(
          [
            'Version ${picked.version}. ${picked.description}',
            if (existing != null)
              'It replaces ${existing.name} ${existing.version} on this phone.',
            'This file does not come from Virtola\'s template list, so '
                'nothing vouches for it: its setup script runs in every '
                'machine set up from it, with full rights there. Load only '
                'templates you trust.',
          ].join('\n\n'),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('Load'),
          ),
        ],
      ),
    );
    if (ok == true) await _run(picked.id, () => _c.loadTemplateFile(picked));
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Templates'),
        actions: [
          IconButton(
            tooltip: 'Load from a file',
            onPressed: _loadFile,
            icon: const Icon(Icons.file_open_outlined),
          ),
          IconButton(
            tooltip: 'Check for templates',
            onPressed: _loading ? null : _load,
            icon: const Icon(Icons.refresh_rounded),
          ),
        ],
      ),
      body: ListenableBuilder(
        listenable: _c,
        builder: (context, _) {
          final local = _c.templates;
          final catalog = _catalog;
          final offered = {
            for (final e in catalog?.entries ?? const <CatalogTemplate>[])
              e.id: e,
          };
          final available = [
            for (final e in offered.values)
              if (local.every((t) => t.id != e.id)) e,
          ];
          return SafeArea(
            top: false,
            child: ListView(
              padding: const EdgeInsets.fromLTRB(16, 8, 16, 24),
              children: [
                if (_loading) const LinearProgressIndicator(),
                if (catalog != null && catalog.error != null)
                  _Notice(
                    catalog.entries.isEmpty
                        ? 'The template list could not be loaded: ${catalog.error}'
                        : 'Offline: showing the template list from last time.',
                  ),
                const _Heading('On this phone'),
                for (final t in local)
                  _TemplateTile(
                    name: t.name,
                    description: t.description,
                    detail: [
                      t.builtIn
                          ? 'Comes with Virtola'
                          : t.fromFile
                          ? 'Version ${t.version}, from a file'
                          : 'Version ${t.version}',
                      _usage(_c.machinesFrom(t.id).length),
                    ].where((s) => s.isNotEmpty).join(' · '),
                    busy: _busy.contains(t.id),
                    actions: [
                      if (!t.builtIn &&
                          offered[t.id] != null &&
                          offered[t.id]!.version != t.version)
                        FilledButton.tonalIcon(
                          onPressed: () =>
                              _run(t.id, () => _c.downloadTemplate(t.id)),
                          icon: const Icon(Icons.upgrade_rounded),
                          label: Text('Update to ${offered[t.id]!.version}'),
                        ),
                      if (!t.builtIn)
                        IconButton(
                          tooltip: 'Remove',
                          onPressed: () => _delete(t),
                          icon: const Icon(Icons.delete_outline_rounded),
                        ),
                    ],
                  ),
                if (available.isNotEmpty) ...[
                  const _Heading('Available to download'),
                  for (final e in available)
                    _TemplateTile(
                      name: e.name,
                      description: e.description,
                      detail: 'Version ${e.version}',
                      busy: _busy.contains(e.id),
                      actions: [
                        FilledButton.icon(
                          onPressed: () =>
                              _run(e.id, () => _c.downloadTemplate(e.id)),
                          icon: const Icon(Icons.download_rounded),
                          label: const Text('Download'),
                        ),
                      ],
                    ),
                ] else if (catalog != null && catalog.error == null)
                  const _Notice('All templates in the list are on this phone.'),
              ],
            ),
          );
        },
      ),
    );
  }

  static String _usage(int machines) => switch (machines) {
    0 => '',
    1 => 'Used by 1 machine',
    _ => 'Used by $machines machines',
  };
}

class _Heading extends StatelessWidget {
  const _Heading(this.text);

  final String text;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.fromLTRB(4, 20, 4, 8),
    child: Text(
      text,
      style: Theme.of(context).textTheme.titleSmall
          ?.copyWith(color: Theme.of(context).colorScheme.primary),
    ),
  );
}

class _Notice extends StatelessWidget {
  const _Notice(this.text);

  final String text;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.symmetric(vertical: 8),
    child: Text(
      text,
      style: Theme.of(context).textTheme.bodyMedium
          ?.copyWith(color: Theme.of(context).colorScheme.onSurfaceVariant),
    ),
  );
}

class _TemplateTile extends StatelessWidget {
  const _TemplateTile({
    required this.name,
    required this.description,
    required this.detail,
    required this.busy,
    required this.actions,
  });

  final String name;
  final String description;
  final String detail;
  final bool busy;
  final List<Widget> actions;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(20, 16, 12, 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(name, style: theme.textTheme.titleMedium),
            if (description.isNotEmpty) ...[
              const SizedBox(height: 4),
              Text(description, style: theme.textTheme.bodyMedium),
            ],
            const SizedBox(height: 8),
            Row(
              children: [
                Expanded(
                  child: Text(
                    detail,
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: theme.colorScheme.onSurfaceVariant,
                    ),
                  ),
                ),
                if (busy)
                  const Padding(
                    padding: EdgeInsets.all(12),
                    child: SizedBox.square(
                      dimension: 20,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    ),
                  )
                else
                  ...actions,
              ],
            ),
          ],
        ),
      ),
    );
  }
}
