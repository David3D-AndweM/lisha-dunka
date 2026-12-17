import 'dart:convert';

import 'package:flutter_secure_storage/flutter_secure_storage.dart';

import '../domain/auth_tokens.dart';

/// Where a session is kept between app starts.
abstract interface class TokenStore {
  Future<AuthTokens?> read();
  Future<void> write(AuthTokens tokens);
  Future<void> clear();
}

/// The platform's own secure store: the Keychain on iOS, EncryptedSharedPreferences on Android. Tokens are never
/// written to ordinary preferences, a file, or a log.
class SecureTokenStore implements TokenStore {
  const SecureTokenStore([this._storage = const FlutterSecureStorage(
    aOptions: AndroidOptions(encryptedSharedPreferences: true),
    iOptions: IOSOptions(accessibility: KeychainAccessibility.first_unlock_this_device),
  )]);

  final FlutterSecureStorage _storage;

  static const _key = 'lisha.session.v1';

  @override
  Future<AuthTokens?> read() async {
    final stored = await _storage.read(key: _key);
    if (stored == null) return null;
    try {
      final json = jsonDecode(stored);
      if (json is! Map<String, dynamic>) return null;
      final accessToken = json['accessToken'];
      final expiresAt = DateTime.tryParse('${json['expiresAt']}');
      if (accessToken is! String || accessToken.isEmpty || expiresAt == null) return null;
      final refreshToken = json['refreshToken'];
      return AuthTokens(
        accessToken: accessToken,
        refreshToken: refreshToken is String && refreshToken.isNotEmpty ? refreshToken : null,
        expiresAt: expiresAt.toUtc(),
      );
    } on FormatException {
      // Unreadable storage means no session, never a crash on startup.
      return null;
    }
  }

  @override
  Future<void> write(AuthTokens tokens) => _storage.write(
        key: _key,
        value: jsonEncode({
          'accessToken': tokens.accessToken,
          'refreshToken': tokens.refreshToken,
          'expiresAt': tokens.expiresAt.toUtc().toIso8601String(),
        }),
      );

  @override
  Future<void> clear() => _storage.delete(key: _key);
}
