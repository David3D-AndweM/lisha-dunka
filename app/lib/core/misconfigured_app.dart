import 'package:flutter/material.dart';

/// Shown when the build itself is wrong — a missing or insecure `--dart-define`. It is deliberately plain and
/// names the problem, because the only person who can see it is whoever built or deployed the app.
class MisconfiguredApp extends StatelessWidget {
  const MisconfiguredApp({required this.problem, super.key});

  final String problem;

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      home: Scaffold(
        body: Center(
          child: Padding(
            padding: const EdgeInsets.all(24),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                const Text('This build is not configured', textAlign: TextAlign.center, style: TextStyle(fontWeight: FontWeight.w700)),
                const SizedBox(height: 8),
                Text(problem, textAlign: TextAlign.center),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
