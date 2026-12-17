import 'dart:async';

import 'package:meta/meta.dart';

import 'audio_player.dart';
import 'playback_grant.dart';

/// What the controller needs of the API, so its rules can be tested without a network.
abstract interface class PlaybackSessions {
  Future<PlaybackGrant> start({required String recordingId, required StreamQuality quality, String? deviceId, String? attempt});
  Future<void> reportEvidence({required String sessionId, required List<EvidenceEvent> events});
}

/// Turns listening into the evidence the server uses to decide what is payable (BP-03, BP-04).
///
/// Two rules shape everything here. Evidence is never lost: anything the network refuses stays queued for the next
/// flush. And evidence is never counted twice: every event carries a key built from its session and its place in
/// it, so sending the same batch again is harmless (INV-05). This app never decides what counts as a stream; it
/// only reports, honestly, what happened.
class PlaybackController {
  PlaybackController({required PlaybackSessions sessions, required AudioPlayer player})
      : _sessions = sessions,
        _player = player {
    _positions = _player.positions.listen(_onPosition);
    _completions = _player.completions.listen((_) => _finish());
  }

  final PlaybackSessions _sessions;
  final AudioPlayer _player;
  late final StreamSubscription<Duration> _positions;
  late final StreamSubscription<void> _completions;

  /// Progress is reported at checkpoints, not on every tick: a position stream fires many times a second, and the
  /// server needs evidence of continued listening, not a transcript.
  static const Duration progressEvery = Duration(seconds: 30);

  _Listen? _current;
  final List<_Pending> _queue = [];

  @visibleForTesting
  int get queuedEvents => _queue.length;

  /// Starts a recording. Any track already playing is ended first, so one listen cannot be left running.
  Future<void> play({required String recordingId, required StreamQuality quality, String? deviceId}) async {
    await _finish();
    // If this throws, nothing was listened to and nothing is reported.
    final grant = await _sessions.start(recordingId: recordingId, quality: quality, deviceId: deviceId);
    _current = _Listen(grant: grant);
    await _player.play(grant.mediaUrl);
    _record(EvidenceKind.start, Duration.zero);
  }

  Future<void> stop() => _finish();

  /// Sends whatever is queued. Anything the server does not accept stays for next time.
  Future<void> flushEvidence() async {
    if (_queue.isEmpty) return;
    final bySession = <String, List<_Pending>>{};
    for (final pending in _queue) {
      bySession.putIfAbsent(pending.sessionId, () => []).add(pending);
    }
    for (final entry in bySession.entries) {
      try {
        await _sessions.reportEvidence(sessionId: entry.key, events: entry.value.map((p) => p.event).toList());
        _queue.removeWhere(entry.value.contains);
      } on Object {
        // Keep it: a resend is harmless, and losing it would cost an artist a payable stream.
        return;
      }
    }
  }

  void _onPosition(Duration position) {
    final listen = _current;
    if (listen == null) return;

    // A grant is short-lived by design. Once it is spent the edge will refuse the next segment, so playback is
    // stopped here and the listen closed off, rather than leaving a listener staring at a stalled player.
    if (!listen.grant.isUsableAt(DateTime.now())) {
      unawaited(_finish(at: position));
      return;
    }

    listen.position = position;
    while (position >= listen.nextCheckpoint) {
      _record(EvidenceKind.progress, listen.nextCheckpoint);
      listen.nextCheckpoint += progressEvery;
    }
  }

  Future<void> _finish({Duration? at}) async {
    final listen = _current;
    if (listen == null) return;
    _current = null;
    _record(EvidenceKind.end, at ?? listen.position, session: listen);
    await _player.stop();
  }

  void _record(EvidenceKind kind, Duration position, {_Listen? session}) {
    final listen = session ?? _current;
    if (listen == null) return;
    final ordinal = listen.nextOrdinal++;
    _queue.add(
      _Pending(
        sessionId: listen.grant.playbackSessionId,
        event: EvidenceEvent(
          // Tied to the session and its place in it, so the same event resent is the same event.
          eventKey: '${listen.grant.playbackSessionId}:$ordinal',
          kind: kind,
          positionMs: position.inMilliseconds,
        ),
      ),
    );
  }

  Future<void> dispose() async {
    await _positions.cancel();
    await _completions.cancel();
    await _player.dispose();
  }
}

class _Listen {
  _Listen({required this.grant});

  final PlaybackGrant grant;
  Duration position = Duration.zero;
  Duration nextCheckpoint = PlaybackController.progressEvery;
  int nextOrdinal = 0;
}

class _Pending {
  const _Pending({required this.sessionId, required this.event});

  final String sessionId;
  final EvidenceEvent event;
}
