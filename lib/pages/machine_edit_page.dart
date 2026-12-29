import 'package:flutter/material.dart';

import '../models/machine.dart';
import '../models/machine_template.dart';
import '../services/host_platform.dart';
import '../services/machine_controller.dart';

/// Creates or edits a machine. Returns the saved machine via Navigator.pop.
class MachineEditPage extends StatefulWidget {
  const MachineEditPage({
    super.key,
    required this.host,
    this.machine,
    this.deviceSecure = false,
    this.installed = false,
    this.onChangePassword,
    this.templates = const [MachineTemplate.mint],
    this.onMoreTemplates,
  });

  final HostInfo host;
  final Machine? machine;

  /// Whether the phone has a screen lock (needed to lock the machine).
  final bool deviceSecure;

  /// Whether the machine is set up (needed to encrypt its home).
  final bool installed;

  /// Changes the password of the encrypted home, on this page's context.
  final Future<void> Function(BuildContext context)? onChangePassword;

  /// The templates on this phone, to set a new machine up from.
  final List<MachineTemplate> templates;

  /// Opens the Templates page; returns the templates on the phone after.
  final Future<List<MachineTemplate>> Function(BuildContext context)?
  onMoreTemplates;

  @override
  State<MachineEditPage> createState() => _MachineEditPageState();
}

class _MachineEditPageState extends State<MachineEditPage> {
  final _formKey = GlobalKey<FormState>();
  late final TextEditingController _name;
  late MachineBackend _backend;
  late int _cpu;
  late int _ramMb;
  late int _diskGb;
  late ScreenMargin _screenMargin;
  late bool _shareStorage;
  late bool _useGpu;
  late String? _language;
  late bool _locked;
  late bool _encrypted;
  late String _template;
  late List<MachineTemplate> _templates;

  bool get _isNew => widget.machine == null;

  /// The phone's language as a Linux locale name, for the default entry.
  String get _phoneLocale {
    final l = WidgetsBinding.instance.platformDispatcher.locale;
    return l.countryCode == null || l.countryCode!.isEmpty
        ? l.languageCode
        : '${l.languageCode}_${l.countryCode}';
  }

  // Derive limits from the hardware; Android itself needs RAM too.
  int get _maxCpu => widget.host.cpuCores.clamp(1, 64);
  int get _maxRamMb =>
      ((widget.host.totalRamMb - 2048) ~/ 512 * 512).clamp(1024, 1 << 20);
  int get _minDiskGb =>
      widget.machine?.diskGb ?? 4; // shrinking is not possible
  int get _maxDiskGb =>
      (widget.host.freeStorageGb + (widget.machine?.diskGb ?? 0)).clamp(
        _minDiskGb + 1,
        1024,
      );

  @override
  void initState() {
    super.initState();
    final m = widget.machine;
    _name = TextEditingController(text: m?.name ?? 'Debian Desktop');
    _backend = m?.backend ?? MachineBackend.container;
    _cpu = (m?.cpuCores ?? (_maxCpu / 2).ceil()).clamp(1, _maxCpu);
    _ramMb = (m?.ramMb ?? 4096).clamp(1024, _maxRamMb);
    _diskGb = (m?.diskGb ?? 16).clamp(_minDiskGb, _maxDiskGb);
    _screenMargin = m?.screenMargin ?? ScreenMargin.auto;
    _shareStorage = m?.shareStorage ?? true;
    _useGpu = m?.useGpu ?? true;
    _language = m?.language;
    _locked = m?.locked ?? false;
    _encrypted = m?.encrypted ?? false;
    _templates = widget.templates;
    _template = m?.template ?? MachineTemplate.defaultId;
  }

  MachineTemplate? _templateById(String id) =>
      _templates.where((t) => t.id == id).firstOrNull;

  /// Picks [id]; a name still at its default follows the template.
  void _pickTemplate(String id) {
    final before = _templateById(_template);
    final after = _templateById(id);
    setState(() {
      final name = _name.text.trim();
      if (after != null &&
          (name.isEmpty || name == 'Debian Desktop' || name == before?.name)) {
        _name.text = after.id == MachineTemplate.defaultId
            ? 'Debian Desktop'
            : after.name;
      }
      _template = id;
    });
  }

  Future<void> _moreTemplates() async {
    final list = await widget.onMoreTemplates?.call(context);
    if (list == null || !mounted) return;
    setState(() {
      _templates = list;
      if (_templateById(_template) == null) {
        _template = MachineTemplate.defaultId;
      }
    });
  }

