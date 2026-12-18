package echo.music.iad1tya.playback

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/**
 * Stub: audio export (Export as MP3) and FFmpeg were removed in KD Music v1.0.4 to shrink the APK.
 * Offline download inside the app is unaffected. Kept so manifest/menu references compile; all
 * entry points are no-ops and the export menu items are no longer shown.
 */
class AudioExportService : Service() {
  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    stopSelf()
    return START_NOT_STICKY
  }

  companion object {
    fun cancelAll(context: Context) {}

    fun start(
      context: Context,
      songId: String,
      songTitle: String,
      songArtist: String,
      songAlbum: String,
      artworkUrl: String,
      targetDirectoryUri: String,
    ) {}
  }
}
