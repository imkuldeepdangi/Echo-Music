package echo.music.iad1tya.playback.audio

import java.io.Closeable

/** Where a stretch of audio has a voice (singing, rap), as ms ranges from its start. */
fun interface VocalDetector {
  fun vocals(pcm: MonoPcm): List<LongRange>
}

/**
 * Stub: the Silero VAD model and ONNX Runtime were removed in KD Music v1.0.4 (Automix removed to
 * shrink the APK). Kept so existing callers/tests compile; finds no vocal ranges.
 */
class SileroVocalDetector(model: ByteArray) : VocalDetector, Closeable {
  override fun vocals(pcm: MonoPcm): List<LongRange> = emptyList()

  override fun close() {}
}