  @override
  void dispose() {
    _name.dispose();
    super.dispose();
  }

  void _save() {
    if (!_formKey.currentState!.validate()) return;
    final base =
        widget.machine ??
        Machine(
          id: MachineController.newId(),
          name: '',
          backend: _backend,
          cpuCores: _cpu,
          ramMb: _ramMb,
          diskGb: _diskGb,
          createdAt: DateTime.now(),
        );
    Navigator.of(context).pop(
      base.copyWith(
        name: _name.text.trim(),
        backend: _backend,
        cpuCores: _cpu,
        ramMb: _ramMb,
        diskGb: _diskGb,
        screenMargin: _screenMargin,
        shareStorage: _shareStorage,
        useGpu: _useGpu,
        language: _language,
        locked: _locked,
        encrypted: _encrypted,
        // Only containers are set up from a template.
        template: _backend == MachineBackend.container
            ? _template
            : MachineTemplate.defaultId,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final container = _backend == MachineBackend.container;
    final hint = theme.textTheme.bodySmall?.copyWith(
      color: theme.colorScheme.onSurfaceVariant,
    );
    return Scaffold(
      appBar: AppBar(
        title: Text(_isNew ? 'New machine' : 'Settings'),
        actions: [
          FilledButton.icon(
            onPressed: _save,
            icon: const Icon(Icons.check_rounded),
            label: const Text('Save'),
          ),
          const SizedBox(width: 12),
        ],
      ),
      body: SafeArea(
        top: false,
        child: Form(
          key: _formKey,
          child: Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 720),
              child: ListView(
                padding: const EdgeInsets.fromLTRB(16, 8, 16, 32),
                children: [
                  _Section(
                    title: 'Machine',
                    children: [
                      TextFormField(
                        controller: _name,
                        autofocus: _isNew,
                        decoration: const InputDecoration(
                          labelText: 'Name',
                          prefixIcon: Icon(Icons.badge_outlined),
                        ),
                        validator: (v) => (v == null || v.trim().isEmpty)
                            ? 'Please enter a name'
                            : null,
                      ),
                      const SizedBox(height: 20),
                      if (_isNew) ...[
                        SizedBox(
                          width: double.infinity,
                          child: SegmentedButton<MachineBackend>(
                            segments: [
                              for (final b in MachineBackend.values)
                                ButtonSegment(value: b, label: Text(b.label)),
                            ],
                            selected: {_backend},
                            onSelectionChanged: (s) =>
                                setState(() => _backend = s.first),
                          ),
                        ),
                        const SizedBox(height: 8),
                        Text(_backend.description, style: hint),
                        if (container) ...[
                          const SizedBox(height: 20),
                          Text('Template', style: theme.textTheme.titleSmall),
                          const SizedBox(height: 4),
                          RadioGroup<String>(
                            groupValue: _template,
                            onChanged: (id) {
                              if (id != null) _pickTemplate(id);
                            },
                            child: Column(
                              children: [
                                for (final t in _templates)
                                  RadioListTile<String>(
                                    value: t.id,
                                    contentPadding: EdgeInsets.zero,
                                    title: Text(t.name),
                                    subtitle: Text(t.description),
                                  ),
                              ],
                            ),
                          ),
                          if (widget.onMoreTemplates != null)
                            Align(
                              alignment: AlignmentDirectional.centerStart,
                              child: TextButton.icon(
                                onPressed: _moreTemplates,
                                icon: const Icon(Icons.layers_outlined),
                                label: const Text('Get more templates'),
                              ),
                            ),
                        ],
                      ] else ...[
                        if (container)
                          ListTile(
                            contentPadding: const EdgeInsets.symmetric(
                              horizontal: 4,
                            ),
                            leading: const Icon(Icons.layers_outlined),
                            title: Text(
                              _templateById(_template)?.name ?? _template,
                            ),
                            subtitle: const Text(
                              'Template. It cannot be changed after creation.',
                            ),
                          ),
                        // Fixed after creation: shown, not offered.
                        ListTile(
                          contentPadding: const EdgeInsets.symmetric(
                            horizontal: 4,
                          ),
                          leading: const Icon(Icons.inventory_2_outlined),
                          title: Text(_backend.label),
                          subtitle: Text(
                            '${_backend.description} '
                            'The type cannot be changed after creation.',
                          ),
                        ),
                      ],
                    ],
                  ),
                  _Section(
                    title: 'Resources',
                    children: [
                      _SliderTile(
                        icon: Icons.developer_board_outlined,
                        label: 'CPU cores',
                        valueText: '$_cpu of $_maxCpu',
                        value: _cpu.toDouble(),
                        min: 1,
                        max: _maxCpu.toDouble(),
                        divisions: _maxCpu > 1 ? _maxCpu - 1 : null,
                        onChanged: (v) => setState(() => _cpu = v.round()),
                        hint: _cpu < _maxCpu
                            ? 'Runs on the $_cpu fastest cores.'
                            : null,
                      ),
                      _SliderTile(
                        icon: Icons.memory_rounded,
                        label: 'Memory',
                        valueText: '${(_ramMb / 1024).toStringAsFixed(1)} GB',
                        value: _ramMb.toDouble(),
                        min: 1024,
                        max: _maxRamMb.toDouble(),
                        divisions: _maxRamMb > 1024
                            ? (_maxRamMb - 1024) ~/ 512
                            : null,
                        onChanged: (v) => setState(() => _ramMb = v.round()),
                        hint: container
                            ? 'Container mode: not enforced; Virtola warns '
                                  'when the machine uses more.'
                            : null,
                      ),
                      _SliderTile(
                        icon: Icons.storage_rounded,
                        label: 'Disk space',
                        valueText: '$_diskGb GB',
                        value: _diskGb.toDouble(),
                        min: _minDiskGb.toDouble(),
                        max: _maxDiskGb.toDouble(),
                        divisions: _maxDiskGb - _minDiskGb,
                        onChanged: (v) => setState(() => _diskGb = v.round()),
                        hint:
                            'Free on device: ${widget.host.freeStorageGb} GB'
                            '${_isNew ? '' : ' - shrinking is not possible'}'
                            ' - Virtola warns when the machine grows past it',
                      ),
                    ],
                  ),
                  _Section(
                    title: 'Display',
                    children: [
                      Text(
                        'Screen edge margin',
                        style: theme.textTheme.titleSmall,
                      ),
                      const SizedBox(height: 8),
                      Wrap(
                        spacing: 8,
                        runSpacing: 8,
                        children: [
                          for (final m in ScreenMargin.values)
                            ChoiceChip(
                              label: Text(m.label),
                              selected: _screenMargin == m,
                              onSelected: (_) =>
                                  setState(() => _screenMargin = m),
                            ),
                        ],
                      ),
                      const SizedBox(height: 8),
                      Text(
                        'Space kept free around the desktop, so the panel is '
                        'not hidden under rounded screen corners. Auto follows '
                        "the screen's corners. Takes effect on the next start.",
                        style: hint,
                      ),
                      if (container) ...[
                        const SizedBox(height: 8),
                        _Switch(
                          icon: Icons.view_in_ar_outlined,
                          title: 'Use the GPU',
                          subtitle:
                              "OpenGL runs on the phone's graphics chip: "
                              'smoother windows and 3D, less CPU load. Turn '
                              'off if a program draws wrongly; it then runs on '
                              'the CPU. Takes effect on the next start.',
                          value: _useGpu,
                          onChanged: (v) => setState(() => _useGpu = v),
                        ),
                      ],
                    ],
                  ),
                  if (container)
                    _Section(
                      title: 'Phone and language',
                      children: [
                        _Switch(
                          icon: Icons.folder_shared_outlined,
                          title: 'Share phone storage',
                          subtitle:
                              "The phone's files appear in Linux at "
                              '/mnt/android ("Android" in the file manager). '
                              'Needs "All files access" for Virtola.',
                          value: _shareStorage,
                          onChanged: (v) => setState(() => _shareStorage = v),
                        ),
                        const SizedBox(height: 12),
                        DropdownButtonFormField<String?>(
                          initialValue: _language,
                          isExpanded: true,
                          decoration: const InputDecoration(
                            labelText: 'Language',
                            prefixIcon: Icon(Icons.translate_rounded),
                            helperText:
                                'Language and formats of Linux. Changes take '
                                'effect on the next start.',
                            helperMaxLines: 2,
                          ),
                          items: [
                            DropdownMenuItem(
                              value: null,
                              child: Text('Phone language ($_phoneLocale)'),
                            ),
                            for (final (locale, name) in machineLanguages)
                              DropdownMenuItem(
                                value: locale,
                                child: Text(name),
                              ),
                            // A language set elsewhere, e.g. in an imported
                            // machine.
                            if (_language != null &&
                                machineLanguages.every(
                                  (l) => l.$1 != _language,
                                ))
                              DropdownMenuItem(
                                value: _language,
                                child: Text(_language!),
                              ),
                          ],
                          onChanged: (v) => setState(() => _language = v),
                        ),
                      ],
                    ),
                  if (container)
                    _Section(
                      title: 'Security',
                      children: [
                        _Switch(
                          icon: Icons.lock_outline_rounded,
                          title: 'Lock',
                          subtitle: widget.deviceSecure
                              ? 'Ask for fingerprint, face or the screen lock '
                                    'before starting, opening, changing or '
                                    'deleting the machine, and when coming '
                                    'back to its desktop after a minute away.'
                              : 'Set a screen lock in the Android settings '
                                    'first.',
                          value: _locked || _encrypted,
                          onChanged: !widget.deviceSecure || _encrypted
                              ? null
                              : (v) => setState(() => _locked = v),
                        ),
                        _Switch(
                          icon: Icons.enhanced_encryption_outlined,
                          title: 'Encrypt home folder',
                          subtitle: widget.installed
                              ? 'Files in /home and /root are encrypted while '
                                    'the machine is stopped, with a password '
                                    'you choose (and fingerprint or screen '
                                    'lock). Starting and stopping take longer.'
                              : 'Can be turned on once the machine is set up.',
                          value: _encrypted,
                          onChanged: widget.installed
                              ? (v) => setState(() => _encrypted = v)
                              : null,
                        ),
                        if ((widget.machine?.encrypted ?? false) &&
                            _encrypted &&
                            widget.onChangePassword != null)
                          ListTile(
                            contentPadding: const EdgeInsets.symmetric(
                              horizontal: 4,
                            ),
                            leading: const Icon(Icons.password_rounded),
                            title: const Text('Change password'),
                            subtitle: const Text(
                              'Also turns fingerprint and screen lock '
                              'unlocking on again, e.g. after changing the '
                              'screen lock or importing the machine.',
                            ),
                            trailing: const Icon(Icons.chevron_right_rounded),
                            onTap: () => widget.onChangePassword!(context),
                          ),
                      ],
                    ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// A titled group of settings, in a card.
class _Section extends StatelessWidget {
  const _Section({required this.title, required this.children});

  final String title;
  final List<Widget> children;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.only(top: 20),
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
          Card(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: children,
              ),
            ),
          ),
        ],
      ),
    );
  }
}

class _Switch extends StatelessWidget {
  const _Switch({
    required this.icon,
    required this.title,
    required this.subtitle,
    required this.value,
    required this.onChanged,
  });

  final IconData icon;
  final String title;
  final String subtitle;
  final bool value;
  final ValueChanged<bool>? onChanged;

  @override
  Widget build(BuildContext context) => SwitchListTile(
    contentPadding: const EdgeInsets.symmetric(horizontal: 4),
    secondary: Icon(icon),
    title: Text(title),
    subtitle: Text(subtitle),
    value: value,
    onChanged: onChanged,
  );
}

class _SliderTile extends StatelessWidget {
  const _SliderTile({
    required this.icon,
    required this.label,
    required this.valueText,
    required this.value,
    required this.min,
    required this.max,
    required this.onChanged,
    this.divisions,
    this.hint,
  });

  final IconData icon;
  final String label;
  final String valueText;
  final double value;
  final double min;
  final double max;
  final int? divisions;
  final ValueChanged<double>? onChanged;
  final String? hint;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.only(bottom: 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(icon, size: 20, color: theme.colorScheme.onSurfaceVariant),
              const SizedBox(width: 12),
              Expanded(child: Text(label, style: theme.textTheme.titleSmall)),
              Container(
                padding: const EdgeInsets.symmetric(
                  horizontal: 10,
                  vertical: 4,
                ),
                decoration: BoxDecoration(
                  color: theme.colorScheme.secondaryContainer,
                  borderRadius: BorderRadius.circular(999),
                ),
                child: Text(
                  valueText,
                  style: theme.textTheme.labelLarge?.copyWith(
                    color: theme.colorScheme.onSecondaryContainer,
                  ),
                ),
              ),
            ],
          ),
          Slider(
            value: value.clamp(min, max),
            min: min,
            max: max,
            divisions: divisions,
            onChanged: max > min ? onChanged : null,
          ),
          if (hint != null)
            Text(
              hint!,
              style: theme.textTheme.bodySmall?.copyWith(
                color: theme.colorScheme.onSurfaceVariant,
              ),
            ),
        ],
      ),
    );
  }
}
