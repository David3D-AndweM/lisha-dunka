import 'dart:convert';

import 'package:dio/dio.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/core/api_client.dart';
import 'package:lisha_dunka/core/api_failure.dart';
import 'package:lisha_dunka/core/config.dart';
import 'package:lisha_dunka/features/discovery/data/chart_repository.dart';

class _FakeTransport implements HttpClientAdapter {
  _FakeTransport(this.respond);
  final ResponseBody Function(RequestOptions options) respond;
  final List<RequestOptions> seen = [];

  @override
  Future<ResponseBody> fetch(RequestOptions options, Stream<List<int>>? requestStream, Future<void>? cancelFuture) async {
    seen.add(options);
    return respond(options);
  }

  @override
  void close({bool force = false}) {}
}

ResponseBody _json(Object body, {int status = 200}) =>
    ResponseBody.fromString(jsonEncode(body), status, headers: {Headers.contentTypeHeader: [Headers.jsonContentType]});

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
  'entries': [
    {'rank': 1, 'recordingId': '11111111-1111-4111-8111-111111111111', 'score': 1500, 'title': 'Kalindula Morning'},
  ],
};

final _config = AppConfig.from(apiBaseUrl: 'https://api.test', oidcIssuer: 'https://id.test', oidcClientId: 'app');

ChartRepository _repository(_FakeTransport transport) =>
    ChartRepository(ApiClient(config: _config)..useTransport(transport));

void main() {
  group('ChartRepository', () {
    test('asks for the top chart of the territory it was given', () async {
      final transport = _FakeTransport((_) => _json(_chart));

      final chart = await _repository(transport).top('ZM');

      expect(transport.seen.single.path, '/api/v1/charts/ZM/top');
      expect(chart.entries.single.title, 'Kalindula Morning');
    });

    test('refuses a territory that is not a two-letter code instead of building that URL', () async {
      final transport = _FakeTransport((_) => _json(_chart));
      final repository = _repository(transport);

      for (final bad in ['', 'zambia', '../admin', 'Z']) {
        await expectLater(repository.top(bad), throwsA(isA<ArgumentError>()), reason: bad);
      }
      expect(transport.seen, isEmpty, reason: 'nothing should have been sent');
    });

    test('accepts a lowercase territory and asks in the form the API documents', () async {
      final transport = _FakeTransport((_) => _json(_chart));
      await _repository(transport).top('zm');
      expect(transport.seen.single.path, '/api/v1/charts/ZM/top');
    });

    test('a territory with no chart is reported as not found, which a screen can explain', () async {
      final transport = _FakeTransport((_) => _json({'code': 'NOT_FOUND'}, status: 404));
      await expectLater(
        _repository(transport).top('XX'),
        throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.notFound)),
      );
    });

    test('a chart the app cannot read is a failure, never a half-built screen', () async {
      final transport = _FakeTransport((_) => _json({..._chart}..remove('methodology')));
      await expectLater(
        _repository(transport).top('ZM'),
        throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.malformed)),
      );
    });
  });
}
