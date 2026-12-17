import 'package:flutter_test/flutter_test.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:lisha_dunka/core/config.dart';
import 'package:lisha_dunka/core/misconfigured_app.dart';
import 'package:lisha_dunka/core/providers.dart';
import 'package:lisha_dunka/features/discovery/presentation/chart_providers.dart';

void main() {
  test('the config provider refuses to guess: it must be supplied at startup', () {
    final container = ProviderContainer();
    addTearDown(container.dispose);
    expect(() => container.read(appConfigProvider), throwsA(isA<UnimplementedError>()));
  });

  test('a configured container builds the API client and repository without reaching the network', () {
    final container = ProviderContainer(
      overrides: [
        appConfigProvider.overrideWithValue(
          AppConfig.from(apiBaseUrl: 'https://api.test', oidcIssuer: 'https://id.test', oidcClientId: 'app'),
        ),
      ],
    );
    addTearDown(container.dispose);
    expect(container.read(chartRepositoryProvider), isNotNull);
    expect(container.read(chartTerritoryProvider), 'ZM');
  });

  testWidgets('a build missing its configuration says so instead of starting a broken app', (tester) async {
    // This is what main() runs when a --dart-define is absent; a listener must never meet a screen that cannot work.
    await tester.pumpWidget(const MisconfiguredApp(problem: 'LISHA_API_BASE_URL is required; pass it with --dart-define'));
    await tester.pumpAndSettle();

    expect(find.text('This build is not configured'), findsOneWidget);
    expect(find.textContaining('LISHA_API_BASE_URL'), findsOneWidget, reason: 'the operator needs to know which value is missing');
  });

  testWidgets('the misconfigured screen is readable, not a flash of unstyled text', (tester) async {
    final handle = tester.ensureSemantics();
    await tester.pumpWidget(const MisconfiguredApp(problem: 'LISHA_OIDC_ISSUER must be an https URL'));
    await tester.pumpAndSettle();

    await expectLater(tester, meetsGuideline(textContrastGuideline));
    handle.dispose();
  });
}
