import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

import '../models/machine.dart';
import '../services/host_platform.dart';
import '../services/machine_controller.dart';

/// A machine together with what the controller knows about it right now.
class MachineView {
  const MachineView(this.controller, this.machine);

  final MachineController controller;
  final Machine machine;

  MachineStatus get status => controller.statusOf(machine);
  bool get installed => controller.isInstalled(machine);

  /// Set up by an older version of Virtola; setting it up again updates it.
  bool get outdated => controller.isOutdated(machine);
  String? get error => controller.errorOf(machine);
  InstallProgress? get install => controller.installProgressOf(machine);
  MachineStats? get stats => controller.statsOf(machine);
  int? get diskMb => controller.diskMbOf(machine);
  Uint8List? get preview => controller.previewOf(machine);
  bool get exporting => controller.isExporting(machine);
  double? get exportProgress => controller.exportProgressOf(machine);

  bool get installing => install?.phase.active ?? false;
  bool get installFailed => install?.phase == InstallPhase.error;
  bool get running => status == MachineStatus.running;
  bool get canOpen => running && controller.sessionOf(machine) != null;
  bool get busy =>
      installing ||
      exporting ||
      status == MachineStatus.starting ||
      status == MachineStatus.stopping;

  /// Settings, export and delete need the machine stopped and idle.
  bool get canEdit => !running && !busy;
  bool get canExport => installed && !running && !busy;
}

/// What a machine is doing, in words, with a color and an icon.
({String text, Color color, IconData icon}) machineStatus(
  MachineView v,
  ColorScheme scheme,
) {
  final progress = v.exportProgress;
  return switch (v.status) {
    _ when v.installing => (
      text: installText(v.install!),
      color: scheme.tertiary,
      icon: Icons.downloading_rounded,
    ),
    _ when v.exporting => (
      text:
          'Exporting${progress == null ? ' ...' : ' ${(progress * 100).toStringAsFixed(0)} %'}',
      color: scheme.tertiary,
      icon: Icons.archive_outlined,
    ),
    _ when v.installFailed => (
      text: 'Setup failed: ${v.install!.message ?? 'unknown error'}',
      color: scheme.error,
      icon: Icons.error_outline_rounded,
    ),
    _ when !v.installed && v.outdated => (
      text: 'Update needed',
      color: scheme.tertiary,
      icon: Icons.system_update_alt_rounded,
    ),
    _ when !v.installed => (
      text: 'Not set up',
      color: scheme.outline,
      icon: Icons.cloud_download_outlined,
    ),
    MachineStatus.stopped => (
      text: 'Stopped',
      color: scheme.outline,
      icon: Icons.stop_circle_outlined,
    ),
    MachineStatus.starting => (
      text: 'Starting ...',
      color: scheme.tertiary,
      icon: Icons.hourglass_top_rounded,
    ),
    MachineStatus.running => (
      text: 'Running',
      color: scheme.primary,
      icon: Icons.play_circle_outline_rounded,
    ),
    MachineStatus.stopping => (
      text: 'Stopping ...',
      color: scheme.tertiary,
      icon: Icons.hourglass_bottom_rounded,
    ),
    MachineStatus.error => (
      text: v.error ?? 'Error',
      color: scheme.error,
      icon: Icons.error_outline_rounded,
    ),
  };
}

String installText(InstallProgress p) {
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

String gb(int mb) => (mb / 1024).toStringAsFixed(1);

/// "Container · 4 cores · 4.0 GB RAM · 16 GB"
String machineSpecs(Machine m) =>
    '${m.backend.shortLabel} · ${m.cpuCores} cores · '
    '${gb(m.ramMb)} GB RAM · ${m.diskGb} GB';

/// The status as a small tinted pill.
class StatusPill extends StatelessWidget {
  const StatusPill(this.view, {super.key});

  final MachineView view;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final s = machineStatus(view, theme.colorScheme);
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(
        color: s.color.withValues(alpha: 0.14),
        borderRadius: BorderRadius.circular(999),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          Icon(s.icon, size: 16, color: s.color),
          const SizedBox(width: 6),
          Flexible(
            child: Text(
              s.text,
              maxLines: 2,
              overflow: TextOverflow.ellipsis,
              style: theme.textTheme.labelLarge?.copyWith(color: s.color),
            ),
          ),
        ],
      ),
    );
  }
}

/// The machine's desktop as last seen, in a frame of its shape; a tinted
/// 16:9 placeholder before there is one. Dimmed when the machine is not running.
class MachinePreview extends StatelessWidget {
  const MachinePreview(
    this.view, {
    super.key,
    this.onTap,
    this.borderRadius = BorderRadius.zero,
  });

