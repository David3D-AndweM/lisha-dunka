import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/core/api_failure.dart';
import 'package:lisha_dunka/features/playback/data/playback_repository.dart';
import 'package:lisha_dunka/features/playback/domain/audio_player.dart';
import 'package:lisha_dunka/features/playback/domain/playback_grant.dart';
import 'package:lisha_dunka/features/playback/domain/playback_controller.dart';

const _recording = '11111111-1111-4111-8111-111111111111';
const _session = '33333333-3333-4333-8333-333333333333';

PlaybackGrant _grant({Duration validFor = const Duration(minutes: 5), String session = _session}) => PlaybackGrant(
      playbackSessionId: session,
      recordingId: _recording,
      quality: StreamQuality.high,
      mediaUrl: 'https://cdn.test/g/grant/audio/high/index.m3u8',
      playbackGrant: 'grant',
      expiresAt: DateTime.now().toUtc().add(validFor),
    );

/// A player that does nothing but record what it was asked to do, and lets the test drive position and completion.
class _FakePlayer implements AudioPlayer {
  final List<String> played = [];
  int stops = 0;
  final _positions = StreamController<Duration>.broadcast();
  final _completions = StreamController<void>.broadcast();

  @override
  Stream<Duration> get positions => _positions.stream;

  @override
  Stream<void> get completions => _completions.stream;

  @override
  Future<void> play(String url) async => played.add(url);

  @override
  Future<void> stop() async => stops++;

  @override
  Future<void> dispose() async {
    await _positions.close();
    await _completions.close();
  }

  void moveTo(Duration position) => _positions.add(position);
  void finish() => _completions.add(null);
}

class _FakeRepository implements PlaybackSessions {
  _FakeRepository({this.onStart});

  final Future<PlaybackGrant> Function()? onStart;
  final List<List<EvidenceEvent>> reported = [];
  int startCalls = 0;
  Object? reportFailure;

  @override
  Future<PlaybackGrant> start({required String recordingId, required StreamQuality quality, String? deviceId, String? attempt}) async {
    startCalls++;
    return onStart == null ? _grant() : await onStart!();
  }

  @override
  Future<void> reportEvidence({required String sessionId, required List<EvidenceEvent> events}) async {
    if (reportFailure != null) throw reportFailure!;
    reported.add(List.of(events));
  }

  List<EvidenceEvent> get allEvents => reported.expand((batch) => batch).toList();
}

