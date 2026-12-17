import 'package:meta/meta.dart';

enum StreamQuality {
  low('LOW'),
  standard('STANDARD'),
  high('HIGH');

  const StreamQuality(this.wireName);
  final String wireName;

  static StreamQuality parse(String value) => values.firstWhere(
        (quality) => quality.wireName == value,
        orElse: () => throw FormatException('unknown stream quality "$value"'),
      );
}

/// Permission to play one recording, for a short time (INV-04). The server returns a signed URL, never audio bytes;
/// the grant sits in the path so every HLS segment request carries it for the edge to verify.
///
/// The grant is a bearer credential for that audio, so it is never printed or logged.
@immutable
class PlaybackGrant {
  const PlaybackGrant({
    required this.playbackSessionId,
    required this.recordingId,
    required this.quality,
    required this.mediaUrl,
    required this.playbackGrant,
    required this.expiresAt,
    this.integratedLufs,
  });

  final String playbackSessionId;
  final String recordingId;
  final StreamQuality quality;

  /// The HLS manifest, already signed. The app plays this and never builds a media URL itself.
  final String mediaUrl;
  final String playbackGrant;
  final DateTime expiresAt;

  /// Loudness of the recording, for normalisation where the player supports it.
  final double? integratedLufs;

  /// Grants are deliberately short-lived, so one about to lapse is treated as gone: starting a stream on it would
  /// fail partway through, which is worse for a listener than asking for a fresh one now.
  static const Duration minimumRemaining = Duration(seconds: 5);

  bool isUsableAt(DateTime now) => now.toUtc().add(minimumRemaining).isBefore(expiresAt);

  factory PlaybackGrant.fromJson(Map<String, dynamic> json) {
    String required(String field) {
      final value = json[field];
      if (value is! String || value.isEmpty) throw FormatException('playback grant has no "$field"');
      return value;
    }

    final mediaUrl = required('mediaUrl');
    // Audio must not travel in the clear, whatever the server sends.
    if (Uri.tryParse(mediaUrl)?.scheme != 'https') throw const FormatException('playback media URL is not https');

    final expiresAt = DateTime.tryParse(required('expiresAt'));
    if (expiresAt == null) throw const FormatException('playback grant has no expiry');

    final lufs = json['integratedLufs'];
    return PlaybackGrant(
      playbackSessionId: required('playbackSessionId'),
      recordingId: required('recordingId'),
      quality: StreamQuality.parse(required('quality')),
      mediaUrl: mediaUrl,
      playbackGrant: required('playbackGrant'),
      expiresAt: expiresAt.toUtc(),
      integratedLufs: lufs is num ? lufs.toDouble() : null,
    );
  }

  @override
  String toString() => 'PlaybackGrant(session: $playbackSessionId, recording: $recordingId, quality: ${quality.wireName}, expiresAt: $expiresAt)';
}

enum EvidenceKind {
  start('START'),
  progress('PROGRESS'),
  end('END');

  const EvidenceKind(this.wireName);
  final String wireName;
}

/// One thing that happened while listening. The server decides what counts as a payable stream (BP-03, BP-04); the
/// app only reports what it saw, with a stable key so a resend is never counted twice (INV-05).
@immutable
class EvidenceEvent {
  const EvidenceEvent({required this.eventKey, required this.kind, required this.positionMs});

  final String eventKey;
  final EvidenceKind kind;
  final int positionMs;

  static final RegExp _key = RegExp(r'^[A-Za-z0-9._:-]{1,128}$');

  Map<String, dynamic> toJson() {
    // Checked here so one bad event is caught before it costs a whole batch at the API.
    if (!_key.hasMatch(eventKey)) throw FormatException('evidence key "$eventKey" is not in the form the API accepts');
    if (positionMs < 0) throw FormatException('evidence position $positionMs is negative');
    return {'eventKey': eventKey, 'kind': kind.wireName, 'positionMs': positionMs};
  }
}
