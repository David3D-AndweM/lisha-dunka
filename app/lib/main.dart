import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import 'app.dart';
import 'core/config.dart';
import 'core/misconfigured_app.dart';
import 'core/providers.dart';

void main() {
  // A build without its configuration is a mistake to catch at startup, not a screen that quietly fails later.
  final AppConfig config;
  try {
    config = AppConfig.fromEnvironment();
  } on ArgumentError catch (error) {
    runApp(MisconfiguredApp(problem: error.message.toString()));
    return;
  }

  runApp(
    ProviderScope(
      overrides: [appConfigProvider.overrideWithValue(config)],
      child: const LishaDunkaApp(),
    ),
  );
}
