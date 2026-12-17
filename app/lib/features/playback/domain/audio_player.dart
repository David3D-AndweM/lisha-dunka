/// What this app needs of an audio player, kept as a port so the listening rules can be tested without a device
/// and so the engine (just_audio, platform players) can change without touching them.
abstract interface class AudioPlayer {
  /// Plays an HLS manifest. The URL is already signed by the server; this app never builds one.
  Future<void> play(String url);

  Future<void> stop();

  /// How far into the recording playback has reached.
  Stream<Duration> get positions;

  /// Fires when the recording plays to its end.
  Stream<void> get completions;

  Future<void> dispose();
}
