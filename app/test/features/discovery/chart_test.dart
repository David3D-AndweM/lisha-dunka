import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/features/discovery/domain/chart.dart';

/// Mirrors docs/api/openapi.json: rank, recordingId and score are required; title, subtitle and artworkPath are not.
const _entry = {
  'rank': 1,
  'recordingId': '11111111-1111-4111-8111-111111111111',
  'score': 1500,
  'title': 'Kalindula Morning',
  'subtitle': 'Mwila · Copper Skies',
  'artworkPath': 'artwork/abc',
};

const _chart = {
  'id': '22222222-2222-4222-8222-222222222222',
  'territory': 'ZM',
  'periodStart': '2026-12-05',
  'periodEnd': '2026-12-11',
  'generatedAt': '2026-12-12T03:00:00Z',
  'methodology': {
    'version': 'top20-v1',
    'description': 'Distinct listener-days of qualified streams over 7 days.',
    'windowDays': 7,
    'chartSize': 20,
    'minListenerDays': 10,
  },
  'entries': [_entry],
};

void main() {
  group('ChartEntry', () {
    test('reads the row the API documents', () {
      final entry = ChartEntry.fromJson(_entry);
      expect(entry.rank, 1);
      expect(entry.title, 'Kalindula Morning');
      expect(entry.subtitle, 'Mwila · Copper Skies');
      expect(entry.score, 1500);
      expect(entry.artworkPath, 'artwork/abc');
    });

    test('accepts the nullable fields being absent or null, as the contract allows', () {
      for (final field in ['title', 'subtitle', 'artworkPath']) {
        expect(ChartEntry.fromJson({..._entry}..remove(field)).rank, 1, reason: 'missing $field');
        expect(ChartEntry.fromJson({..._entry, field: null}).rank, 1, reason: 'null $field');
      }
    });

    test('a recording whose title is gone is still shown by rank, never as a blank row', () {
      expect(ChartEntry.fromJson({..._entry}..remove('title')).displayTitle, isNotEmpty);
    });

    test('refuses a row missing something the contract requires', () {
      for (final field in ['rank', 'recordingId', 'score']) {
        expect(() => ChartEntry.fromJson({..._entry}..remove(field)), throwsA(isA<FormatException>()), reason: field);
      }
    });

    test('refuses numbers that are not numbers, rather than rendering nonsense', () {
      expect(() => ChartEntry.fromJson({..._entry, 'rank': 'first'}), throwsA(isA<FormatException>()));
      expect(() => ChartEntry.fromJson({..._entry, 'score': 'many'}), throwsA(isA<FormatException>()));
    });

    test('rows with the same contents are equal, so lists rebuild predictably', () {
      expect(ChartEntry.fromJson(_entry), ChartEntry.fromJson(_entry));
    });
  });

  group('Chart', () {
    test('reads the chart and its published methodology (BP-11)', () {
      final chart = Chart.fromJson(_chart);
      expect(chart.territory, 'ZM');
      expect(chart.entries, hasLength(1));
      expect(chart.methodology.version, 'top20-v1');
      expect(chart.methodology.windowDays, 7);
      expect(chart.periodStart, DateTime.utc(2026, 12, 5));
      expect(chart.periodEnd, DateTime.utc(2026, 12, 11));
    });

    test('reads a period as a calendar date, not shifted by the phone timezone', () {
      // A bare yyyy-MM-dd parsed as local time and converted to UTC moves a day for anyone off UTC, which would show
      // a listener in Lusaka the wrong chart week.
      final chart = Chart.fromJson(_chart);
      expect(chart.periodStart.toIso8601String(), startsWith('2026-12-05'));
      expect(chart.periodEnd.toIso8601String(), startsWith('2026-12-11'));
      expect(chart.generatedAt, DateTime.utc(2026, 12, 12, 3));
    });

    test('refuses a period that is not a plain calendar date', () {
      expect(() => Chart.fromJson({..._chart, 'periodStart': '2026-12-05T06:00:00Z'}), throwsA(isA<FormatException>()));
    });

    test('keeps the entries in the order the API ranked them', () {
      final chart = Chart.fromJson({
        ..._chart,
        'entries': [
          {..._entry, 'rank': 2, 'title': 'Second'},
          {..._entry, 'rank': 1, 'title': 'First'},
        ],
      });
      expect(chart.entries.map((e) => e.title), ['Second', 'First'], reason: 'the server decides the order, not us');
    });

    test('a chart with no entries is read, not treated as an error', () {
      expect(Chart.fromJson({..._chart, 'entries': const <Map<String, dynamic>>[]}).entries, isEmpty);
    });

    test('refuses a chart without its methodology: a published chart must say how it was made', () {
      expect(() => Chart.fromJson({..._chart}..remove('methodology')), throwsA(isA<FormatException>()));
    });
  });
}
