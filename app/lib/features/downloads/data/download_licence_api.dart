import '../../../core/api_client.dart';
import '../../../core/api_failure.dart';
import '../../playback/domain/playback_grant.dart';
import '../domain/download.dart';
import '../domain/download_manager.dart';

/// The download endpoints. The licence response carries a key, so nothing here logs or stores a response body.
class DownloadLicenceApi implements DownloadLicences {
  const DownloadLicenceApi(this._api);

  final ApiClient _api;

  @override
  Future<DownloadLicence> issue({required String recordingId, required String deviceId, required StreamQuality quality}) async {
    final json = await _api.postJson('/api/v1/offline-licences', {
      'recordingId': recordingId,
      'deviceId': deviceId,
      'requestedQuality': quality.wireName,
    });
    try {
      // The media itself is fetched from the CDN; the licence names the recording, not a signed URL.
      return DownloadLicence.fromJson(json, mediaUrl: '/offline/$recordingId');
    } on FormatException catch (error) {
      throw ApiFailure(ApiFailureKind.malformed, 'The download could not be started. Try again shortly. (${error.message})');
    }
  }

  @override
  Future<bool> revalidate({required String licenceId, required String deviceId}) async {
    final json = await _api.postJson('/api/v1/offline-licences/$licenceId/revalidation', {'deviceId': deviceId});
    return json['valid'] == true;
  }

  @override
  Future<void> revokeDevice(String deviceId) => _api.delete('/api/v1/offline-licences', query: {'deviceId': deviceId});
}
