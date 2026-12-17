import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';

import 'api_failure.dart';
import 'config.dart';

/// The app's single way to reach the API. It talks to the API directly — there is no backend-for-frontend in front
/// of it as there is on web — so it must never assert anything the server trusts the edge for: no territory, no
/// client address. Those are added by the edge and would be stripped anyway.
class ApiClient {
  ApiClient({
    required AppConfig config,
    Dio? dio,
    Future<String?> Function()? accessToken,
    Future<String?> Function()? onUnauthorized,
  })  : _accessToken = accessToken,
        _onUnauthorized = onUnauthorized,
        _dio = (dio ?? Dio())
          ..options = BaseOptions(
            baseUrl: config.apiBaseUrl,
            connectTimeout: connectTimeout,
            receiveTimeout: receiveTimeout,
            sendTimeout: connectTimeout,
            // Errors are turned into ApiFailure below rather than thrown as transport exceptions.
            validateStatus: (_) => true,
            headers: const {'Accept': 'application/json'},
            responseType: ResponseType.json,
          );

  final Dio _dio;

  /// The signed-in token, or null when nobody is signed in. Public endpoints work either way.
  final Future<String?> Function()? _accessToken;

  /// Forces a refresh after the API rejects a token, returning a new one or null if the session is over.
  final Future<String?> Function()? _onUnauthorized;

  /// A stalled network must fail a screen, not hang it.
  static const Duration connectTimeout = Duration(seconds: 10);
  static const Duration receiveTimeout = Duration(seconds: 20);

  @visibleForTesting
  void useTransport(HttpClientAdapter adapter) => _dio.httpClientAdapter = adapter;

  /// GETs a JSON object, or throws [ApiFailure]. [query] values are sent as given; callers pass no territory.
  Future<Map<String, dynamic>> getJson(String path, {Map<String, dynamic>? query}) async {
    var response = await _send(path, query, await _accessToken?.call());

    // The API rejecting a token we believed was good (revoked, rotated, clock skew) is worth exactly one more try
    // with a fresh one. Never more: a token the provider keeps refusing would otherwise loop forever.
    if ((response.statusCode ?? 0) == 401 && _onUnauthorized != null) {
      final refreshed = await _onUnauthorized();
      if (refreshed != null) response = await _send(path, query, refreshed);
    }

    final status = response.statusCode ?? 0;
    if (status < 200 || status >= 300) throw ApiFailure(_kindOf(status), _messageFor(_kindOf(status)));

    final body = response.data;
    if (body is Map<String, dynamic>) return body;
    // Dio hands back a String when the body is not JSON at all.
    throw const ApiFailure(ApiFailureKind.malformed, 'We could not read the response. Try again shortly.');
  }

  /// POSTs a JSON body, or throws [ApiFailure]. [idempotencyKey] makes a retry the same request, not a second one.
  Future<Map<String, dynamic>> postJson(String path, Map<String, dynamic> body, {String? idempotencyKey}) async {
    var response = await _post(path, body, idempotencyKey, await _accessToken?.call());
    if ((response.statusCode ?? 0) == 401 && _onUnauthorized != null) {
      final refreshed = await _onUnauthorized();
      if (refreshed != null) response = await _post(path, body, idempotencyKey, refreshed);
    }

    final status = response.statusCode ?? 0;
    if (status < 200 || status >= 300) throw ApiFailure(_kindOf(status), _messageFor(_kindOf(status)));

    final data = response.data;
    if (data is Map<String, dynamic>) return data;
    if (data == null || (data is String && data.isEmpty)) return const {};
    throw const ApiFailure(ApiFailureKind.malformed, 'We could not read the response. Try again shortly.');
  }

  /// DELETEs, or throws [ApiFailure]. Used where removing something is the whole point, such as signing a device out.
  Future<void> delete(String path, {Map<String, dynamic>? query}) async {
    var response = await _delete(path, query, await _accessToken?.call());
    if ((response.statusCode ?? 0) == 401 && _onUnauthorized != null) {
      final refreshed = await _onUnauthorized();
      if (refreshed != null) response = await _delete(path, query, refreshed);
    }
    final status = response.statusCode ?? 0;
    if (status < 200 || status >= 300) throw ApiFailure(_kindOf(status), _messageFor(_kindOf(status)));
  }

  Future<Response<dynamic>> _delete(String path, Map<String, dynamic>? query, String? token) async {
    try {
      return await _dio.delete<dynamic>(
        path,
        queryParameters: query,
        options: token == null ? null : Options(headers: {'Authorization': 'Bearer $token'}),
      );
    } on DioException catch (error) {
      throw ApiFailure(ApiFailureKind.unreachable, _unreachableMessage(error));
    }
  }

  Future<Response<dynamic>> _post(String path, Map<String, dynamic> body, String? idempotencyKey, String? token) async {
    try {
      return await _dio.post<dynamic>(
        path,
        data: body,
        options: Options(headers: {
          if (token != null) 'Authorization': 'Bearer $token',
          if (idempotencyKey != null) 'Idempotency-Key': idempotencyKey,
          'Content-Type': 'application/json',
        }),
      );
    } on DioException catch (error) {
      throw ApiFailure(ApiFailureKind.unreachable, _unreachableMessage(error));
    }
  }

  Future<Response<dynamic>> _send(String path, Map<String, dynamic>? query, String? token) async {
    try {
      return await _dio.get<dynamic>(
        path,
        queryParameters: query,
        options: token == null ? null : Options(headers: {'Authorization': 'Bearer $token'}),
      );
    } on DioException catch (error) {
      throw ApiFailure(ApiFailureKind.unreachable, _unreachableMessage(error));
    }
  }

  static ApiFailureKind _kindOf(int status) => switch (status) {
        401 => ApiFailureKind.unauthenticated,
        403 => ApiFailureKind.forbidden,
        404 => ApiFailureKind.notFound,
        429 => ApiFailureKind.rateLimited,
        _ => ApiFailureKind.server,
      };

  /// Wording for listeners. The API's own message is deliberately not used: it is written for operators.
  static String _messageFor(ApiFailureKind kind) => switch (kind) {
        ApiFailureKind.unauthenticated => 'Please sign in again to continue.',
        ApiFailureKind.forbidden => "You don't have access to this.",
        ApiFailureKind.notFound => 'That is no longer available.',
        ApiFailureKind.rateLimited => 'Too many requests. Wait a moment and try again.',
        ApiFailureKind.malformed => 'We could not read the response. Try again shortly.',
        ApiFailureKind.unreachable => 'No connection. Check your network and try again.',
        ApiFailureKind.server => 'Something went wrong on our side. Try again shortly.',
      };

  static String _unreachableMessage(DioException error) => switch (error.type) {
        DioExceptionType.connectionTimeout ||
        DioExceptionType.receiveTimeout ||
        DioExceptionType.sendTimeout =>
          'The connection timed out. Try again.',
        _ => _messageFor(ApiFailureKind.unreachable),
      };
}