void main() {
  group('playing a track', () {
    test('asks for a session, plays the signed URL, and reports that listening started', () async {
      final player = _FakePlayer();
      final repository = _FakeRepository();
      final controller = PlaybackController(sessions: repository, player: player);

      await controller.play(recordingId: _recording, quality: StreamQuality.high);
      await controller.flushEvidence();

      expect(repository.startCalls, 1);
      expect(player.played.single, contains('/g/grant/'));
      expect(repository.allEvents.single.kind, EvidenceKind.start);
      expect(repository.allEvents.single.positionMs, 0);
      await controller.dispose();
    });

    test('reports progress as listening passes each checkpoint, not on every tick', () async {
      final player = _FakePlayer();
      final repository = _FakeRepository();
      final controller = PlaybackController(sessions: repository, player: player);
      await controller.play(recordingId: _recording, quality: StreamQuality.high);

      for (final seconds in [1, 5, 29, 30, 31, 59, 60]) {
        player.moveTo(Duration(seconds: seconds));
        await Future<void>.delayed(Duration.zero);
      }
      await controller.flushEvidence();

      final progress = repository.allEvents.where((e) => e.kind == EvidenceKind.progress).toList();
      expect(progress.map((e) => e.positionMs), [30000, 60000], reason: 'one event per checkpoint passed');
      await controller.dispose();
    });

    test('reports the end when the track finishes, with where it reached', () async {
      final player = _FakePlayer();
      final repository = _FakeRepository();
      final controller = PlaybackController(sessions: repository, player: player);
      await controller.play(recordingId: _recording, quality: StreamQuality.high);

      player.moveTo(const Duration(seconds: 200));
      await Future<void>.delayed(Duration.zero);
      player.finish();
      await Future<void>.delayed(Duration.zero);
      await controller.flushEvidence();

      final end = repository.allEvents.lastWhere((e) => e.kind == EvidenceKind.end);
      expect(end.positionMs, 200000);
      await controller.dispose();
    });

    test('every event of a session has its own key, so none is counted twice (INV-05)', () async {
      final player = _FakePlayer();
      final repository = _FakeRepository();
      final controller = PlaybackController(sessions: repository, player: player);
      await controller.play(recordingId: _recording, quality: StreamQuality.high);

      for (final seconds in [30, 60, 90]) {
        player.moveTo(Duration(seconds: seconds));
        await Future<void>.delayed(Duration.zero);
      }
      player.finish();
      await Future<void>.delayed(Duration.zero);
      await controller.flushEvidence();

      final keys = repository.allEvents.map((e) => e.eventKey).toList();
      expect(keys.toSet(), hasLength(keys.length));
      expect(keys.every((k) => k.contains(_session)), isTrue, reason: 'a key is tied to its session');
      await controller.dispose();
    });

    test('starting another track ends the first, so one listen cannot run on forever', () async {
      final player = _FakePlayer();
      final repository = _FakeRepository();
      final controller = PlaybackController(sessions: repository, player: player);

      await controller.play(recordingId: _recording, quality: StreamQuality.high);
      player.moveTo(const Duration(seconds: 45));
      await Future<void>.delayed(Duration.zero);
      await controller.play(recordingId: 'another', quality: StreamQuality.high);
      await controller.flushEvidence();

      expect(repository.allEvents.where((e) => e.kind == EvidenceKind.end), hasLength(1));
      expect(player.stops, greaterThanOrEqualTo(1));
      await controller.dispose();
    });
  });

  group('when things go wrong', () {
    test('evidence the network refused is kept and sent with the next flush, never lost', () async {
      final player = _FakePlayer();
      final repository = _FakeRepository()..reportFailure = const ApiFailure(ApiFailureKind.unreachable, 'No connection.');
      final controller = PlaybackController(sessions: repository, player: player);
      await controller.play(recordingId: _recording, quality: StreamQuality.high);

      await controller.flushEvidence();
      expect(repository.allEvents, isEmpty);

      repository.reportFailure = null;
      await controller.flushEvidence();

      expect(repository.allEvents.map((e) => e.kind), contains(EvidenceKind.start));
      await controller.dispose();
    });

    test('evidence already accepted is not sent again on the next flush', () async {
      final player = _FakePlayer();
      final repository = _FakeRepository();
      final controller = PlaybackController(sessions: repository, player: player);
      await controller.play(recordingId: _recording, quality: StreamQuality.high);

      await controller.flushEvidence();
      await controller.flushEvidence();

      expect(repository.allEvents, hasLength(1));
      await controller.dispose();
    });

    test('a refused session plays nothing and reports no listening at all', () async {
      final player = _FakePlayer();
      final repository = _FakeRepository(onStart: () async => throw const ApiFailure(ApiFailureKind.forbidden, 'Not available here.'));
      final controller = PlaybackController(sessions: repository, player: player);

      await expectLater(
        controller.play(recordingId: _recording, quality: StreamQuality.high),
        throwsA(isA<ApiFailure>()),
      );
      await controller.flushEvidence();

      expect(player.played, isEmpty);
      expect(repository.allEvents, isEmpty, reason: 'nothing was listened to');
      await controller.dispose();
    });

    test('a grant that lapses mid-track stops playback rather than letting it fail silently', () async {
      final player = _FakePlayer();
      final repository = _FakeRepository(onStart: () async => _grant(validFor: const Duration(seconds: 6)));
      final controller = PlaybackController(sessions: repository, player: player);
      await controller.play(recordingId: _recording, quality: StreamQuality.high);

      // The grant is treated as gone a few seconds before it truly expires.
      player.moveTo(const Duration(seconds: 30));
      await Future<void>.delayed(Duration.zero);

      expect(player.stops, greaterThanOrEqualTo(1));
      await controller.flushEvidence();
      expect(repository.allEvents.any((e) => e.kind == EvidenceKind.end), isTrue, reason: 'the listen is closed off honestly');
      await controller.dispose();
    });
  });
}
