import '../../../core/api_failure.dart';
import '../../playback/domain/playback_grant.dart';
import 'download.dart';

/// The server side of downloads, as a port so these rules are testable without a network.
abstract interface class DownloadLicences {
  Future<DownloadLicence> issue({required String recordingId, required String deviceId, required StreamQuality quality});
  Future<bool> revalidate({required String licenceId, required String deviceId});
  Future<void> revokeDevice(String deviceId);
}

/// Where downloads live on the device: the audio encrypted on disk, the keys in the platform's secure store, and
/// the small record of what is held. A port, because the storage differs by platform and must be faked in tests.
abstract interface class DownloadVault {
  Future<void> store({required Download download, required String mediaUrl, required String contentKey});
  Future<List<Download>> all();
  Future<String?> contentKey(String recordingId);
  Future<void> remove(String recordingId);
  Future<void> removeAll();
}

/// Taking tracks offline, and giving them up again (D-08, TDS §9.2).
///
/// Three rules. A download that is no longer allowed is removed **with its key** — a key outliving its audio is a
/// key nobody is watching. Being offline is never treated as losing permission, or a download would be useless in
/// exactly the situation it exists for. And signing out wipes this device whether or not the server can be told:
/// under AES that local wipe is the revocation that actually works.
class DownloadManager {
  DownloadManager({
    required DownloadLicences licences,
    required DownloadVault vault,
    required Future<String> Function() deviceId,
  })  : _licences = licences,
        _vault = vault,
        _deviceId = deviceId;

  final DownloadLicences _licences;
  final DownloadVault _vault;
  final Future<String> Function() _deviceId;

  Future<void> download({required String recordingId, required StreamQuality quality}) async {
    final licence = await _licences.issue(recordingId: recordingId, deviceId: await _deviceId(), quality: quality);
    final key = licence.contentKey;
    if (licence.scheme != DownloadLicence.aes128 || key == null) {
      // The server has moved to a scheme this build cannot handle. Storing the audio anyway would leave a file
      // nothing can open, so say so instead.
      throw const ApiFailure(ApiFailureKind.malformed, 'This version of the app cannot download that track. Update to continue.');
    }
    await _vault.store(
      download: Download(recordingId: licence.recordingId, licenceId: licence.id, expiresAt: licence.expiresAt),
      mediaUrl: licence.mediaUrl,
      contentKey: key,
    );
  }

  /// Checks every download against the server, as the app starts. A download the server has withdrawn is removed;
  /// an expired one goes without asking. Anything that cannot be checked is kept.
  Future<void> revalidateAll() async {
    final deviceId = await _deviceId();
    final now = DateTime.now().toUtc();
    for (final download in await _vault.all()) {
      if (download.isExpiredAt(now)) {
        await _vault.remove(download.recordingId);
        continue;
      }
      final bool stillAllowed;
      try {
        stillAllowed = await _licences.revalidate(licenceId: download.licenceId, deviceId: deviceId);
      } on ApiFailure {
        // Could not ask. Being unable to reach the server is not the same as being refused, and a listener on a
        // bus with no signal must keep the music they already paid for.
        continue;
      }
      if (!stillAllowed) await _vault.remove(download.recordingId);
    }
  }

  Future<String?> keyFor(String recordingId) => _vault.contentKey(recordingId);

  Future<List<Download>> held() => _vault.all();

  /// Signing out of this device. The local wipe happens whatever the server says, because it is the part that
  /// actually stops the audio being playable here.
  Future<void> signOut() async {
    try {
      await _licences.revokeDevice(await _deviceId());
    } on ApiFailure {
      // Nothing to do about it; the wipe below matters more than the bookkeeping.
    } finally {
      await _vault.removeAll();
    }
  }
}
