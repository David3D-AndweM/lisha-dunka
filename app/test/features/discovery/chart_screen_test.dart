import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/core/api_failure.dart';
import 'package:lisha_dunka/core/theme.dart';
import 'package:lisha_dunka/features/discovery/domain/chart.dart';
import 'package:lisha_dunka/features/discovery/presentation/chart_providers.dart';
import 'package:lisha_dunka/features/discovery/presentation/chart_screen.dart';

final _chart = Chart(
  id: '22222222-2222-4222-8222-222222222222',
  territory: 'ZM',
  periodStart: DateTime.utc(2026, 12, 5),
  periodEnd: DateTime.utc(2026, 12, 11),
  generatedAt: DateTime.utc(2026, 12, 12, 3),
  methodology: const ChartMethodology(
    version: 'top20-v1',
    description: 'Distinct listener-days of qualified streams over 7 days.',
    windowDays: 7,
    chartSize: 20,
    minListenerDays: 10,
  ),
  entries: const [
    ChartEntry(rank: 1, recordingId: 'r1', score: 1500, title: 'Kalindula Morning', subtitle: 'Mwila · Copper Skies'),
    ChartEntry(rank: 2, recordingId: 'r2', score: 980, title: 'Lusaka Nights', subtitle: 'Mwila'),
  ],
);

/// Wraps the screen in the app's real theme: testing against Flutter's default palette would check colours this
/// app never ships. [dark] selects the other designed theme, which must hold up just as well.
Widget _app(List<Override> overrides, {bool dark = false}) => ProviderScope(
      overrides: overrides,
      child: MaterialApp(
        theme: dark ? LishaTheme.dark : LishaTheme.light,
        home: const ChartScreen(),
      ),
    );

void main() {
  testWidgets('shows the chart, its ranks and who each track is by', (tester) async {
    await tester.pumpWidget(_app([topChartProvider.overrideWith((ref) async => _chart)]));
    await tester.pumpAndSettle();

    expect(find.text('Kalindula Morning'), findsOneWidget);
    expect(find.text('Mwila · Copper Skies'), findsOneWidget);
    expect(find.text('1'), findsOneWidget);
    expect(find.text('2'), findsOneWidget);
  });

  testWidgets('publishes the methodology, so the ranking can be questioned (BP-11)', (tester) async {
    await tester.pumpWidget(_app([topChartProvider.overrideWith((ref) async => _chart)]));
    await tester.pumpAndSettle();

    expect(find.textContaining('top20-v1'), findsOneWidget);
    expect(find.textContaining('listener-days'), findsOneWidget);
  });

  testWidgets('shows something while it is loading, never a blank screen', (tester) async {
    await tester.pumpWidget(_app([
      topChartProvider.overrideWith((ref) => Future.delayed(const Duration(seconds: 1), () => _chart)),
    ]));
    await tester.pump();

    expect(find.byType(CircularProgressIndicator), findsOneWidget);
    await tester.pumpAndSettle();
  });

  testWidgets('explains a failure in the listener\'s terms and offers to try again', (tester) async {
    await tester.pumpWidget(_app([
      topChartProvider.overrideWith((ref) async => throw const ApiFailure(ApiFailureKind.unreachable, 'No connection. Check your network and try again.')),
    ]));
    await tester.pumpAndSettle();

    expect(find.text('No connection. Check your network and try again.'), findsOneWidget);
    expect(find.widgetWithText(FilledButton, 'Try again'), findsOneWidget);
  });

  testWidgets('a failure that is not ours still says something useful, never a raw exception', (tester) async {
    await tester.pumpWidget(_app([topChartProvider.overrideWith((ref) async => throw StateError('boom'))]));
    await tester.pumpAndSettle();

    expect(find.textContaining('boom'), findsNothing);
    expect(find.widgetWithText(FilledButton, 'Try again'), findsOneWidget);
  });

  testWidgets('says plainly when there is no chart yet, rather than showing an empty list', (tester) async {
    final empty = Chart(
      id: _chart.id,
      territory: _chart.territory,
      periodStart: _chart.periodStart,
      periodEnd: _chart.periodEnd,
      generatedAt: _chart.generatedAt,
      methodology: _chart.methodology,
      entries: const [],
    );
    await tester.pumpWidget(_app([topChartProvider.overrideWith((ref) async => empty)]));
    await tester.pumpAndSettle();

    expect(find.textContaining('No chart'), findsOneWidget);
  });

  testWidgets('every track is reachable and labelled for a screen reader', (tester) async {
    final handle = tester.ensureSemantics();
    await tester.pumpWidget(_app([topChartProvider.overrideWith((ref) async => _chart)]));
    await tester.pumpAndSettle();

    expect(find.bySemanticsLabel(RegExp('Kalindula Morning')), findsOneWidget);
    await expectLater(tester, meetsGuideline(androidTapTargetGuideline));
    await expectLater(tester, meetsGuideline(iOSTapTargetGuideline));
    handle.dispose();
  });

  // The palette is hand-picked, so both themes are checked against the real one. Flutter's default theme would
  // prove nothing about the colours this app actually ships.
  for (final dark in [false, true]) {
    final name = dark ? 'dark' : 'light';

    testWidgets('the chart meets contrast guidelines in $name', (tester) async {
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(_app([topChartProvider.overrideWith((ref) async => _chart)], dark: dark));
      await tester.pumpAndSettle();

      await expectLater(tester, meetsGuideline(textContrastGuideline));
      handle.dispose();
    });

    testWidgets('a failure message and its retry meet contrast guidelines in $name', (tester) async {
      final handle = tester.ensureSemantics();
      await tester.pumpWidget(_app([
        topChartProvider.overrideWith((ref) async => throw const ApiFailure(ApiFailureKind.unreachable, 'No connection.')),
      ], dark: dark));
      await tester.pumpAndSettle();

      await expectLater(tester, meetsGuideline(textContrastGuideline));
      handle.dispose();
    });
  }
}
