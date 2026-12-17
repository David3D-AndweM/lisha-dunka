import 'package:meta/meta.dart';

/// What a signed-in session consists of. Never logged and never printed: [toString] names no token.
@immutable
class AuthTokens {
  const AuthTokens({required this.accessToken, required this.refreshToken, required this.expiresAt});

  final String accessToken;
  final String? refreshToken;
  final DateTime expiresAt;

  /// What a session keeps on the device — and nothing else.
  ///
  /// The ID token is deliberately absent. Validating one needs the provider's signing keys, its issuer and audience,
  /// and the `nonce` from the request that produced it; none of that is done here, so an unverified claim must never
  /// be within reach of a screen. Who the listener is comes from the API, which validates the access token itself.
  /// Adding a field here means that validation (nonce included) has to land in the same change.
  static const List<String> fieldsKeptOnDevice = ['accessToken', 'refreshToken', 'expiresAt'];

  /// Treated as expired slightly early, so a call is not sent with a token that dies in flight.
  static const Duration expiryMargin = Duration(seconds: 30);

  bool isUsableAt(DateTime now) => now.toUtc().isBefore(expiresAt.subtract(expiryMargin));

  bool get canRefresh => (refreshToken ?? '').isNotEmpty;

  AuthTokens withRefreshToken(String? token) =>
      AuthTokens(accessToken: accessToken, refreshToken: token ?? refreshToken, expiresAt: expiresAt);

  @override
  String toString() => 'AuthTokens(expiresAt: $expiresAt, refreshable: $canRefresh)';
}
