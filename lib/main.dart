import 'package:flutter/material.dart';

import 'pages/machine_list_page.dart';
import 'services/host_platform.dart';
import 'services/machine_controller.dart';
import 'services/machine_repository.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  final controller = MachineController(
    repository: MachineRepository(),
    host: HostPlatform(),
  )..load();
  runApp(VirtolaApp(controller: controller));
}

class VirtolaApp extends StatelessWidget {
  const VirtolaApp({super.key, required this.controller});

  final MachineController controller;

  @override
  Widget build(BuildContext context) {
    // Gruen in Anlehnung an den Mint-Look.
    const seed = Color(0xFF35A854);
    return MaterialApp(
      title: 'Virtola',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(colorScheme: .fromSeed(seedColor: seed)),
      darkTheme: ThemeData(
        colorScheme: .fromSeed(seedColor: seed, brightness: Brightness.dark),
      ),
      home: MachineListPage(controller: controller),
    );
  }
}
