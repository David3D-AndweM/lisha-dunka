import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/providers.dart';
import '../data/playback_repository.dart';

final playbackRepositoryProvider = Provider<PlaybackRepository>((ref) => PlaybackRepository(ref.watch(apiClientProvider)));
