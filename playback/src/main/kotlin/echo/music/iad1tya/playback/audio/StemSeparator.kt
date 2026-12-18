package echo.music.iad1tya.playback.audio

import java.io.Closeable

/**
 * Stub: stem separation models and ONNX Runtime were removed in KD Music v1.0.4 (Automix removed
 * to shrink the APK). Kept so existing callers/tests compile; always returns null.
 */
class StemSeparator(models: Map<Stem, ByteArray>) : Closeable {

  enum class Stem { VOCALS, DRUMS, BASS, OTHER }

  fun separate(
    left: FloatArray,
    right: FloatArray,
    shouldCancel: () -> Boolean = { false },
  ): Map<Stem, Array<FloatArray>>? = null

  override fun close() {}
}