  final MachineView view;
  final VoidCallback? onTap;
  final BorderRadius borderRadius;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    final jpeg = view.preview;
    final live = view.running;
    final Widget content;
    if (jpeg == null) {
      content = DecoratedBox(
        decoration: BoxDecoration(
          gradient: LinearGradient(
            begin: Alignment.topLeft,
            end: Alignment.bottomRight,
            colors: [scheme.primaryContainer, scheme.tertiaryContainer],
          ),
        ),
        child: Center(
          child: Icon(
            view.machine.protected
                ? Icons.lock_outline_rounded
                : view.machine.backend == MachineBackend.vm
                ? Icons.memory_rounded
                : Icons.desktop_windows_outlined,
            size: 56,
            color: scheme.onPrimaryContainer.withValues(alpha: 0.7),
          ),
        ),
      );
    } else {
      final image = Image.memory(
        jpeg,
        fit: BoxFit.cover,
        alignment: Alignment.bottomCenter,
        // Keep showing the old picture while the new one decodes.
        gaplessPlayback: true,
        filterQuality: FilterQuality.medium,
        semanticLabel: live ? 'Desktop' : 'Desktop when last running',
      );
      content = ColoredBox(
        color: scheme.surfaceContainerHighest,
        child: live ? image : Opacity(opacity: 0.45, child: image),
      );
    }
    // The whole desktop, whatever the screen's shape: a phone's is about
    // 2:1, DeX's 16:9.
    final size = jpeg == null ? null : jpegSize(jpeg);
    final aspect = size == null
        ? 16 / 9
        : (size.width / size.height).clamp(4 / 3, 2.4).toDouble();
    final framed = ClipRRect(
      borderRadius: borderRadius,
      child: AspectRatio(
        aspectRatio: aspect,
        child: Stack(
          fit: StackFit.expand,
          children: [
            content,
            if (view.machine.protected)
              Positioned(
                top: 12,
                right: 12,
                child: _Badge(
                  icon: view.machine.encrypted
                      ? Icons.enhanced_encryption_outlined
                      : Icons.lock_outline_rounded,
                  tooltip: view.machine.encrypted
                      ? 'Locked, home folder encrypted'
                      : 'Locked',
                ),
              ),
            if (onTap != null)
              Material(
                type: MaterialType.transparency,
                child: InkWell(onTap: onTap),
              ),
          ],
        ),
      ),
    );
    return framed;
  }
}

class _Badge extends StatelessWidget {
  const _Badge({required this.icon, required this.tooltip});

  final IconData icon;
  final String tooltip;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Tooltip(
      message: tooltip,
      child: Container(
        padding: const EdgeInsets.all(6),
        decoration: BoxDecoration(
          color: scheme.surface.withValues(alpha: 0.85),
          shape: BoxShape.circle,
        ),
        child: Icon(icon, size: 18, color: scheme.onSurface),
      ),
    );
  }
}

/// The main buttons for the machine's state: set up, start, open, stop.
class MachinePrimaryActions extends StatelessWidget {
  const MachinePrimaryActions(
    this.view, {
    super.key,
    required this.onInstall,
    required this.onToggle,
    required this.onOpen,
  });

  final MachineView view;
  final VoidCallback onInstall;
  final VoidCallback onToggle;
  final VoidCallback onOpen;

  @override
  Widget build(BuildContext context) {
    final busy = view.busy;
    if (!view.installed) {
      return FilledButton.icon(
        onPressed: busy ? null : onInstall,
        icon: Icon(
          view.outdated
              ? Icons.system_update_alt_rounded
              : Icons.download_rounded,
        ),
        label: Text(view.outdated ? 'Update' : 'Set up'),
      );
    }
    if (view.running) {
      return Wrap(
        spacing: 8,
        runSpacing: 8,
        alignment: WrapAlignment.end,
        children: [
          if (view.canOpen)
            FilledButton.icon(
              onPressed: onOpen,
              icon: const Icon(Icons.open_in_full_rounded),
              label: const Text('Open'),
            ),
          FilledButton.tonalIcon(
            onPressed: busy ? null : onToggle,
            icon: const Icon(Icons.stop_rounded),
            label: const Text('Stop'),
          ),
        ],
      );
    }
    return FilledButton.icon(
      onPressed: busy ? null : onToggle,
      icon: const Icon(Icons.play_arrow_rounded),
      label: const Text('Start'),
    );
  }
}

