import 'dart:async';

import 'package:flutter/material.dart';

import '../models/machine.dart';
import '../services/host_platform.dart';
import '../services/machine_controller.dart';
import '../widgets/machine_widgets.dart';
import 'machine_edit_page.dart';
import 'templates_page.dart';

/// What the user can do with machines, with the questions and checks that
/// come with it (unlocking, permissions, progress). Shared by the machine
/// list and a machine's page.
class MachineActions {
  const MachineActions(this.controller);

  final MachineController controller;

  Future<void> edit(BuildContext context, [Machine? machine]) async {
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
          templates: controller.templates,
          onMoreTemplates: (pageContext) async {
            await Navigator.of(pageContext).push(
              MaterialPageRoute<void>(
                builder: (_) => TemplatesPage(controller: controller),
              ),
            );
            return controller.templates;
          },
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

  /// Whether the machine was deleted.
  Future<bool> delete(BuildContext context, Machine m) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        icon: const Icon(Icons.delete_forever_outlined),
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
            style: FilledButton.styleFrom(
              backgroundColor: Theme.of(ctx).colorScheme.error,
              foregroundColor: Theme.of(ctx).colorScheme.onError,
            ),
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('Delete'),
          ),
        ],
      ),
    );
    if (ok != true || !context.mounted) return false;
    if (await _unlock(context, m, 'Unlock to delete "${m.name}"') == null ||
        !context.mounted) {
      return false;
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
    return error == null;
  }

  Future<void> export(BuildContext context, Machine m) async {
    if (await _unlock(context, m, 'Unlock to export "${m.name}"') == null ||
        !context.mounted) {
      return;
    }
    final messenger = ScaffoldMessenger.of(context);
    final error = await controller.exportMachine(m);
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  /// Asks for an exported machine, shows what is in it, and imports it if
  /// the user agrees.
  Future<void> importMachine(BuildContext context) async {
    final messenger = ScaffoldMessenger.of(context);
    final (:preview, :error) = await controller.pickImport();
    if (error != null) {
      messenger.showSnackBar(SnackBar(content: Text(error)));
      return;
    }
    if (preview == null || !context.mounted) return;
    final ok = await showDialog<bool>(
      context: context,
      builder: (_) => ImportDialog(preview: preview, host: controller.hostInfo),
    );
    if (ok != true) return;
    final failed = await controller.importMachine(preview);
    if (failed != null) {
      messenger.showSnackBar(SnackBar(content: Text(failed)));
    }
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

  Future<void> install(BuildContext context, Machine m) async {
    final messenger = ScaffoldMessenger.of(context);
    await _checkBatteryOptimization(context);
    final error = await controller.install(m);
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  Future<void> open(BuildContext context, Machine m) async {
    if (await _unlock(context, m, 'Unlock "${m.name}"') == null ||
        !context.mounted) {
      return;
    }
    final messenger = ScaffoldMessenger.of(context);
    final error = await controller.openDesktop(m);
    if (error != null) messenger.showSnackBar(SnackBar(content: Text(error)));
  }

  Future<void> toggle(BuildContext context, Machine m) async {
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
      open(context, m);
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

/// What an exported machine holds, shown before it is imported.
class ImportDialog extends StatelessWidget {
  const ImportDialog({super.key, required this.preview, required this.host});

  final ImportPreview preview;
  final HostInfo host;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final m = preview.machine;
    final file = preview.file;
    final size = file.sizeBytes;
    final free = file.freeBytes;
    final warnings = [
      if (m.cpuCores > host.cpuCores)
        'Set to ${m.cpuCores} cores; this phone has ${host.cpuCores}.',
      if (m.ramMb > host.totalRamMb)
        'Set to ${gb(m.ramMb)} GB of memory; this phone has '
            '${gb(host.totalRamMb)} GB.',
      if (size != null && free != null && free < size)
        'Not enough free space: the machine needs more than the '
            '${_bytes(size)} of the file.',
    ];
    return AlertDialog(
      scrollable: true,
      icon: const Icon(Icons.download_outlined),
      title: Text('Import "${m.name}"?'),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          _row(
            context,
            Icons.insert_drive_file_outlined,
            'File',
            [
              file.fileName ?? 'Unknown name',
              if (size != null) _bytes(size),
            ].join(' · '),
          ),
          _row(context, Icons.memory_outlined, 'Machine', machineSpecs(m)),
          _row(
            context,
            Icons.event_outlined,
            'Created',
            MaterialLocalizations.of(context).formatShortDate(m.createdAt),
          ),
          if (free != null)
            _row(
              context,
              Icons.sd_storage_outlined,
              'Free on this phone',
              _bytes(free),
            ),
          if (preview.renamedFrom != null)
            _row(
              context,
              Icons.drive_file_rename_outline,
              'Name',
              'A machine named "${preview.renamedFrom}" exists already, so '
                  'this one is added as "${m.name}".',
            ),
          if (m.encrypted)
            _row(
              context,
              Icons.enhanced_encryption_outlined,
              'Encrypted',
              'The home folders open only with their password.',
            ),
          if (m.locked)
            _row(
              context,
              Icons.fingerprint,
              'Locked',
              'Asks for fingerprint, face or the screen lock before use.',
            ),
          for (final w in warnings)
            _row(
              context,
              Icons.warning_amber_rounded,
              null,
              w,
              color: theme.colorScheme.error,
            ),
          const SizedBox(height: 8),
          Text(
            'The machine is added as a new one and unpacked from the file. '
            'The file stays as it is.',
            style: theme.textTheme.bodySmall,
          ),
        ],
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context, false),
          child: const Text('Cancel'),
        ),
        FilledButton(
          onPressed: () => Navigator.pop(context, true),
          child: const Text('Import'),
        ),
      ],
    );
  }

  Widget _row(
    BuildContext context,
    IconData icon,
    String? label,
    String text, {
    Color? color,
  }) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 6),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(icon, size: 20, color: color ?? theme.colorScheme.primary),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                if (label != null)
                  Text(label, style: theme.textTheme.labelMedium),
                Text(
                  text,
                  style: theme.textTheme.bodyMedium?.copyWith(color: color),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

/// "1.2 GB", "340 MB", "12 KB"
String _bytes(int bytes) {
  const kb = 1024, mb = 1024 * kb, gb = 1024 * mb;
  if (bytes >= gb) return '${(bytes / gb).toStringAsFixed(1)} GB';
  if (bytes >= mb) return '${(bytes / mb).round()} MB';
  return '${(bytes / kb).ceil()} KB';
}
