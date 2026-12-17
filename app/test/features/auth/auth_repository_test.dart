import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/core/api_failure.dart';
import 'package:lisha_dunka/features/auth/data/auth_repository.dart';
import 'package:lisha_dunka/features/auth/data/token_store.dart';
import 'package:lisha_dunka/features/auth/domain/auth_tokens.dart';
import 'package:lisha_dunka/features/auth/domain/pkce.dart';

/// Stands in for the Keychain / EncryptedSharedPreferences.
class _MemoryTokenStore implements TokenStore {
  _MemoryTokenStore([this._tokens]);

  AuthTokens? _tokens;
  int writes = 0;
  int clears = 0;

  @override
  Future<AuthTokens?> read() async => _tokens;

  @override
  Future<void> write(AuthTokens tokens) async {
    _tokens = tokens;
    writes++;
  }

  @override
  Future<void> clear() async {
    _tokens = null;
    clears++;
  }
}

class _FakeOidc implements TokenEndpoint {
  _FakeOidc({this.onRefresh});
  final Future<AuthTokens> Function(String refreshToken)? onRefresh;
  int refreshes = 0;

  @override
  Future<AuthTokens> refresh(String refreshToken) {
    refreshes++;
    final handler = onRefresh;
    if (handler == null) throw StateError('no refresh configured');
    return handler(refreshToken);
  }
}

AuthTokens _tokens({required Duration validFor, String access = 'at', String? refresh = 'rt'}) => AuthTokens(
      accessToken: access,
      refreshToken: refresh,
      expiresAt: DateTime.now().toUtc().add(validFor),
    );

void main() {
  group('restoring a session', () {
    test('a stored token that is still good is used without touching the network', () async {
      final store = _MemoryTokenStore(_tokens(validFor: const Duration(minutes: 10)));
      final oidc = _FakeOidc();
      final auth = AuthRepository(tokens: oidc, store: store);

      expect(await auth.accessToken(), 'at');
      expect(oidc.refreshes, 0);
    });

    test('an expired token is refreshed once and the new one is stored', () async {
      final store = _MemoryTokenStore(_tokens(validFor: const Duration(seconds: -1)));
      final oidc = _FakeOidc(onRefresh: (_) async => _tokens(validFor: const Duration(minutes: 10), access: 'fresh'));
      final auth = AuthRepository(tokens: oidc, store: store);

      expect(await auth.accessToken(), 'fresh');
      expect(oidc.refreshes, 1);
      expect((await store.read())!.accessToken, 'fresh');
    });

    test('concurrent callers share one refresh instead of each starting their own', () async {
      final store = _MemoryTokenStore(_tokens(validFor: const Duration(seconds: -1)));
      final oidc = _FakeOidc(
        onRefresh: (_) => Future.delayed(const Duration(milliseconds: 20), () => _tokens(validFor: const Duration(minutes: 10), access: 'fresh')),
      );
      final auth = AuthRepository(tokens: oidc, store: store);

      final results = await Future.wait([auth.accessToken(), auth.accessToken(), auth.accessToken()]);

      expect(results, ['fresh', 'fresh', 'fresh']);
      expect(oidc.refreshes, 1, reason: 'three screens opening at once must not spend three refresh tokens');
    });

    test('a refresh the provider refuses ends the session and clears what was stored', () async {
      final store = _MemoryTokenStore(_tokens(validFor: const Duration(seconds: -1)));
      final oidc = _FakeOidc(
        onRefresh: (_) async => throw const ApiFailure(ApiFailureKind.unauthenticated, 'Please sign in again to continue.'),
      );
      final auth = AuthRepository(tokens: oidc, store: store);

      expect(await auth.accessToken(), isNull);
      expect(await store.read(), isNull);
      expect(store.clears, 1);
    });

    test('a refresh that fails because the network is down keeps the session for later', () async {
      final store = _MemoryTokenStore(_tokens(validFor: const Duration(seconds: -1)));
      final oidc = _FakeOidc(onRefresh: (_) async => throw const ApiFailure(ApiFailureKind.unreachable, 'No connection.'));
      final auth = AuthRepository(tokens: oidc, store: store);

      await expectLater(auth.accessToken(), throwsA(isA<ApiFailure>()));
      expect(await store.read(), isNotNull, reason: 'a flight-mode moment must not sign a listener out');
    });

    test('an expired token with nothing to refresh with is simply signed out', () async {
      final store = _MemoryTokenStore(_tokens(validFor: const Duration(seconds: -1), refresh: null));
      final auth = AuthRepository(tokens: _FakeOidc(), store: store);

      expect(await auth.accessToken(), isNull);
      expect(await store.read(), isNull);
    });

    test('no stored session means signed out, not an error', () async {
      expect(await AuthRepository(tokens: _FakeOidc(), store: _MemoryTokenStore()).accessToken(), isNull);
    });
  });

  group('signing out', () {
    test('forgets the tokens so the next start is anonymous', () async {
      final store = _MemoryTokenStore(_tokens(validFor: const Duration(minutes: 10)));
      final auth = AuthRepository(tokens: _FakeOidc(), store: store);

      await auth.signOut();

      expect(await store.read(), isNull);
      expect(await auth.accessToken(), isNull);
    });
  });

  group('completing a sign-in', () {
    test('stores what the exchange returned', () async {
      final store = _MemoryTokenStore();
      final auth = AuthRepository(tokens: _FakeOidc(), store: store);

      await auth.completeSignIn(_tokens(validFor: const Duration(minutes: 10), access: 'new'));

      expect((await store.read())!.accessToken, 'new');
      expect(await auth.accessToken(), 'new');
    });
  });

  group('PKCE is not reused', () {
    test('each sign-in attempt gets its own challenge', () {
      expect(PkceChallenge.generate().verifier, isNot(PkceChallenge.generate().verifier));
    });
  });
}
