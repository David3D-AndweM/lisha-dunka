import 'dart:convert';

import 'package:dio/dio.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/core/api_failure.dart';
import 'package:lisha_dunka/core/config.dart';
import 'package:lisha_dunka/features/auth/data/oidc_client.dart';
import 'package:lisha_dunka/features/auth/domain/auth_tokens.dart';
import 'package:lisha_dunka/features/auth/domain/pkce.dart';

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

/// The form Dio was asked to send. It reaches the adapter as a map, before the encoder turns it into a body.
Map<String, String> _form(RequestOptions options) {
  final data = options.data;
  if (data is Map) return data.map((key, value) => MapEntry('$key', '$value'));
  return Uri.splitQueryString(data as String);
}

ResponseBody _json(Object body, {int status = 200}) =>
    ResponseBody.fromString(jsonEncode(body), status, headers: {Headers.contentTypeHeader: [Headers.jsonContentType]});

final _config = AppConfig.from(
  apiBaseUrl: 'https://api.test',
  oidcIssuer: 'https://id.test/realms/lisha',
  oidcClientId: 'lisha-app',
);

const _redirect = 'com.lishadunka.app://auth';

void main() {
  group('authorization request', () {
    test('asks for a code with PKCE and no client secret', () {
      final pkce = PkceChallenge.generate();
      final url = OidcClient(config: _config).authorizationUrl(pkce: pkce, redirectUri: _redirect);
      final query = url.queryParameters;

      expect(url.origin + url.path, 'https://id.test/realms/lisha/protocol/openid-connect/auth');
      expect(query['response_type'], 'code');
      expect(query['client_id'], 'lisha-app');
      expect(query['redirect_uri'], _redirect);
      expect(query['code_challenge'], pkce.challenge);
      expect(query['code_challenge_method'], 'S256');
      expect(query['state'], pkce.state);
      expect(query['nonce'], pkce.nonce);
      expect(query.keys, isNot(contains('client_secret')));
      expect(query['scope'], contains('openid'));
      // The refresh token is what keeps a listener signed in between sessions.
      expect(query['scope'], contains('offline_access'));
    });

    test('never carries the verifier itself: only its hash may travel to the browser', () {
      final pkce = PkceChallenge.generate();
      final url = OidcClient(config: _config).authorizationUrl(pkce: pkce, redirectUri: _redirect);
      expect(url.toString(), isNot(contains(pkce.verifier)));
    });
  });

  group('redirect handling', () {
    final pkce = PkceChallenge.generate();
    final client = OidcClient(config: _config);

    test('refuses a redirect whose state is not the one we sent (CSRF)', () {
      expect(
        () => client.codeFrom(Uri.parse('$_redirect?code=abc&state=somebody-elses'), pkce: pkce),
        throwsA(isA<ApiFailure>()),
      );
    });

    test('refuses a redirect with no state at all', () {
      expect(() => client.codeFrom(Uri.parse('$_redirect?code=abc'), pkce: pkce), throwsA(isA<ApiFailure>()));
    });

    test('reports the provider refusing, without showing its raw text to a listener', () {
      try {
        client.codeFrom(Uri.parse('$_redirect?error=access_denied&error_description=User+said+no&state=${pkce.state}'), pkce: pkce);
        fail('expected a failure');
      } on ApiFailure catch (failure) {
        expect(failure.kind, ApiFailureKind.unauthenticated);
        expect(failure.message, isNot(contains('User said no')));
      }
    });

    test('accepts the code when the state matches', () {
      expect(client.codeFrom(Uri.parse('$_redirect?code=the-code&state=${pkce.state}'), pkce: pkce), 'the-code');
    });
  });

  group('token exchange', () {
    test('sends the verifier and no client secret, and reads the tokens', () async {
      final pkce = PkceChallenge.generate();
      final transport = _FakeTransport(
        (_) => _json({'access_token': 'at', 'refresh_token': 'rt', 'expires_in': 300, 'token_type': 'Bearer'}),
      );
      final client = OidcClient(config: _config)..useTransport(transport);

      final tokens = await client.exchange(code: 'the-code', pkce: pkce, redirectUri: _redirect);

      final body = _form(transport.seen.single);
      expect(transport.seen.single.uri.path, endsWith('/protocol/openid-connect/token'));
      expect(body['grant_type'], 'authorization_code');
      expect(body['code_verifier'], pkce.verifier);
      expect(body['client_id'], 'lisha-app');
      expect(body.keys, isNot(contains('client_secret')));
      expect(tokens.accessToken, 'at');
      expect(tokens.refreshToken, 'rt');
      expect(tokens.expiresAt.isAfter(DateTime.now().toUtc()), isTrue);
    });

    test('a provider that answers without an access token is a failure, not an empty session', () async {
      final client = OidcClient(config: _config)..useTransport(_FakeTransport((_) => _json({'refresh_token': 'rt'})));
      await expectLater(
        client.exchange(code: 'c', pkce: PkceChallenge.generate(), redirectUri: _redirect),
        throwsA(isA<ApiFailure>()),
      );
    });

    test('refreshes with the refresh token and keeps the old one if none comes back', () async {
      final transport = _FakeTransport((_) => _json({'access_token': 'new', 'expires_in': 300}));
      final client = OidcClient(config: _config)..useTransport(transport);

      final tokens = await client.refresh('old-refresh');

      final body = _form(transport.seen.single);
      expect(body['grant_type'], 'refresh_token');
      expect(body['refresh_token'], 'old-refresh');
      expect(tokens.accessToken, 'new');
      expect(tokens.refreshToken, 'old-refresh', reason: 'a provider that does not rotate must not leave us without one');
    });

    test('a refused refresh is reported as needing sign-in, not as a server fault', () async {
      final client = OidcClient(config: _config)
        ..useTransport(_FakeTransport((_) => _json({'error': 'invalid_grant'}, status: 400)));
      await expectLater(
        client.refresh('expired'),
        throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.unauthenticated)),
      );
    });
  });

  _idTokenIsNotTrusted();
}

void _idTokenIsNotTrusted() {
  group('the ID token is deliberately not kept', () {
    test('a provider sending one changes nothing: this app never reads identity from a claim it has not verified', () async {
      final transport = _FakeTransport(
        (_) => _json({
          'access_token': 'at',
          'refresh_token': 'rt',
          'expires_in': 300,
          // A real provider returns this; validating it needs the signing keys, which this app does not fetch.
          'id_token': 'eyJhbGciOiJub25lIn0.eyJzdWIiOiJhdHRhY2tlciIsIm5hbWUiOiJBZG1pbiJ9.',
        }),
      );
      final client = OidcClient(config: _config)..useTransport(transport);

      final tokens = await client.exchange(code: 'c', pkce: PkceChallenge.generate(), redirectUri: _redirect);

      // Nothing on the session can carry a claim, so no screen can start believing one by accident. Who the
      // listener is comes from the API, which validates the access token itself.
      expect(tokens.toString(), isNot(contains('attacker')));
      expect(tokens.accessToken, 'at');
      expect(
        AuthTokens.fieldsKeptOnDevice,
        unorderedEquals(<String>['accessToken', 'refreshToken', 'expiresAt']),
        reason: 'adding id_token here means nonce and signature validation must land in the same change',
      );
    });
  });
}
