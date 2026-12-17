import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';

import '../../../core/api_failure.dart';
import '../../../core/config.dart';
import '../domain/auth_tokens.dart';
import '../domain/pkce.dart';
import 'auth_repository.dart';

/// Talks to the identity provider. Authorization code with PKCE on a public client: there is no client secret here,
/// and none may ever be added — a mobile binary cannot keep one (TDS §7.2).
class OidcClient implements TokenEndpoint {
  OidcClient({required AppConfig config, Dio? dio})
      : _config = config,
        _dio = (dio ?? Dio())
          ..options = BaseOptions(
            connectTimeout: const Duration(seconds: 10),
            receiveTimeout: const Duration(seconds: 20),
            validateStatus: (_) => true,
            contentType: Headers.formUrlEncodedContentType,
          );

  final AppConfig _config;
  final Dio _dio;

  @visibleForTesting
  void useTransport(HttpClientAdapter adapter) => _dio.httpClientAdapter = adapter;

  Uri get _authorizeEndpoint => Uri.parse('${_config.oidcIssuer}/protocol/openid-connect/auth');
  Uri get _tokenEndpoint => Uri.parse('${_config.oidcIssuer}/protocol/openid-connect/token');

  /// Where to send the person to sign in. Only the challenge travels here, never the verifier.
  Uri authorizationUrl({required PkceChallenge pkce, required String redirectUri}) =>
      _authorizeEndpoint.replace(queryParameters: <String, String>{
        'response_type': 'code',
        'client_id': _config.oidcClientId,
        'redirect_uri': redirectUri,
        // offline_access asks for the refresh token that keeps a listener signed in between sessions.
        'scope': 'openid profile email offline_access',
        'state': pkce.state,
        'nonce': pkce.nonce,
        'code_challenge': pkce.challenge,
        'code_challenge_method': pkce.method,
      });

  /// The authorization code from the redirect, or a failure. A response whose `state` is not ours is someone
  /// else's and is refused before anything is exchanged.
  String codeFrom(Uri redirect, {required PkceChallenge pkce}) {
    final params = redirect.queryParameters;
    if (params['state'] != pkce.state) {
      throw const ApiFailure(ApiFailureKind.unauthenticated, 'Sign-in could not be completed. Please try again.');
    }
    if (params['error'] != null) {
      // The provider's own description is for operators; a listener gets wording chosen here.
      throw const ApiFailure(ApiFailureKind.unauthenticated, 'Sign-in was not completed.');
    }
    final code = params['code'];
    if (code == null || code.isEmpty) {
      throw const ApiFailure(ApiFailureKind.unauthenticated, 'Sign-in could not be completed. Please try again.');
    }
    return code;
  }

  Future<AuthTokens> exchange({required String code, required PkceChallenge pkce, required String redirectUri}) =>
      _token({
        'grant_type': 'authorization_code',
        'code': code,
        'redirect_uri': redirectUri,
        'client_id': _config.oidcClientId,
        'code_verifier': pkce.verifier,
      });

  @override
  Future<AuthTokens> refresh(String refreshToken) async {
    final tokens = await _token({
      'grant_type': 'refresh_token',
      'refresh_token': refreshToken,
      'client_id': _config.oidcClientId,
    });
    // Providers that do not rotate refresh tokens omit it; keeping the old one avoids silently ending the session.
    return tokens.withRefreshToken(tokens.refreshToken ?? refreshToken);
  }

  Future<AuthTokens> _token(Map<String, String> form) async {
    final Response<dynamic> response;
    try {
      response = await _dio.postUri<dynamic>(_tokenEndpoint, data: form);
    } on DioException {
      throw const ApiFailure(ApiFailureKind.unreachable, 'No connection. Check your network and try again.');
    }

    final status = response.statusCode ?? 0;
    final body = response.data;
    if (status < 200 || status >= 300) {
      // 400 invalid_grant is the ordinary "this session is over" answer, not a fault to retry.
      throw ApiFailure(
        status >= 500 ? ApiFailureKind.server : ApiFailureKind.unauthenticated,
        status >= 500 ? 'Sign-in is unavailable right now. Try again shortly.' : 'Please sign in again to continue.',
      );
    }
    if (body is! Map<String, dynamic>) {
      throw const ApiFailure(ApiFailureKind.malformed, 'Sign-in could not be completed. Please try again.');
    }

    final accessToken = body['access_token'];
    if (accessToken is! String || accessToken.isEmpty) {
      throw const ApiFailure(ApiFailureKind.malformed, 'Sign-in could not be completed. Please try again.');
    }
    final expiresIn = body['expires_in'];
    final seconds = expiresIn is num ? expiresIn.toInt() : int.tryParse('$expiresIn') ?? 0;
    final refreshToken = body['refresh_token'];
    return AuthTokens(
      accessToken: accessToken,
      refreshToken: refreshToken is String && refreshToken.isNotEmpty ? refreshToken : null,
      // A provider that states no lifetime is treated as already due for refresh rather than trusted indefinitely.
      expiresAt: DateTime.now().toUtc().add(Duration(seconds: seconds)),
    );
  }
}
