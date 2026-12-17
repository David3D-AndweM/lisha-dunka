import '../../../core/api_client.dart';
import '../../../core/api_failure.dart';
import '../domain/chart.dart';

/// Reads published charts. The territory is part of the address, so it is checked here rather than trusted into a
/// URL: a value from anywhere but a fixed list must never be able to reshape the path.
class ChartRepository {
  const ChartRepository(this._api);

  final ApiClient _api;

  static final RegExp _territory = RegExp(r'^[A-Za-z]{2}$');

  Future<Chart> top(String territory) async {
    if (!_territory.hasMatch(territory)) {
      throw ArgumentError.value(territory, 'territory', 'must be a two-letter ISO 3166-1 code');
    }
    final json = await _api.getJson('/api/v1/charts/${territory.toUpperCase()}/top');
    try {
      return Chart.fromJson(json);
    } on FormatException catch (error) {
      // The server answered, but not with the chart the contract documents: a screen must not render half of it.
      throw ApiFailure(ApiFailureKind.malformed, 'We could not read the chart. Try again shortly. (${error.message})');
    }
  }
}
