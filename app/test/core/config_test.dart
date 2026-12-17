import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/core/config.dart';

void main() {
  group('AppConfig', () {
    test('refuses a build with no API base URL rather than guessing one', () {
      expect(() => AppConfig.from(apiBaseUrl: '', oidcIssuer: 'https://id.test', oidcClientId: 'app'), throwsA(isA<ArgumentError>()));
    });

    test('refuses plain http, because tokens and playback grants would travel in the clear', () {
      expect(
        () => AppConfig.from(apiBaseUrl: 'http://api.test', oidcIssuer: 'https://id.test', oidcClientId: 'app'),
        throwsA(isA<ArgumentError>()),
      );
      expect(
        () => AppConfig.from(apiBaseUrl: 'https://api.test', oidcIssuer: 'http://id.test', oidcClientId: 'app'),
        throwsA(isA<ArgumentError>()),
      );
    });

    test('accepts a complete https configuration and keeps no trailing slash', () {
      final config = AppConfig.from(apiBaseUrl: 'https://api.test/', oidcIssuer: 'https://id.test', oidcClientId: 'app');
      expect(config.apiBaseUrl, 'https://api.test');
      expect(config.oidcClientId, 'app');
    });

    test('has no client secret at all: a mobile binary cannot keep one (TDS 7.2)', () {
      final fields = AppConfig.from(apiBaseUrl: 'https://api.test', oidcIssuer: 'https://id.test', oidcClientId: 'app').toString();
      expect(fields.toLowerCase(), isNot(contains('secret')));
    });
  });
}
