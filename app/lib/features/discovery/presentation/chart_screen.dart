import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../../core/api_failure.dart';
import '../domain/chart.dart';
import 'chart_providers.dart';

/// The published chart for a territory. Every state a listener can land in is handled here: loading, a readable
/// failure with a way out, an empty chart, and the ranking itself.
class ChartScreen extends ConsumerWidget {
  const ChartScreen({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final chart = ref.watch(topChartProvider);
    return Scaffold(
      body: SafeArea(
        // Matched explicitly rather than through a wildcard: when a state is added, this should stop compiling
        // instead of quietly falling through to a spinner.
        child: switch (chart) {
          AsyncValue(hasValue: true, :final value?) =>
            _Chart(chart: value, onRefresh: () => ref.refresh(topChartProvider.future)),
          AsyncValue(hasError: true, :final error?) => _Failed(error: error, onRetry: () => ref.invalidate(topChartProvider)),
          AsyncValue() => const Center(child: CircularProgressIndicator()),
        },
      ),
    );
  }
}

class _Chart extends StatelessWidget {
  const _Chart({required this.chart, required this.onRefresh});

  final Chart chart;
  final Future<void> Function() onRefresh;

  @override
  Widget build(BuildContext context) {
    return RefreshIndicator(
      onRefresh: onRefresh,
      child: CustomScrollView(
        slivers: [
          SliverToBoxAdapter(child: _Masthead(chart: chart)),
          if (chart.entries.isEmpty)
            const SliverFillRemaining(hasScrollBody: false, child: _Empty())
          else
            SliverList.separated(
              itemCount: chart.entries.length,
              separatorBuilder: (_, __) => const Divider(height: 1, indent: 72),
              itemBuilder: (context, index) => _Row(entry: chart.entries[index]),
            ),
          SliverToBoxAdapter(child: _Methodology(methodology: chart.methodology)),
        ],
      ),
    );
  }
}

class _Masthead extends StatelessWidget {
  const _Masthead({required this.chart});

  final Chart chart;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.fromLTRB(20, 24, 20, 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'THIS WEEK IN ${chart.territory}',
            style: theme.textTheme.labelSmall?.copyWith(color: theme.colorScheme.secondary),
          ),
          const SizedBox(height: 8),
          Text('Top ${chart.methodology.chartSize}', style: theme.textTheme.displaySmall),
          const SizedBox(height: 8),
          Text(
            'Counted fairly: one listener per day, from real listening only.',
            style: theme.textTheme.bodyMedium?.copyWith(color: theme.colorScheme.onSurfaceVariant),
          ),
        ],
      ),
    );
  }
}

class _Row extends StatelessWidget {
  const _Row({required this.entry});

  final ChartEntry entry;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Semantics(
      label: '${entry.displayTitle}, number ${entry.rank}${entry.subtitle == null ? '' : ', by ${entry.subtitle}'}',
      excludeSemantics: true,
      child: ListTile(
        minTileHeight: 64,
        leading: SizedBox(
          width: 40,
          child: Text(
            '${entry.rank}',
            textAlign: TextAlign.right,
            style: theme.textTheme.headlineSmall?.copyWith(color: theme.colorScheme.primary, fontWeight: FontWeight.w700),
          ),
        ),
        title: Text(entry.displayTitle, style: theme.textTheme.titleMedium, maxLines: 1, overflow: TextOverflow.ellipsis),
        subtitle: entry.subtitle == null
            ? null
            : Text(entry.subtitle!, maxLines: 1, overflow: TextOverflow.ellipsis, style: TextStyle(color: theme.colorScheme.onSurfaceVariant)),
      ),
    );
  }
}

class _Methodology extends StatelessWidget {
  const _Methodology({required this.methodology});

  final ChartMethodology methodology;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.fromLTRB(20, 24, 20, 32),
      child: Text(
        'Methodology ${methodology.version}: ${methodology.description} '
        'A track needs at least ${methodology.minListenerDays} listener-days over ${methodology.windowDays} days.',
        style: theme.textTheme.bodySmall?.copyWith(color: theme.colorScheme.onSurfaceVariant),
      ),
    );
  }
}

class _Empty extends StatelessWidget {
  const _Empty();

  @override
  Widget build(BuildContext context) => const Padding(
        padding: EdgeInsets.all(24),
        child: Center(child: Text('No chart for this week yet. Check back after the next run.', textAlign: TextAlign.center)),
      );
}

class _Failed extends StatelessWidget {
  const _Failed({required this.error, required this.onRetry});

  final Object error;
  final VoidCallback onRetry;

  /// Only wording this app chose is ever shown; anything else gets a general message rather than a raw exception.
  String get _message => error is ApiFailure
      ? (error as ApiFailure).message
      : 'Something went wrong. Try again shortly.';

  @override
  Widget build(BuildContext context) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(_message, textAlign: TextAlign.center, style: Theme.of(context).textTheme.bodyLarge),
            const SizedBox(height: 16),
            FilledButton(onPressed: onRetry, child: const Text('Try again')),
          ],
        ),
      ),
    );
  }
}
