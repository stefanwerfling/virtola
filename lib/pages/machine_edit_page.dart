import 'package:flutter/material.dart';

import '../models/machine.dart';
import '../services/host_platform.dart';
import '../services/machine_controller.dart';

/// Creates or edits a machine. Returns the saved machine via Navigator.pop.
class MachineEditPage extends StatefulWidget {
  const MachineEditPage({super.key, required this.host, this.machine});

  final HostInfo host;
  final Machine? machine;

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

  bool get _isNew => widget.machine == null;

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
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Scaffold(
      appBar: AppBar(
        title: Text(_isNew ? 'New machine' : 'Edit machine'),
        actions: [
          FilledButton.icon(
            onPressed: _save,
            icon: const Icon(Icons.check),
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
                padding: const EdgeInsets.all(16),
                children: [
                  TextFormField(
                    controller: _name,
                    autofocus: _isNew,
                    decoration: const InputDecoration(
                      labelText: 'Name',
                      border: OutlineInputBorder(),
                    ),
                    validator: (v) => (v == null || v.trim().isEmpty)
                        ? 'Please enter a name'
                        : null,
                  ),
                  const SizedBox(height: 24),
                  Text('Type', style: theme.textTheme.titleMedium),
                  const SizedBox(height: 8),
                  SegmentedButton<MachineBackend>(
                    segments: [
                      for (final b in MachineBackend.values)
                        ButtonSegment(value: b, label: Text(b.label)),
                    ],
                    selected: {_backend},
                    onSelectionChanged: _isNew
                        ? (s) => setState(() => _backend = s.first)
                        : null,
                  ),
                  const SizedBox(height: 8),
                  Text(_backend.description, style: theme.textTheme.bodySmall),
                  if (!_isNew)
                    Text(
                      'The type cannot be changed after creation.',
                      style: theme.textTheme.bodySmall,
                    ),
                  const SizedBox(height: 24),
                  _SliderTile(
                    label: 'CPU cores',
                    valueText: '$_cpu of $_maxCpu',
                    value: _cpu.toDouble(),
                    min: 1,
                    max: _maxCpu.toDouble(),
                    divisions: _maxCpu > 1 ? _maxCpu - 1 : null,
                    onChanged: (v) => setState(() => _cpu = v.round()),
                  ),
                  _SliderTile(
                    label: 'Memory',
                    valueText: '${(_ramMb / 1024).toStringAsFixed(1)} GB',
                    value: _ramMb.toDouble(),
                    min: 1024,
                    max: _maxRamMb.toDouble(),
                    divisions: _maxRamMb > 1024
                        ? (_maxRamMb - 1024) ~/ 512
                        : null,
                    onChanged: (v) => setState(() => _ramMb = v.round()),
                    hint: _backend == MachineBackend.container
                        ? 'Container mode: guideline only (monitored).'
                        : null,
                  ),
                  _SliderTile(
                    label: 'Disk space',
                    valueText: '$_diskGb GB',
                    value: _diskGb.toDouble(),
                    min: _minDiskGb.toDouble(),
                    max: _maxDiskGb.toDouble(),
                    divisions: _maxDiskGb - _minDiskGb,
                    onChanged: (v) => setState(() => _diskGb = v.round()),
                    hint:
                        'Free on device: ${widget.host.freeStorageGb} GB'
                        '${_isNew ? '' : ' - shrinking is not possible'}',
                  ),
                  const SizedBox(height: 8),
                  Text(
                    'Screen edge margin',
                    style: theme.textTheme.titleMedium,
                  ),
                  const SizedBox(height: 8),
                  SegmentedButton<ScreenMargin>(
                    showSelectedIcon: false,
                    segments: [
                      for (final m in ScreenMargin.values)
                        ButtonSegment(value: m, label: Text(m.label)),
                    ],
                    selected: {_screenMargin},
                    onSelectionChanged: (s) =>
                        setState(() => _screenMargin = s.first),
                  ),
                  const SizedBox(height: 8),
                  Text(
                    'Space kept free around the desktop, so the panel is not '
                    'hidden under rounded screen corners. Auto follows the '
                    "screen's corners. Takes effect on the next start.",
                    style: theme.textTheme.bodySmall,
                  ),
                  if (_backend == MachineBackend.container) ...[
                    const SizedBox(height: 16),
                    SwitchListTile(
                      contentPadding: EdgeInsets.zero,
                      title: const Text('Share phone storage'),
                      subtitle: const Text(
                        "The phone's files appear in Linux at /mnt/android "
                        '("Android" in the file manager). Needs "All files '
                        'access" for Virtola.',
                      ),
                      value: _shareStorage,
                      onChanged: (v) => setState(() => _shareStorage = v),
                    ),
                    SwitchListTile(
                      contentPadding: EdgeInsets.zero,
                      title: const Text('Use the GPU'),
                      subtitle: const Text(
                        "OpenGL runs on the phone's graphics chip: smoother "
                        'windows and 3D, less CPU load. Turn off if a program '
                        'draws wrongly; it then runs on the CPU. Takes effect '
                        'on the next start.',
                      ),
                      value: _useGpu,
                      onChanged: (v) => setState(() => _useGpu = v),
                    ),
                  ],
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _SliderTile extends StatelessWidget {
  const _SliderTile({
    required this.label,
    required this.valueText,
    required this.value,
    required this.min,
    required this.max,
    required this.onChanged,
    this.divisions,
    this.hint,
  });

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
              Expanded(child: Text(label, style: theme.textTheme.titleMedium)),
              Text(valueText, style: theme.textTheme.titleMedium),
            ],
          ),
          Slider(
            value: value.clamp(min, max),
            min: min,
            max: max,
            divisions: divisions,
            onChanged: max > min ? onChanged : null,
          ),
          if (hint != null) Text(hint!, style: theme.textTheme.bodySmall),
        ],
      ),
    );
  }
}
