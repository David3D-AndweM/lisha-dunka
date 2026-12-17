import 'dart:convert';
import 'dart:io';

import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:lisha_dunka/features/downloads/data/secure_download_vault.dart';
import 'package:lisha_dunka/features/downloads/domain/download.dart';

/// Stands in for the Keychain / EncryptedSharedPreferences.
class _MemorySecureStorage implements FlutterSecureStorage {
  final Map<String, String> values = {};

  @override
  Future<String?> read({required String key, dynamic iOptions, dynamic aOptions, dynamic lOptions, dynamic webOptions, dynamic mOptions, dynamic wOptions}) async =>
      values[key];

  @override
  Future<void> write({required String key, required String? value, dynamic iOptions, dynamic aOptions, dynamic lOptions, dynamic webOptions, dynamic mOptions, dynamic wOptions}) async {
    if (value == null) {
      values.remove(key);
    } else {
      values[key] = value;
    }
  }

  @override
  Future<void> delete({required String key, dynamic iOptions, dynamic aOptions, dynamic lOptions, dynamic webOptions, dynamic mOptions, dynamic wOptions}) async {
    values.remove(key);
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

void main() {
  late Directory directory;
  late _MemorySecureStorage storage;
  late SecureDownloadVault vault;

  setUp(() {
    directory = Directory.systemTemp.createTempSync('lisha-downloads-test');
    storage = _MemorySecureStorage();
    vault = SecureDownloadVault(directory: directory, storage: storage);
  });

  tearDown(() => directory.deleteSync(recursive: true));

  Download download(String recordingId) =>
      Download(recordingId: recordingId, licenceId: 'lic-$recordingId', expiresAt: DateTime.now().toUtc().add(const Duration(days: 30)));

  test('the key goes to the secure store, and never into the index beside it', () async {
    await vault.store(download: download('r1'), mediaUrl: 'https://cdn.test/r1', contentKey: 'the-key');

    expect(await vault.contentKey('r1'), 'the-key');
    final index = storage.values.entries.firstWhere((e) => e.key.contains('index')).value;
    expect(index, isNot(contains('the-key')), reason: 'the index describes downloads; it must not carry their keys');
    expect(jsonDecode(index), isA<List<dynamic>>());
  });

  test('removing a download takes its key and its file with it', () async {
    final file = File('${directory.path}/r1.enc')..writeAsStringSync('encrypted-audio');
    await vault.store(download: download('r1'), mediaUrl: 'https://cdn.test/r1', contentKey: 'the-key');

    await vault.remove('r1');

    expect(await vault.contentKey('r1'), isNull);
    expect(file.existsSync(), isFalse);
    expect(await vault.all(), isEmpty);
  });

  test('wiping leaves no key, no file and no record behind', () async {
    File('${directory.path}/r1.enc').writeAsStringSync('a');
    File('${directory.path}/r2.enc').writeAsStringSync('b');
    await vault.store(download: download('r1'), mediaUrl: 'u', contentKey: 'k1');
    await vault.store(download: download('r2'), mediaUrl: 'u', contentKey: 'k2');

    await vault.removeAll();

    expect(await vault.all(), isEmpty);
    expect(await vault.contentKey('r1'), isNull);
    expect(await vault.contentKey('r2'), isNull);
    expect(directory.listSync().where((e) => e.path.endsWith('.enc')), isEmpty);
    expect(storage.values.values.any((v) => v.contains('k1') || v.contains('k2')), isFalse);
  });

  test('an index that cannot be read is treated as holding nothing, not as a crash on launch', () async {
    storage.values['lisha.downloads.index.v1'] = 'not json at all';
    expect(await vault.all(), isEmpty);
  });

  test('what is stored survives being read back', () async {
    await vault.store(download: download('r1'), mediaUrl: 'u', contentKey: 'k');
    final held = await vault.all();
    expect(held.single.recordingId, 'r1');
    expect(held.single.licenceId, 'lic-r1');
  });
}
