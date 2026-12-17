import 'dart:convert';
import 'dart:math';

import 'package:crypto/crypto.dart';
import 'package:meta/meta.dart';

/// A PKCE challenge plus the one-time `state` and `nonce` for an authorization request (RFC 7636).
///
/// This app is a public OIDC client: it holds no secret, so proof of possession is the only thing linking the code
/// that comes back to the request that started it. The verifier therefore never leaves the device until the token
/// call, and a fresh one is generated for every attempt.
@immutable
class PkceChallenge {
  const PkceChallenge._({required this.verifier, required this.challenge, required this.state, required this.nonce});

  final String verifier;
  final String challenge;

  /// Tied to the redirect: a response carrying a different value is someone else's, and is refused.
  final String state;

  /// Echoed in the ID token, so a replayed token from another sign-in cannot be accepted.
  final String nonce;

  String get method => 'S256';

  /// 96 bytes gives a 128-character verifier, the longest the spec allows.
  static const int _verifierBytes = 96;
  static const int _opaqueBytes = 32;
  static final Random _random = Random.secure();

  factory PkceChallenge.generate() {
    final verifier = _urlSafe(_bytes(_verifierBytes));
    return PkceChallenge._(
      verifier: verifier,
      challenge: _urlSafe(sha256.convert(ascii.encode(verifier)).bytes),
      state: _urlSafe(_bytes(_opaqueBytes)),
      nonce: _urlSafe(_bytes(_opaqueBytes)),
    );
  }

  static List<int> _bytes(int count) => List<int>.generate(count, (_) => _random.nextInt(256));

  /// base64url without padding: the unreserved characters RFC 7636 permits.
  static String _urlSafe(List<int> bytes) => base64Url.encode(bytes).replaceAll('=', '');
}
