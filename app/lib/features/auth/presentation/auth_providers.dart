import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/providers.dart';
import '../data/auth_repository.dart';
import '../data/oidc_client.dart';
import '../data/token_store.dart';

final tokenStoreProvider = Provider<TokenStore>((ref) => const SecureTokenStore());

final oidcClientProvider = Provider<OidcClient>((ref) => OidcClient(config: ref.watch(appConfigProvider)));

final authRepositoryProvider = Provider<AuthRepository>(
  (ref) => AuthRepository(tokens: ref.watch(oidcClientProvider), store: ref.watch(tokenStoreProvider)),
);

/// Whether anyone is signed in. Public screens work either way; this only decides what the app may ask for.
final isSignedInProvider = FutureProvider<bool>((ref) => ref.watch(authRepositoryProvider).isSignedIn);
