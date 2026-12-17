import 'package:meta/meta.dart';

/// Permission to keep one recording on this device (D-08). The key opens the audio, so it lives in the device's
/// secure store and is never part of a record, a log, or anything that describes a download.
@immutable
class DownloadLicence {
  const DownloadLicence({
    required this.id,
    required this.recordingId,
    required this.scheme,
    required this.contentKey,
    required this.mediaUrl,
    required this.expiresAt,
  });

  final String id;
  final String recordingId;

  /// `AES_128` today; the server chooses, and may say something this app cannot handle yet.
  final String scheme;

  /// Present for AES only. Under studio DRM the key never reaches this app at all.
  final String? contentKey;
  final String mediaUrl;
  final DateTime expiresAt;

  static const String aes128 = 'AES_128';

  factory DownloadLicence.fromJson(Map<String, dynamic> json, {required String mediaUrl}) {
    String required(String field) {
      final value = json[field];
      if (value is! String || value.isEmpty) throw FormatException('download licence has no "$field"');
      return value;
    }

    final expiresAt = DateTime.tryParse(required('expiresAt'));
    if (expiresAt == null) throw const FormatException('download licence has no expiry');
    final key = json['contentKey'];
    return DownloadLicence(
      id: required('id'),
      recordingId: required('recordingId'),
      scheme: required('scheme'),
      contentKey: key is String && key.isNotEmpty ? key : null,
      mediaUrl: mediaUrl,
      expiresAt: expiresAt.toUtc(),
    );
  }

  @override
  String toString() => 'DownloadLicence(id: $id, recording: $recordingId, scheme: $scheme, expiresAt: $expiresAt)';
}

/// What this device knows about a track it has taken offline. Never the key.
@immutable
class Download {
  const Download({required this.recordingId, required this.licenceId, required this.expiresAt});

  final String recordingId;
  final String licenceId;
  final DateTime expiresAt;

  bool isExpiredAt(DateTime now) => !now.toUtc().isBefore(expiresAt);

  Map<String, dynamic> toJson() => {
        'recordingId': recordingId,
        'licenceId': licenceId,
        'expiresAt': expiresAt.toUtc().toIso8601String(),
      };

  @override
  String toString() => 'Download(recording: $recordingId, licence: $licenceId, expiresAt: $expiresAt)';
}
