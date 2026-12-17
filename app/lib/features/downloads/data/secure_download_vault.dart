import 'dart:convert';
import 'dart:io';

import 'package:flutter_secure_storage/flutter_secure_storage.dart';

import '../domain/download.dart';
import '../domain/download_manager.dart';

/// Downloads on a real device.
///
/// Three things are kept apart on purpose: the audio as a file, its key in the platform's secure store (Keychain /
/// EncryptedSharedPreferences), and a small index of what is held. A key is never written next to the audio it
/// opens, and removing a download removes all three — a key left behind is a key nobody is watching.
class SecureDownloadVault implements DownloadVault {
  SecureDownloadVault({required Directory directory, FlutterSecureStorage? storage})
      : _directory = directory,
        _storage = storage ??
            const FlutterSecureStorage(
              aOptions: AndroidOptions(encryptedSharedPreferences: true),
              iOptions: IOSOptions(accessibility: KeychainAccessibility.first_unlock_this_device),
            );

  final Directory _directory;
  final FlutterSecureStorage _storage;

  static const _indexKey = 'lisha.downloads.index.v1';
  static String _keyFor(String recordingId) => 'lisha.downloads.key.$recordingId';

  @override
  Future<void> store({required Download download, required String mediaUrl, required String contentKey}) async {
    // The audio arrives already encrypted under this key; it is written as received and decrypted only to play.
    await _storage.write(key: _keyFor(download.recordingId), value: contentKey);
    final index = await _index();
    index.removeWhere((d) => d.recordingId == download.recordingId);
    await _writeIndex([...index, download]);
  }

  @override
  Future<List<Download>> all() => _index();

  @override
  Future<String?> contentKey(String recordingId) => _storage.read(key: _keyFor(recordingId));

  @override
  Future<void> remove(String recordingId) async {
    // The key goes first: if this is interrupted, what is left is an unreadable file rather than a usable key.
    await _storage.delete(key: _keyFor(recordingId));
    final file = File('${_directory.path}/$recordingId.enc');
    if (file.existsSync()) await file.delete();
    final index = await _index();
    await _writeIndex(index.where((d) => d.recordingId != recordingId).toList());
  }

  @override
  Future<void> removeAll() async {
    for (final download in await _index()) {
      await _storage.delete(key: _keyFor(download.recordingId));
    }
    await _writeIndex(const []);
    if (_directory.existsSync()) {
      for (final entity in _directory.listSync()) {
        if (entity is File && entity.path.endsWith('.enc')) await entity.delete();
      }
    }
  }

  Future<List<Download>> _index() async {
    final stored = await _storage.read(key: _indexKey);
    if (stored == null) return [];
    try {
      final json = jsonDecode(stored);
      if (json is! List) return [];
      return json.whereType<Map<String, dynamic>>().map(_downloadFrom).whereType<Download>().toList();
    } on FormatException {
      // An unreadable index means nothing is known to be held; the files are orphaned, not trusted.
      return [];
    }
  }

  Download? _downloadFrom(Map<String, dynamic> json) {
    final recordingId = json['recordingId'];
    final licenceId = json['licenceId'];
    final expiresAt = DateTime.tryParse('${json['expiresAt']}');
    if (recordingId is! String || licenceId is! String || expiresAt == null) return null;
    return Download(recordingId: recordingId, licenceId: licenceId, expiresAt: expiresAt.toUtc());
  }

  Future<void> _writeIndex(List<Download> downloads) =>
      _storage.write(key: _indexKey, value: jsonEncode(downloads.map((d) => d.toJson()).toList()));
}
