package echo.music.iad1tya.utils

import android.content.Context

/** KD Music has one launcher icon; alternate upstream icons were removed. */
enum class AppIconType(val value: Int) {
  DEFAULT(0)
}

object IconUtils {
  fun setIcon(context: Context, iconType: AppIconType) {
    // No-op: only the default KD Music icon exists.
  }
}
