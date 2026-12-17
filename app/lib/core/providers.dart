import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../features/auth/presentation/auth_providers.dart';
import 'api_client.dart';
import 'config.dart';

/// Overridden once in main() with the configuration the app was built with; reading it unconfigured is a mistake
/// to catch at startup, not a screen that quietly fails later.
final appConfigProvider = Provider<AppConfig>((ref) => throw UnimplementedError('AppConfig must be provided at startup'));

/// The one API client. It carries the signed-in token when there is one, and asks the session to refresh once if the
/// API rejects it; public endpoints work with no session at all.
final apiClientProvider = Provider<ApiClient>((ref) {
  final auth = ref.watch(authRepositoryProvider);
  return ApiClient(
    config: ref.watch(appConfigProvider),
    accessToken: auth.accessToken,
    onUnauthorized: auth.forceRefresh,
  );
});
