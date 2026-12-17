import 'package:flutter/material.dart';

/// The same visual identity as the web client ("Copperbelt editorial"): warm paper, deep malachite ink, Zambian
/// copper as the one accent that carries meaning. Defined once, in both light and dark, so neither looks borrowed.
abstract final class LishaTheme {
  static const _copper = Color(0xFFB4572B);
  static const _copperLight = Color(0xFFE19A6B);
  static const _malachite = Color(0xFF1F5848);
  static const _paper = Color(0xFFFBF7F0);
  static const _ink = Color(0xFF17322B);
  static const _paperDark = Color(0xFF13211D);
  static const _inkDark = Color(0xFFEFE8DC);

  static ThemeData get light => _theme(
        const ColorScheme.light(
          primary: _copper,
          onPrimary: Colors.white,
          secondary: _malachite,
          surface: _paper,
          onSurface: _ink,
          surfaceContainerHighest: Color(0xFFF3EDE3),
          onSurfaceVariant: Color(0xFF4A5E57),
        ),
      );

  static ThemeData get dark => _theme(
        const ColorScheme.dark(
          primary: _copperLight,
          onPrimary: Color(0xFF13211D),
          secondary: Color(0xFF7FC4AE),
          surface: _paperDark,
          onSurface: _inkDark,
          surfaceContainerHighest: Color(0xFF1C2E28),
          onSurfaceVariant: Color(0xFFBFC9C4),
        ),
      );

  static ThemeData _theme(ColorScheme scheme) {
    final base = ThemeData(colorScheme: scheme, useMaterial3: true);
    return base.copyWith(
      scaffoldBackgroundColor: scheme.surface,
      textTheme: base.textTheme.copyWith(
        displaySmall: base.textTheme.displaySmall?.copyWith(fontWeight: FontWeight.w700, letterSpacing: -0.5, height: 1.05),
        titleMedium: base.textTheme.titleMedium?.copyWith(fontWeight: FontWeight.w600),
        labelSmall: base.textTheme.labelSmall?.copyWith(letterSpacing: 1.4, fontWeight: FontWeight.w600),
      ),
    );
  }
}
