import 'dart:convert';

import 'package:dio/dio.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/core/api_client.dart';
import 'package:lisha_dunka/core/api_failure.dart';
import 'package:lisha_dunka/core/config.dart';

/// Answers requests without a network, and records what the app sent.
class _FakeTransport implements HttpClientAdapter {
  _FakeTransport(this.respond);
  final ResponseBody Function(RequestOptions options) respond;
  final List<RequestOptions> seen = [];

  @override
  Future<ResponseBody> fetch(RequestOptions options, Stream<List<int>>? requestStream, Future<void>? cancelFuture) async {
    seen.add(options);
    return respond(options);
  }

  @override
  void close({bool force = false}) {}
}

ResponseBody _json(Object body, {int status = 200}) =>
    ResponseBody.fromString(jsonEncode(body), status, headers: {Headers.contentTypeHeader: [Headers.jsonContentType]});

final _config = AppConfig.from(apiBaseUrl: 'https://api.test', oidcIssuer: 'https://id.test', oidcClientId: 'app');

void main() {
  group('ApiClient', () {
    test('calls the API directly under the configured origin', () async {
      final transport = _FakeTransport((_) => _json({'ok': true}));
      final api = ApiClient(config: _config)..useTransport(transport);

      await api.getJson('/api/v1/charts/ZM/top');

      expect(transport.seen.single.uri.toString(), 'https://api.test/api/v1/charts/ZM/top');
    });

    test('never sends a territory: the trusted edge decides it, not the handset (TDS 7.1)', () async {
      final transport = _FakeTransport((_) => _json({'ok': true}));
      final api = ApiClient(config: _config)..useTransport(transport);

      await api.getJson('/api/v1/charts/ZM/top');

      final headers = transport.seen.single.headers.keys.map((k) => k.toLowerCase());
      expect(headers.where((h) => h.startsWith('x-lisha-')), isEmpty);
    });

    test('sets timeouts, so a stalled network fails instead of hanging a screen forever', () async {
      expect(ApiClient.connectTimeout, lessThanOrEqualTo(const Duration(seconds: 15)));
      expect(ApiClient.receiveTimeout, lessThanOrEqualTo(const Duration(seconds: 30)));
      expect(ApiClient.connectTimeout.inMilliseconds, greaterThan(0));

      // And they are actually applied to the requests the app makes, not just declared.
      final transport = _FakeTransport((_) => _json({'ok': true}));
      final api = ApiClient(config: _config)..useTransport(transport);
      await api.getJson('/x');
      expect(transport.seen.single.connectTimeout, ApiClient.connectTimeout);
      expect(transport.seen.single.receiveTimeout, ApiClient.receiveTimeout);
    });

    test('reports a missing resource as not found, not as a generic failure', () async {
      final api = ApiClient(config: _config)..useTransport(_FakeTransport((_) => _json({'code': 'NOT_FOUND'}, status: 404)));
      await expectLater(api.getJson('/api/v1/charts/XX/top'), throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.notFound)));
    });

    test('reports the API being unreachable separately from the API refusing', () async {
      final offline = ApiClient(config: _config)
        ..useTransport(_FakeTransport((options) => throw DioException.connectionError(requestOptions: options, reason: 'offline')));
      await expectLater(offline.getJson('/x'), throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.unreachable)));

      final broken = ApiClient(config: _config)..useTransport(_FakeTransport((_) => _json({'code': 'INTERNAL'}, status: 500)));
      await expectLater(broken.getJson('/x'), throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.server)));
    });

    test('a body that is not the JSON object we expect is a failure, not a crash', () async {
      final api = ApiClient(config: _config)..useTransport(_FakeTransport((_) => ResponseBody.fromString('not json', 200)));
      await expectLater(api.getJson('/x'), throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.malformed)));
    });

    test('never carries the API error body into the message shown to a listener', () async {
      final api = ApiClient(config: _config)
        ..useTransport(_FakeTransport((_) => _json({'code': 'INTERNAL', 'message': 'ORA-00942 table or view does not exist'}, status: 500)));
      try {
        await api.getJson('/x');
        fail('expected a failure');
      } on ApiFailure catch (failure) {
        expect(failure.message, isNot(contains('ORA-00942')));
        expect(failure.message, isNotEmpty);
      }
    });
  });

  _authenticated();
}

/// Signed-in behaviour: the bearer token, and what happens when the API rejects it.
void _authenticated() {
  group('ApiClient when signed in', () {
    test('sends the access token as a bearer', () async {
      final transport = _FakeTransport((_) => _json({'ok': true}));
      final api = ApiClient(config: _config, accessToken: () async => 'the-token')..useTransport(transport);

      await api.getJson('/api/v1/me/library');

      expect(transport.seen.single.headers['Authorization'], 'Bearer the-token');
    });

    test('sends no Authorization header at all when signed out', () async {
      final transport = _FakeTransport((_) => _json({'ok': true}));
      final api = ApiClient(config: _config, accessToken: () async => null)..useTransport(transport);

      await api.getJson('/api/v1/charts/ZM/top');

      expect(transport.seen.single.headers.containsKey('Authorization'), isFalse);
    });

    test('a token the API rejects is refreshed once and the call retried', () async {
      var refreshes = 0;
      final transport = _FakeTransport((options) {
        final sent = options.headers['Authorization'];
        return sent == 'Bearer fresh' ? _json({'ok': true}) : _json({'code': 'UNAUTHENTICATED'}, status: 401);
      });
      final api = ApiClient(
        config: _config,
        accessToken: () async => refreshes == 0 ? 'stale' : 'fresh',
        onUnauthorized: () async {
          refreshes++;
          return 'fresh';
        },
      )..useTransport(transport);

      await api.getJson('/api/v1/me/library');

      expect(refreshes, 1);
      expect(transport.seen, hasLength(2), reason: 'one rejected call, one retry');
    });

    test('never retries more than once, so a rejected token cannot loop', () async {
      var refreshes = 0;
      final transport = _FakeTransport((_) => _json({'code': 'UNAUTHENTICATED'}, status: 401));
      final api = ApiClient(
        config: _config,
        accessToken: () async => 'stale',
        onUnauthorized: () async {
          refreshes++;
          return 'still-stale';
        },
      )..useTransport(transport);

      await expectLater(
        api.getJson('/x'),
        throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.unauthenticated)),
      );
      expect(refreshes, 1);
      expect(transport.seen, hasLength(2));
    });

    test('a session that cannot be refreshed reports sign-in needed without retrying', () async {
      final transport = _FakeTransport((_) => _json({'code': 'UNAUTHENTICATED'}, status: 401));
      final api = ApiClient(config: _config, accessToken: () async => 'stale', onUnauthorized: () async => null)
        ..useTransport(transport);

      await expectLater(
        api.getJson('/x'),
        throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.unauthenticated)),
      );
      expect(transport.seen, hasLength(1), reason: 'there was nothing to retry with');
    });

    test('a forbidden answer is never retried: a different token would not help', () async {
      var refreshes = 0;
      final transport = _FakeTransport((_) => _json({'code': 'FORBIDDEN'}, status: 403));
      final api = ApiClient(
        config: _config,
        accessToken: () async => 'good',
        onUnauthorized: () async {
          refreshes++;
          return 'other';
        },
      )..useTransport(transport);

      await expectLater(api.getJson('/x'), throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.forbidden)));
      expect(refreshes, 0);
    });
  });
}
