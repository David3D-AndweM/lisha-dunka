import 'package:meta/meta.dart';

/// Build-time configuration, supplied with `--dart-define`. There is deliberately no client secret: a mobile binary
/// cannot keep one, so sign-in uses authorization code with PKCE on a public client (TDS §7.2).
@immutable
class AppConfig {
  const AppConfig._({required this.apiBaseUrl, required this.oidcIssuer, required this.oidcClientId});

  /// The API origin, e.g. `https://api.lishadunka.example`. The app calls the API directly; the trusted edge in
  /// front of it supplies the viewer's territory, so this app never sends one.
  final String apiBaseUrl;
  final String oidcIssuer;
  final String oidcClientId;

  static const _apiBaseUrl = String.fromEnvironment('LISHA_API_BASE_URL');
  static const _oidcIssuer = String.fromEnvironment('LISHA_OIDC_ISSUER');
  static const _oidcClientId = String.fromEnvironment('LISHA_OIDC_CLIENT_ID');

  /// Reads the values this build was compiled with. Throws if any is missing or insecure.
  factory AppConfig.fromEnvironment() =>
      AppConfig.from(apiBaseUrl: _apiBaseUrl, oidcIssuer: _oidcIssuer, oidcClientId: _oidcClientId);

  factory AppConfig.from({required String apiBaseUrl, required String oidcIssuer, required String oidcClientId}) {
    final api = _requireHttps(apiBaseUrl, 'LISHA_API_BASE_URL');
    final issuer = _requireHttps(oidcIssuer, 'LISHA_OIDC_ISSUER');
    if (oidcClientId.trim().isEmpty) throw ArgumentError.value(oidcClientId, 'LISHA_OIDC_CLIENT_ID', 'is required');
    return AppConfig._(apiBaseUrl: api, oidcIssuer: issuer, oidcClientId: oidcClientId.trim());
  }

  /// Tokens and playback grants travel on these URLs, so a build pointed at plain http is refused outright.
  static String _requireHttps(String value, String name) {
    final trimmed = value.trim();
    if (trimmed.isEmpty) throw ArgumentError.value(value, name, 'is required; pass it with --dart-define');
    final uri = Uri.tryParse(trimmed);
    if (uri == null || uri.scheme != 'https' || uri.host.isEmpty) {
      throw ArgumentError.value(value, name, 'must be an https URL');
    }
    return trimmed.endsWith('/') ? trimmed.substring(0, trimmed.length - 1) : trimmed;
  }

  @override
  String toString() => 'AppConfig(apiBaseUrl: $apiBaseUrl, oidcIssuer: $oidcIssuer, oidcClientId: $oidcClientId)';
}
