import 'package:meta/meta.dart';

/// Why a call failed, in terms a screen can act on. The API's own error text is never carried here: it is written
/// for operators and may name internal details, so listeners get wording chosen by this app.
enum ApiFailureKind {
  /// The API could not be reached at all (no network, DNS, TLS, timeout).
  unreachable,

  /// The API answered, but refused: 5xx or an unexpected status.
  server,

  /// Nothing exists at that address.
  notFound,

  /// Sign-in is needed, or the session has ended.
  unauthenticated,

  /// Signed in, but not allowed.
  forbidden,

  /// Too many requests.
  rateLimited,

  /// The answer was not the shape the contract documents.
  malformed,
}

@immutable
class ApiFailure implements Exception {
  const ApiFailure(this.kind, this.message);

  final ApiFailureKind kind;

  /// Safe to show a listener.
  final String message;

  @override
  String toString() => 'ApiFailure(${kind.name}: $message)';
}
