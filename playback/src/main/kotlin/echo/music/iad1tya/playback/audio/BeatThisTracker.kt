package echo.music.iad1tya.playback.audio

import java.io.Closeable

/** Beats and first beats of bars found in a stretch of audio, in ms from its start. */
class TrackedBeats(val beatsMs: DoubleArray, val downbeatsMs: DoubleArray)

/** Finds the beats of a stretch of audio. */
fun interface BeatTracker {
  fun track(pcm: MonoPcm): TrackedBeats?
}

/**
 * Stub: the Beat This! ONNX model and ONNX Runtime were removed in KD Music v1.0.4 (Automix
 * removed to shrink the APK). Kept so existing callers/tests compile; always returns null, so
 * analysis falls back to onset statistics.
 */
class BeatThisTracker(melModel: ByteArray, beatModel: ByteArray) : BeatTracker, Closeable {
  override fun track(pcm: MonoPcm): TrackedBeats? = null

  override fun close() {}
}
