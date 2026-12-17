import 'dart:convert';

import 'package:dio/dio.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/core/api_client.dart';
import 'package:lisha_dunka/core/api_failure.dart';
import 'package:lisha_dunka/core/config.dart';
import 'package:lisha_dunka/features/playback/data/playback_repository.dart';
import 'package:lisha_dunka/features/playback/domain/playback_grant.dart';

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

final _config = AppConfig.from(apiBaseUrl: 'https://api.test', oidcIssuer: 'https://id.test', oidcClientId: 'app');

const _recording = '11111111-1111-4111-8111-111111111111';
const _session = '33333333-3333-4333-8333-333333333333';

Map<String, dynamic> _grantJson({String? expiresAt}) => {
      'playbackSessionId': _session,
      'recordingId': _recording,
      'quality': 'HIGH',
      'mediaUrl': 'https://cdn.test/g/the-grant/audio/abc/high/index.m3u8',
      'playbackGrant': 'the-grant',
      'expiresAt': expiresAt ?? DateTime.now().toUtc().add(const Duration(minutes: 5)).toIso8601String(),
      'integratedLufs': -14.0,
    };

PlaybackRepository _repository(_FakeTransport transport) =>
    PlaybackRepository(ApiClient(config: _config, accessToken: () async => 'token')..useTransport(transport));

void main() {
  group('PlaybackGrant', () {
    test('reads what the API returns, including the signed media URL', () {
      final grant = PlaybackGrant.fromJson(_grantJson());
      expect(grant.playbackSessionId, _session);
      expect(grant.quality, StreamQuality.high);
      expect(grant.mediaUrl, contains('/g/the-grant/'));
      expect(grant.integratedLufs, -14.0);
    });

    test('a grant is usable only until it expires: it is short-lived on purpose (INV-04)', () {
      final live = PlaybackGrant.fromJson(_grantJson());
      final dead = PlaybackGrant.fromJson(_grantJson(expiresAt: DateTime.now().toUtc().subtract(const Duration(seconds: 1)).toIso8601String()));
      expect(live.isUsableAt(DateTime.now()), isTrue);
      expect(dead.isUsableAt(DateTime.now()), isFalse);
    });

    test('treats a grant that dies within moments as already gone, so playback never starts on it', () {
      final almost = PlaybackGrant.fromJson(_grantJson(expiresAt: DateTime.now().toUtc().add(const Duration(seconds: 1)).toIso8601String()));
      expect(almost.isUsableAt(DateTime.now()), isFalse);
    });

    test('refuses a quality the contract does not define rather than guessing one', () {
      expect(() => PlaybackGrant.fromJson({..._grantJson(), 'quality': 'LOSSLESS'}), throwsA(isA<FormatException>()));
    });

    test('refuses a media URL that is not https: audio would travel in the clear', () {
      expect(
        () => PlaybackGrant.fromJson({..._grantJson(), 'mediaUrl': 'http://cdn.test/g/the-grant/a/index.m3u8'}),
        throwsA(isA<FormatException>()),
      );
    });

    test('never prints the grant itself, which is a bearer credential for the audio', () {
      expect(PlaybackGrant.fromJson(_grantJson()).toString(), isNot(contains('the-grant')));
    });
  });

  group('starting playback', () {
    test('asks the server for a session and sends an idempotency key, so a retry is not a second session', () async {
      final transport = _FakeTransport((_) => _json(_grantJson(), status: 201));

      final grant = await _repository(transport).start(recordingId: _recording, quality: StreamQuality.high);

      final sent = transport.seen.single;
      expect(sent.path, '/api/v1/playback-sessions');
      expect(sent.method, 'POST');
      expect(sent.headers['Idempotency-Key'], isNotNull);
      final body = sent.data as Map<String, dynamic>;
      expect(body['recordingId'], _recording);
      expect(body['requestedQuality'], 'HIGH');
      expect(grant.playbackGrant, 'the-grant');
    });

    test('a retry of the same attempt reuses the key, so the server returns the same session', () async {
      final transport = _FakeTransport((_) => _json(_grantJson(), status: 201));
      final repository = _repository(transport);

      final attempt = repository.newAttempt();
      await repository.start(recordingId: _recording, quality: StreamQuality.high, attempt: attempt);
      await repository.start(recordingId: _recording, quality: StreamQuality.high, attempt: attempt);

      expect(transport.seen.map((r) => r.headers['Idempotency-Key']).toSet(), hasLength(1));
    });

    test('two separate plays never share a key', () async {
      final transport = _FakeTransport((_) => _json(_grantJson(), status: 201));
      final repository = _repository(transport);

      await repository.start(recordingId: _recording, quality: StreamQuality.high);
      await repository.start(recordingId: _recording, quality: StreamQuality.high);

      expect(transport.seen.map((r) => r.headers['Idempotency-Key']).toSet(), hasLength(2));
    });

    test('being refused playback is reported as such, not as a broken app', () async {
      final transport = _FakeTransport((_) => _json({'code': 'FORBIDDEN'}, status: 403));
      await expectLater(
        _repository(transport).start(recordingId: _recording, quality: StreamQuality.high),
        throwsA(isA<ApiFailure>().having((f) => f.kind, 'kind', ApiFailureKind.forbidden)),
      );
    });
  });

  group('reporting what was listened to', () {
    test('sends events with stable keys, so a resend is not counted twice (INV-05)', () async {
      final transport = _FakeTransport((_) => _json({'accepted': 2}));
      final repository = _repository(transport);

      await repository.reportEvidence(sessionId: _session, events: [
        const EvidenceEvent(eventKey: 'e1', kind: EvidenceKind.start, positionMs: 0),
        const EvidenceEvent(eventKey: 'e2', kind: EvidenceKind.progress, positionMs: 30000),
      ]);

      final sent = transport.seen.single;
      expect(sent.path, '/api/v1/playback-sessions/$_session/evidence');
      final events = (sent.data as Map<String, dynamic>)['events'] as List<dynamic>;
      expect(events, hasLength(2));
      expect((events.first as Map<String, dynamic>)['kind'], 'START');
      expect((events.last as Map<String, dynamic>)['positionMs'], 30000);
    });

    test('never sends more events in one batch than the API accepts', () async {
      final transport = _FakeTransport((_) => _json({'accepted': 50}));
      final events = List.generate(
        120,
        (i) => EvidenceEvent(eventKey: 'e$i', kind: EvidenceKind.progress, positionMs: i * 1000),
      );

      await _repository(transport).reportEvidence(sessionId: _session, events: events);

      expect(transport.seen, hasLength(3), reason: '120 events in batches of at most 50');
      for (final request in transport.seen) {
        expect(((request.data as Map<String, dynamic>)['events'] as List<dynamic>).length, lessThanOrEqualTo(50));
      }
    });

    test('sends nothing at all when there is nothing to report', () async {
      final transport = _FakeTransport((_) => _json({'accepted': 0}));
      await _repository(transport).reportEvidence(sessionId: _session, events: const []);
      expect(transport.seen, isEmpty);
    });

    test('refuses an event key the API would reject, rather than losing the whole batch to it', () {
      expect(
        () => const EvidenceEvent(eventKey: 'has spaces', kind: EvidenceKind.start, positionMs: 0).toJson(),
        throwsA(isA<FormatException>()),
      );
      expect(
        () => const EvidenceEvent(eventKey: 'e1', kind: EvidenceKind.start, positionMs: -1).toJson(),
        throwsA(isA<FormatException>()),
      );
    });
  });
}
