import 'package:meta/meta.dart';

/// Reads a field the API contract marks required, failing loudly rather than rendering a half-built row.
T _required<T>(Map<String, dynamic> json, String field) {
  final value = json[field];
  if (value is! T) throw FormatException('chart field "$field" is ${value == null ? 'missing' : 'not a $T'}');
  return value;
}

int _requiredInt(Map<String, dynamic> json, String field) {
  final value = json[field];
  if (value is! num || value is double && value != value.roundToDouble()) {
    throw FormatException('chart field "$field" is not a whole number');
  }
  return value.toInt();
}

String? _optionalText(Map<String, dynamic> json, String field) {
  final value = json[field];
  return value is String && value.trim().isNotEmpty ? value : null;
}

/// How a published chart was produced (BP-11). A chart without it would be a leaderboard nobody can audit.
@immutable
class ChartMethodology {
  const ChartMethodology({
    required this.version,
    required this.description,
    required this.windowDays,
    required this.chartSize,
    required this.minListenerDays,
  });

  final String version;
  final String description;
  final int windowDays;
  final int chartSize;
  final int minListenerDays;

  factory ChartMethodology.fromJson(Map<String, dynamic> json) => ChartMethodology(
        version: _required<String>(json, 'version'),
        description: _required<String>(json, 'description'),
        windowDays: _requiredInt(json, 'windowDays'),
        chartSize: _requiredInt(json, 'chartSize'),
        minListenerDays: _requiredInt(json, 'minListenerDays'),
      );

  @override
  bool operator ==(Object other) =>
      other is ChartMethodology &&
      other.version == version &&
      other.description == description &&
      other.windowDays == windowDays &&
      other.chartSize == chartSize &&
      other.minListenerDays == minListenerDays;

  @override
  int get hashCode => Object.hash(version, description, windowDays, chartSize, minListenerDays);
}

/// One ranked recording. Title and subtitle are nullable in the contract: a recording can be taken down while a
/// published chart still names its rank.
@immutable
class ChartEntry {
  const ChartEntry({
    required this.rank,
    required this.recordingId,
    required this.score,
    this.title,
    this.subtitle,
    this.artworkPath,
  });

  final int rank;
  final String recordingId;

  /// Distinct listener-days of qualified streams, as the methodology defines it.
  final int score;
  final String? title;
  final String? subtitle;
  final String? artworkPath;

  /// What to show a listener when the recording is no longer available.
  String get displayTitle => title ?? 'Track no longer available';

  factory ChartEntry.fromJson(Map<String, dynamic> json) => ChartEntry(
        rank: _requiredInt(json, 'rank'),
        recordingId: _required<String>(json, 'recordingId'),
        score: _requiredInt(json, 'score'),
        title: _optionalText(json, 'title'),
        subtitle: _optionalText(json, 'subtitle'),
        artworkPath: _optionalText(json, 'artworkPath'),
      );

  @override
  bool operator ==(Object other) =>
      other is ChartEntry &&
      other.rank == rank &&
      other.recordingId == recordingId &&
      other.score == score &&
      other.title == title &&
      other.subtitle == subtitle &&
      other.artworkPath == artworkPath;

  @override
  int get hashCode => Object.hash(rank, recordingId, score, title, subtitle, artworkPath);
}

/// A published chart for one territory and period. The order is the server's; this app never re-sorts it.
@immutable
class Chart {
  const Chart({
    required this.id,
    required this.territory,
    required this.periodStart,
    required this.periodEnd,
    required this.generatedAt,
    required this.methodology,
    required this.entries,
  });

  final String id;
  final String territory;
  final DateTime periodStart;
  final DateTime periodEnd;
  final DateTime generatedAt;
  final ChartMethodology methodology;
  final List<ChartEntry> entries;

  factory Chart.fromJson(Map<String, dynamic> json) {
    final methodology = json['methodology'];
    if (methodology is! Map<String, dynamic>) throw const FormatException('chart has no methodology');
    final entries = json['entries'];
    if (entries is! List) throw const FormatException('chart has no entries list');
    return Chart(
      id: _required<String>(json, 'id'),
      territory: _required<String>(json, 'territory'),
      periodStart: _calendarDate(json, 'periodStart'),
      periodEnd: _calendarDate(json, 'periodEnd'),
      generatedAt: _instant(json, 'generatedAt'),
      methodology: ChartMethodology.fromJson(methodology),
      entries: List.unmodifiable(
        entries.map((e) => ChartEntry.fromJson(e is Map<String, dynamic> ? e : throw const FormatException('chart entry is not an object'))),
      ),
    );
  }

  /// A chart period is a calendar date, not an instant. `DateTime.parse` reads a bare date as *local* time, so
  /// converting it to UTC afterwards moves it a day for anyone west or east of UTC — a listener in Lusaka would be
  /// shown the wrong chart week. The date is therefore pinned to UTC midnight explicitly.
  static DateTime _calendarDate(Map<String, dynamic> json, String field) {
    final text = _required<String>(json, field);
    if (!_dateOnly.hasMatch(text)) throw FormatException('chart field "$field" is not a yyyy-MM-dd date');
    final parsed = DateTime.tryParse('${text}T00:00:00Z');
    if (parsed == null) throw FormatException('chart field "$field" is not a date');
    return parsed.toUtc();
  }

  static DateTime _instant(Map<String, dynamic> json, String field) {
    final parsed = DateTime.tryParse(_required<String>(json, field));
    if (parsed == null) throw FormatException('chart field "$field" is not a timestamp');
    return parsed.toUtc();
  }

  static final RegExp _dateOnly = RegExp(r'^\d{4}-\d{2}-\d{2}$');
}
