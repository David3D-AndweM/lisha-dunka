import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/providers.dart';
import '../data/chart_repository.dart';
import '../domain/chart.dart';

final chartRepositoryProvider = Provider<ChartRepository>((ref) => ChartRepository(ref.watch(apiClientProvider)));

/// The territory whose chart is shown. The app does not infer this from the handset: the API decides what a listener
/// may play from the trusted edge, and this only chooses which published chart to read.
final chartTerritoryProvider = Provider<String>((ref) => 'ZM');

final topChartProvider = FutureProvider<Chart>(
  (ref) => ref.watch(chartRepositoryProvider).top(ref.watch(chartTerritoryProvider)),
);
