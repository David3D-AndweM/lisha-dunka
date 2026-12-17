import 'dart:async';

import '../../../core/api_failure.dart';
import '../domain/auth_tokens.dart';
import 'token_store.dart';

/// The part of the identity provider this repository needs, so tests do not need a network.
abstract interface class TokenEndpoint {
  Future<AuthTokens> refresh(String refreshToken);
}

/// Owns the signed-in session: what is stored, when it is refreshed, and when it ends.
///
/// Refreshing is deliberately shared between callers. Several screens can open at once, and a refresh token is
/// often single-use: three concurrent refreshes would spend it twice and sign the listener out.
class AuthRepository {
  AuthRepository({required TokenEndpoint tokens, required TokenStore store})
      : _tokens = tokens,
        _store = store;

  final TokenEndpoint _tokens;
  final TokenStore _store;

  Future<AuthTokens?>? _inFlight;

  /// A usable access token, or null when nobody is signed in. Throws only when the session might still be good but
  /// could not be confirmed — a network failure must not sign anyone out.
  Future<String?> accessToken() async {
    final stored = await _store.read();
    if (stored == null) return null;
    if (stored.isUsableAt(DateTime.now())) return stored.accessToken;
    if (!stored.canRefresh) {
      await _store.clear();
      return null;
    }
    final refreshed = await (_inFlight ??= _refresh(stored).whenComplete(() => _inFlight = null));
    return refreshed?.accessToken;
  }

  Future<AuthTokens?> _refresh(AuthTokens stored) async {
    try {
      final refreshed = await _tokens.refresh(stored.refreshToken!);
      await _store.write(refreshed);
      return refreshed;
    } on ApiFailure catch (failure) {
      // The provider saying no ends the session; not being able to ask does not.
      if (failure.kind == ApiFailureKind.unauthenticated || failure.kind == ApiFailureKind.forbidden) {
        await _store.clear();
        return null;
      }
      rethrow;
    }
  }

  /// Called when the API rejected a token this app believed was good. Returns a new one, or null if the session is
  /// over. The stored token is cleared first so the shared refresh below cannot hand back the rejected one.
  Future<String?> forceRefresh() async {
    final stored = await _store.read();
    if (stored == null || !stored.canRefresh) {
      await _store.clear();
      return null;
    }
    final refreshed = await (_inFlight ??= _refresh(stored).whenComplete(() => _inFlight = null));
    return refreshed?.accessToken;
  }

  Future<void> completeSignIn(AuthTokens tokens) => _store.write(tokens);

  Future<void> signOut() => _store.clear();

  Future<bool> get isSignedIn async => (await _store.read()) != null;
}
