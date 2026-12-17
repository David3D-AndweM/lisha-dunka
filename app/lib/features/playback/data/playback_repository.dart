import 'dart:math';

import '../../../core/api_client.dart';
import '../../../core/api_failure.dart';
import '../domain/playback_controller.dart';
import '../domain/playback_grant.dart';

/// Starts playback sessions and reports what was listened to.
///
/// The app never decides what counts as a payable stream: it asks for permission, plays what it is given, and
/// reports evidence with stable keys. Qualification is the server's (BP-03, BP-04).
class PlaybackRepository implements PlaybackSessions {
  PlaybackRepository(this._api);

  final ApiClient _api;

  /// The API accepts at most this many events in one call.
  static const int maxEventsPerBatch = 50;

  static final Random _random = Random.secure();

  /// A key identifying one attempt to start playback. Reusing it on a retry returns the same session instead of
  /// opening a second one; a new play always gets a new key.
  String newAttempt() => List.generate(16, (_) => _random.nextInt(256).toRadixString(16).padLeft(2, '0')).join();

  @override
  Future<PlaybackGrant> start({
    required String recordingId,
    required StreamQuality quality,
    String? deviceId,
    String? attempt,
  }) async {
    final json = await _api.postJson(
      '/api/v1/playback-sessions',
      {
        'recordingId': recordingId,
        'requestedQuality': quality.wireName,
        if (deviceId != null) 'deviceId': deviceId,
      },
      idempotencyKey: attempt ?? newAttempt(),
    );
    try {
      return PlaybackGrant.fromJson(json);
    } on FormatException catch (error) {
      throw ApiFailure(ApiFailureKind.malformed, 'Playback could not be started. Try again shortly. (${error.message})');
    }
  }

  /// Reports listening evidence, in batches the API will accept. Keys make a resend harmless, so a caller may retry
  /// the same events after a failure without inflating anyone's royalties.
  @override
  Future<void> reportEvidence({required String sessionId, required List<EvidenceEvent> events}) async {
    for (var start = 0; start < events.length; start += maxEventsPerBatch) {
      final batch = events.sublist(start, min(start + maxEventsPerBatch, events.length));
      await _api.postJson(
        '/api/v1/playback-sessions/$sessionId/evidence',
        {'events': batch.map((event) => event.toJson()).toList()},
      );
    }
  }
}
