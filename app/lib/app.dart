import 'package:flutter/material.dart';

import 'core/theme.dart';
import 'features/discovery/presentation/chart_screen.dart';

class LishaDunkaApp extends StatelessWidget {
  const LishaDunkaApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Lisha Dunka',
      theme: LishaTheme.light,
      darkTheme: LishaTheme.dark,
      // The handset decides; both themes are designed, neither is an afterthought.
      themeMode: ThemeMode.system,
      home: const ChartScreen(),
    );
  }
}
