import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/core/api_failure.dart';
import 'package:lisha_dunka/features/downloads/domain/download.dart';
import 'package:lisha_dunka/features/downloads/domain/download_manager.dart';
import 'package:lisha_dunka/features/playback/domain/playback_grant.dart';

const _recording = '11111111-1111-4111-8111-111111111111';
const _other = '22222222-2222-4222-8222-222222222222';
const _device = 'device-aaaa';

DownloadLicence _licence({String recordingId = _recording, String id = 'lic-1', Duration validFor = const Duration(days: 30)}) =>
    DownloadLicence(
      id: id,
      recordingId: recordingId,
      scheme: 'AES_128',
      contentKey: 'a-content-key',
      mediaUrl: 'https://cdn.test/offline/$recordingId.m4a',
      expiresAt: DateTime.now().toUtc().add(validFor),
    );

class _FakeLicenceApi implements DownloadLicences {
  final List<String> issued = [];
  final Map<String, bool> validity = {};
  Object? issueFailure;
  Object? revokeFailure;
  Object? revalidateFailure;
  String? revokedDevice;

  @override
  Future<DownloadLicence> issue({required String recordingId, required String deviceId, required StreamQuality quality}) async {
    if (issueFailure != null) throw issueFailure!;
    issued.add(recordingId);
    return _licence(recordingId: recordingId, id: 'lic-$recordingId');
  }

  @override
  Future<bool> revalidate({required String licenceId, required String deviceId}) async {
    if (revalidateFailure != null) throw revalidateFailure!;
    return validity[licenceId] ?? true;
  }

  @override
  Future<void> revokeDevice(String deviceId) async {
    if (revokeFailure != null) throw revokeFailure!;
    revokedDevice = deviceId;
  }
}

/// Encrypted media and the keys that open it, kept apart as they are on a real device.
class _FakeVault implements DownloadVault {
  final Map<String, String> media = {};
  final Map<String, String> keys = {};
  final List<Download> records = [];

  @override
  Future<void> store({required Download download, required String mediaUrl, required String contentKey}) async {
    media[download.recordingId] = 'encrypted:$mediaUrl';
    keys[download.recordingId] = contentKey;
    records.removeWhere((d) => d.recordingId == download.recordingId);
    records.add(download);
  }

  @override
  Future<List<Download>> all() async => List.of(records);

  @override
  Future<String?> contentKey(String recordingId) async => keys[recordingId];

  @override
  Future<void> remove(String recordingId) async {
    media.remove(recordingId);
    keys.remove(recordingId);
    records.removeWhere((d) => d.recordingId == recordingId);
  }

  @override
  Future<void> removeAll() async {
    media.clear();
    keys.clear();
    records.clear();
  }
}

void main() {
  late _FakeLicenceApi api;
  late _FakeVault vault;
  late DownloadManager manager;

  setUp(() {
    api = _FakeLicenceApi();
    vault = _FakeVault();
    manager = DownloadManager(licences: api, vault: vault, deviceId: () async => _device);
  });

  group('taking a track offline', () {
    test('asks for a licence, keeps the audio encrypted and the key apart from it', () async {
      await manager.download(recordingId: _recording, quality: StreamQuality.high);

      expect(api.issued, [_recording]);
      expect(vault.media[_recording], startsWith('encrypted:'));
      expect(await vault.contentKey(_recording), 'a-content-key');
      final record = (await vault.all()).single;
      expect(record.recordingId, _recording);
      expect(record.toString(), isNot(contains('a-content-key')), reason: 'a key is never part of what describes a download');
    });

    test('downloading the same track again does not leave two copies', () async {
      await manager.download(recordingId: _recording, quality: StreamQuality.high);
      await manager.download(recordingId: _recording, quality: StreamQuality.high);

      expect(await vault.all(), hasLength(1));
    });

    test('a refused licence stores nothing at all', () async {
      api.issueFailure = const ApiFailure(ApiFailureKind.forbidden, 'Not available here.');

      await expectLater(manager.download(recordingId: _recording, quality: StreamQuality.high), throwsA(isA<ApiFailure>()));

      expect(vault.media, isEmpty);
      expect(vault.keys, isEmpty, reason: 'no orphan key is left behind');
      expect(await vault.all(), isEmpty);
    });
  });

  group('checking downloads are still allowed', () {
    test('a licence the server has revoked takes the audio and its key with it', () async {
      await manager.download(recordingId: _recording, quality: StreamQuality.high);
      api.validity['lic-$_recording'] = false;

      await manager.revalidateAll();

      expect(await vault.all(), isEmpty);
      expect(vault.media, isEmpty);
      expect(vault.keys, isEmpty, reason: 'the key must not outlive the download');
    });

    test('a licence still in force is left alone', () async {
      await manager.download(recordingId: _recording, quality: StreamQuality.high);

      await manager.revalidateAll();

      expect(await vault.all(), hasLength(1));
    });

    test('an expired licence is removed without asking, because we already know', () async {
      await vault.store(
        download: Download(recordingId: _other, licenceId: 'old', expiresAt: DateTime.now().toUtc().subtract(const Duration(days: 1))),
        mediaUrl: 'https://cdn.test/a.m4a',
        contentKey: 'k',
      );

      await manager.revalidateAll();

      expect(await vault.all(), isEmpty);
    });

    test('a network failure leaves downloads in place: offline listening must survive being offline', () async {
      await manager.download(recordingId: _recording, quality: StreamQuality.high);
      api.revalidateFailure = const ApiFailure(ApiFailureKind.unreachable, 'No connection.');

      await manager.revalidateAll();

      expect(await vault.all(), hasLength(1), reason: 'the whole point of a download is working without a network');
    });
  });

  group('signing out', () {
    test('tells the server and wipes every download and key from the device', () async {
      await manager.download(recordingId: _recording, quality: StreamQuality.high);
      await manager.download(recordingId: _other, quality: StreamQuality.high);

      await manager.signOut();

      expect(api.revokedDevice, _device);
      expect(await vault.all(), isEmpty);
      expect(vault.media, isEmpty);
      expect(vault.keys, isEmpty);
    });

    test('wipes the device even when the server cannot be told', () async {
      await manager.download(recordingId: _recording, quality: StreamQuality.high);
      api.revokeFailure = const ApiFailure(ApiFailureKind.unreachable, 'No connection.');

      await manager.signOut();

      expect(vault.keys, isEmpty, reason: 'a failed call must never leave a usable key on a device being signed out');
      expect(await vault.all(), isEmpty);
    });
  });
}