/// Usage against the configured limits. Container limits are not enforced,
/// so going over is shown, not prevented.
List<Widget> usageMeters(MachineView v, {double width = 150}) {
  final m = v.machine;
  final s = v.running ? v.stats : null;
  final disk = v.diskMb;
  return [
    if (s != null)
      UsageMeter(
        icon: Icons.memory_rounded,
        label: 'Memory',
        value: '${gb(s.memoryMb)} / ${gb(m.ramMb)} GB',
        fraction: s.memoryMb / m.ramMb,
        width: width,
      ),
    if (s != null)
      UsageMeter(
        icon: Icons.speed_rounded,
        label: 'CPU',
        value: s.cpuPercent == null
            ? '...'
            : '${s.cpuPercent!.toStringAsFixed(0)} %',
        fraction: (s.cpuPercent ?? 0) / 100,
        tooltip: 'Share of all ${m.cpuCores} cores of the device',
        width: width,
      ),
    if (disk != null)
      UsageMeter(
        icon: Icons.storage_rounded,
        label: 'Disk',
        value: '${gb(disk)} / ${m.diskGb} GB',
        fraction: disk / (m.diskGb * 1024),
        width: width,
      ),
    if (s != null)
      UsageMeter(
        icon: Icons.account_tree_outlined,
        label: 'Processes',
        value: '${s.processes}',
        tooltip:
            'Android may stop apps with more than 32 processes '
            'unless child process restrictions are disabled.',
        width: width,
      ),
  ];
}

/// One usage value with an optional bar; red when over the limit.
class UsageMeter extends StatelessWidget {
  const UsageMeter({
    super.key,
    required this.icon,
    required this.label,
    required this.value,
    this.fraction,
    this.tooltip,
    this.width = 150,
  });

  final IconData icon;
  final String label;
  final String value;
  final double? fraction;
  final String? tooltip;
  final double width;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final over = (fraction ?? 0) > 1;
    final color = over ? theme.colorScheme.error : null;
    final meter = SizedBox(
      width: width,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(
                icon,
                size: 16,
                color: color ?? theme.colorScheme.onSurfaceVariant,
              ),
              const SizedBox(width: 6),
              Expanded(
                child: Text(
                  '$label  $value${over ? ' - over limit' : ''}',
                  style: theme.textTheme.bodySmall?.copyWith(color: color),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
            ],
          ),
          if (fraction != null) ...[
            const SizedBox(height: 6),
            LinearProgressIndicator(
              value: fraction!.clamp(0, 1).toDouble(),
              color: color,
            ),
          ],
        ],
      ),
    );
    return tooltip == null ? meter : Tooltip(message: tooltip!, child: meter);
  }
}

/// The setup's output, folded away until asked for. While the setup runs
/// it is read again every second and follows the end, unless the user has
/// scrolled up to read.
class SetupLog extends StatefulWidget {
  const SetupLog({
    super.key,
    required this.load,
    required this.live,
    this.initiallyOpen = false,
  });

  final Future<String?> Function() load;
  final bool live;
  final bool initiallyOpen;

  @override
  State<SetupLog> createState() => _SetupLogState();
}

class _SetupLogState extends State<SetupLog> {
  static const _maxLines = 400;

  final _scroll = ScrollController();
  late bool _open = widget.initiallyOpen;
  String _text = '';
  Timer? _timer;

  @override
  void initState() {
    super.initState();
    if (_open) _follow();
  }

  @override
  void didUpdateWidget(SetupLog old) {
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
            icon: Icon(
              _open ? Icons.expand_less_rounded : Icons.expand_more_rounded,
            ),
            label: Text(_open ? 'Hide setup log' : 'Show setup log'),
          ),
        ),
        AnimatedSize(
          duration: const Duration(milliseconds: 200),
          curve: Curves.easeOutCubic,
          alignment: Alignment.topCenter,
          child: !_open
              ? const SizedBox(width: double.infinity)
              : Container(
                  height: 280,
                  padding: const EdgeInsets.all(12),
                  decoration: BoxDecoration(
                    color: theme.colorScheme.surfaceContainerHighest,
                    borderRadius: BorderRadius.circular(16),
                  ),
                  child: SingleChildScrollView(
                    controller: _scroll,
                    child: SelectableText(
                      _text.isEmpty ? 'No output yet.' : _text,
                      style: theme.textTheme.bodySmall?.copyWith(
                        fontFamily: 'monospace',
                        fontSize: 11,
                        height: 1.35,
                      ),
                    ),
                  ),
                ),
        ),
      ],
    );
  }
}

/// Width and height from a JPEG's frame header; null if there is none.
Size? jpegSize(Uint8List b) {
  var i = 2;
  while (i + 9 < b.length) {
    if (b[i] != 0xFF) return null;
    final marker = b[i + 1];
    final length = (b[i + 2] << 8) | b[i + 3];
    // Start of frame, except DHT (C4), JPG (C8) and DAC (CC).
    if (marker >= 0xC0 &&
        marker <= 0xCF &&
        marker != 0xC4 &&
        marker != 0xC8 &&
        marker != 0xCC) {
      final height = (b[i + 5] << 8) | b[i + 6];
      final width = (b[i + 7] << 8) | b[i + 8];
      return width > 0 && height > 0
          ? Size(width.toDouble(), height.toDouble())
          : null;
    }
    i += 2 + length;
  }
  return null;
}
