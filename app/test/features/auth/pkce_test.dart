import 'dart:convert';

import 'package:crypto/crypto.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/features/auth/domain/pkce.dart';

void main() {
  group('PkceChallenge', () {
    test('uses S256, never plain: a verifier sent in the clear defeats the point', () {
      expect(PkceChallenge.generate().method, 'S256');
    });

    test('the challenge is the SHA-256 of the verifier, base64url without padding (RFC 7636)', () {
      final pkce = PkceChallenge.generate();
      final expected = base64Url.encode(sha256.convert(ascii.encode(pkce.verifier)).bytes).replaceAll('=', '');
      expect(pkce.challenge, expected);
      expect(pkce.challenge, isNot(contains('=')));
    });

    test('the verifier is long enough to resist guessing and within the spec (43-128 characters)', () {
      final pkce = PkceChallenge.generate();
      expect(pkce.verifier.length, greaterThanOrEqualTo(43));
      expect(pkce.verifier.length, lessThanOrEqualTo(128));
    });

    test('the verifier uses only the unreserved characters the spec allows', () {
      expect(RegExp(r'^[A-Za-z0-9\-._~]+$').hasMatch(PkceChallenge.generate().verifier), isTrue);
    });

    test('every challenge is different: a reused verifier would let an intercepted code be redeemed', () {
      final verifiers = List.generate(50, (_) => PkceChallenge.generate().verifier).toSet();
      expect(verifiers, hasLength(50));
    });

    test('state and nonce are random too, and not the same value', () {
      final pkce = PkceChallenge.generate();
      expect(pkce.state.length, greaterThanOrEqualTo(32));
      expect(pkce.nonce.length, greaterThanOrEqualTo(32));
      expect(pkce.state, isNot(pkce.nonce));
      expect(List.generate(50, (_) => PkceChallenge.generate().state).toSet(), hasLength(50));
    });
  });
}
