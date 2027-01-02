import 'package:flutter/material.dart';

import '../services/host_platform.dart';
import '../services/machine_controller.dart';

/// Pairs a Wii Remote with the phone: Android's own pairing dialog asks for
/// a PIN nobody can type, so Virtola answers it (WiiRemotePairing.kt).
Future<void> pairWiiRemote(
  BuildContext context,
  MachineController controller,
) => showDialog<void>(
  context: context,
  barrierDismissible: false,
  builder: (_) => _WiiRemoteDialog(controller: controller),
);

class _WiiRemoteDialog extends StatefulWidget {
  const _WiiRemoteDialog({required this.controller});

  final MachineController controller;

  @override
  State<_WiiRemoteDialog> createState() => _WiiRemoteDialogState();
}

class _WiiRemoteDialogState extends State<_WiiRemoteDialog> {
  WiiPairing? _result;

  @override
  void initState() {
    super.initState();
    _pair();
  }

  /// Set once the user asked to pair another remote; "Try again" keeps it.
  bool _another = false;

  Future<void> _pair({bool? another}) async {
    _another = another ?? _another;
    setState(() => _result = null);
    WiiPairing result;
    try {
      result = await widget.controller.pairWiiRemote(another: _another);
    } on Exception {
      result = const WiiPairing(WiiPairingOutcome.failed);
    }
    if (mounted) setState(() => _result = result);
  }

  Future<void> _cancel() async {
    await widget.controller.cancelWiiRemotePairing();
    if (mounted) Navigator.of(context).pop();
  }

  static String _message(WiiPairing r) => switch (r.outcome) {
    WiiPairingOutcome.paired =>
      '${r.name ?? 'The Wii Remote'} is paired. Programs in a machine see it '
          'as a game controller while its desktop is shown.\n\n'
          'It does not connect by itself later: press 1 and 2 again to '
          'connect it.',
    WiiPairingOutcome.notFound =>
      'No Wii Remote found. Press 1 and 2 at the same time, so that its '
          'lights blink, and try again.',
    WiiPairingOutcome.failed =>
      'The Wii Remote could not be paired. Its lights may have stopped '
          'blinking first; press 1 and 2 again and try once more.',
    WiiPairingOutcome.cancelled => 'Pairing was stopped.',
    WiiPairingOutcome.noBluetooth => 'This phone has no Bluetooth.',
    WiiPairingOutcome.bluetoothOff =>
      'Bluetooth is off. Turn it on and try again.',
    WiiPairingOutcome.permission =>
      'Virtola needs the "Nearby devices" permission to pair a Wii Remote.',
    WiiPairingOutcome.alreadyPaired => switch (r.connected) {
      true =>
        '${r.name ?? 'A Wii Remote'} is paired and connected. Programs in a '
            'machine see it as a game controller while its desktop is shown.',
      false =>
        '${r.name ?? 'A Wii Remote'} is paired already. Press 1 and 2 to '
            'connect it.',
      null =>
        '${r.name ?? 'A Wii Remote'} is paired already. If it is not '
            'connected, press 1 and 2 to connect it.',
    },
  };

  @override
  Widget build(BuildContext context) {
    final result = _result;
    final searching = result == null;
    final paired =
        result?.outcome == WiiPairingOutcome.paired ||
        result?.outcome == WiiPairingOutcome.alreadyPaired;
    final retry =
        result != null &&
        !paired &&
        result.outcome != WiiPairingOutcome.noBluetooth;
    return AlertDialog(
      icon: Icon(
        paired
            ? Icons.check_circle_outline_rounded
            : Icons.sports_esports_outlined,
      ),
      title: const Text('Pair a Wii Remote'),
      content: searching
          ? const Row(
              children: [
                SizedBox.square(
                  dimension: 24,
                  child: CircularProgressIndicator(strokeWidth: 3),
                ),
                SizedBox(width: 20),
                Expanded(
                  child: Text(
                    'Press 1 and 2 on the Wii Remote at the same time and '
                    'keep it close to the phone.',
                  ),
                ),
              ],
            )
          : Text(_message(result)),
      actions: [
        if (searching)
          TextButton(onPressed: _cancel, child: const Text('Cancel'))
        else ...[
          if (retry)
            TextButton(onPressed: _pair, child: const Text('Try again')),
          if (result.outcome == WiiPairingOutcome.alreadyPaired)
            TextButton(
              onPressed: () => _pair(another: true),
              child: const Text('Pair another'),
            ),
          TextButton(
            onPressed: () => Navigator.of(context).pop(),
            child: const Text('Close'),
          ),
        ],
      ],
    );
  }
}
