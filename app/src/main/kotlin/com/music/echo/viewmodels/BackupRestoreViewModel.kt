package echo.music.iad1tya.viewmodels

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import echo.music.iad1tya.MainActivity
import echo.music.iad1tya.R
import echo.music.iad1tya.db.InternalDatabase
import echo.music.iad1tya.db.MusicDatabase
import echo.music.iad1tya.db.entities.ArtistEntity
import echo.music.iad1tya.db.entities.Song
import echo.music.iad1tya.db.entities.SongEntity
import echo.music.iad1tya.extensions.div
import echo.music.iad1tya.extensions.zipInputStream
import echo.music.iad1tya.extensions.zipOutputStream
import echo.music.iad1tya.playback.MusicService
import echo.music.iad1tya.playback.MusicService.Companion.PERSISTENT_QUEUE_FILE
import echo.music.iad1tya.utils.reportException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import javax.inject.Inject
import kotlin.system.exitProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

data class CsvImportState(
  val previewRows: List<List<String>> = emptyList(),
  val artistColumnIndex: Int = 0,
  val titleColumnIndex: Int = 1,
  val urlColumnIndex: Int = -1,
  val hasHeader: Boolean = true,
)

data class ConvertedSongLog(
  val title: String,
  val artists: String,
)

@HiltViewModel
class BackupRestoreViewModel
@Inject
constructor(
  val database: MusicDatabase,
) : ViewModel() {

  suspend fun backup(context: Context, uri: Uri) =
    withContext(Dispatchers.IO) {
      runCatching {
        context.applicationContext.contentResolver.openOutputStream(uri)?.use {
          it.buffered().zipOutputStream().use { outputStream ->
            (context.filesDir / "datastore" / SETTINGS_FILENAME).inputStream().buffered().use {
              inputStream ->
              outputStream.putNextEntry(ZipEntry(SETTINGS_FILENAME))
              inputStream.copyTo(outputStream)
            }
            database.checkpoint()
            FileInputStream(database.openHelper.writableDatabase.path).use { inputStream ->
              outputStream.putNextEntry(ZipEntry(InternalDatabase.DB_NAME))
              inputStream.copyTo(outputStream)
            }
          }
        }
      }
        .onSuccess {
          withContext(Dispatchers.Main) {
            Toast.makeText(context, R.string.backup_create_success, Toast.LENGTH_SHORT).show()
          }
        }
        .onFailure {
          reportException(it)
          withContext(Dispatchers.Main) {
            Toast.makeText(context, R.string.backup_create_failed, Toast.LENGTH_SHORT).show()
          }
        }
    }

  suspend fun restore(context: Context, uri: Uri) =
    withContext(Dispatchers.IO) {
      // Two-phase restore: extract + validate everything into temp files first,
      // and only touch the live settings/database once the whole archive is
      // known-good. An invalid file must never overwrite data or restart the app.
      val tempSettings = java.io.File(context.cacheDir, "temp_restore_settings")
      val tempDb = java.io.File(context.cacheDir, "temp_restore.db")
      tempSettings.delete()
      tempDb.delete()

      suspend fun fail(message: String) {
        tempSettings.delete()
        tempDb.delete()
        Timber.tag("RESTORE").e("Restore aborted: $message")
        withContext(Dispatchers.Main) {
          Toast.makeText(
              context,
              context.getString(R.string.restore_failed) + ": " + message,
              Toast.LENGTH_LONG,
            )
            .show()
        }
      }

      try {
        val raw =
          context.applicationContext.contentResolver.openInputStream(uri)
            ?: run {
              fail("Could not open the selected file.")
              return@withContext
            }

        var foundSettings = false
        var foundDb = false
        raw.use { input ->
          input.zipInputStream().use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
              when (entry.name) {
                SETTINGS_FILENAME -> {
                  java.io.FileOutputStream(tempSettings).use { zip.copyTo(it) }
                  foundSettings = tempSettings.length() > 0
                }
                InternalDatabase.DB_NAME -> {
                  java.io.FileOutputStream(tempDb).use { zip.copyTo(it) }
                  foundDb = tempDb.length() > 0
                }
                else -> Timber.tag("RESTORE").i("Skipping unexpected entry: ${entry.name}")
              }
              entry = zip.nextEntry
            }
          }
        }

        if (!foundSettings && !foundDb) {
          fail("This is not a valid KD Music backup file.")
          return@withContext
        }

        if (foundDb) {
          // SQLite magic header check before trusting the file as a database.
          val header = ByteArray(16)
          val read =
            java.io.FileInputStream(tempDb).use { it.read(header) }
          val magic = String(header, 0, maxOf(read, 0), Charsets.US_ASCII)
          if (!magic.startsWith("SQLite format 3")) {
            fail("Backup database is corrupted or not a KD Music database.")
            return@withContext
          }
          var backupVersion = 0
          runCatching {
            java.io.RandomAccessFile(tempDb, "r").use { raf ->
              raf.seek(60)
              backupVersion = raf.readInt()
            }
          }
          val currentVersion = database.openHelper.writableDatabase.version
          if (backupVersion > currentVersion) {
            fail("Backup is from a newer app version.")
            return@withContext
          }
        }

        // Archive validated: now apply.
        if (foundSettings) {
          val settingsFile = context.filesDir / "datastore" / SETTINGS_FILENAME
          settingsFile.parentFile?.mkdirs()
          tempSettings.copyTo(settingsFile, overwrite = true)
          java.io.File(context.filesDir, "clear_export_state").createNewFile()
        }
        if (foundDb) {
          val dbPath = database.openHelper.writableDatabase.path
          database.checkpoint()
          database.close()
          java.io.File(dbPath + "-wal").delete()
          java.io.File(dbPath + "-shm").delete()
          tempDb.copyTo(java.io.File(dbPath), overwrite = true)
        }
        tempSettings.delete()
        tempDb.delete()

        withContext(Dispatchers.Main) {
          Toast.makeText(context, "Backup restored. Restarting…", Toast.LENGTH_SHORT).show()
          context.stopService(Intent(context, MusicService::class.java))
          context.filesDir.resolve(PERSISTENT_QUEUE_FILE).delete()
          val restartIntent =
            Intent(context, MainActivity::class.java).apply {
              flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
          context.startActivity(restartIntent)
          exitProcess(0)
        }
      } catch (e: Exception) {
        reportException(e)
        fail("This backup file could not be read. Nothing was changed.")
      }
    }

  suspend fun previewCsvFile(context: Context, uri: Uri): CsvImportState =
    withContext(Dispatchers.IO) {
      var csvState = CsvImportState()
      runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
          stream.bufferedReader().useLines { linesSeq ->
            val rowsToPreviewRaw = linesSeq.take(6).toList()
            val previewRows = rowsToPreviewRaw.map { parseCsvLine(it) }
            val hasHeader = rowsToPreviewRaw.isNotEmpty() && rowsToPreviewRaw[0].contains(",")
            csvState =
              CsvImportState(
                previewRows = previewRows,
                hasHeader = hasHeader,
              )
          }
        }
      }
        .onFailure {
          reportException(it)
          withContext(Dispatchers.Main) {
            Toast.makeText(context, "Failed to preview CSV file", Toast.LENGTH_SHORT).show()
          }
        }
      csvState
    }

  suspend fun importPlaylistFromCsv(
    context: Context,
    uri: Uri,
    columnMapping: CsvImportState,
    onProgress: (Int) -> Unit = {},
    onLogUpdate: (List<ConvertedSongLog>) -> Unit = {},
  ): ArrayList<Song> =
    withContext(Dispatchers.IO) {
      val songs = arrayListOf<Song>()
      val recentLogs = mutableListOf<ConvertedSongLog>()

      runCatching {
        val totalLines =
          context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.bufferedReader().useLines { it.count() }
          } ?: 0

        context.contentResolver.openInputStream(uri)?.use { stream ->
          val startIndex = if (columnMapping.hasHeader) 1 else 0
          val linesToProcess = totalLines - startIndex

          stream.bufferedReader().useLines { linesSeq ->
            linesSeq.drop(startIndex).forEachIndexed { index, line ->
              val parts = parseCsvLine(line)

              if (parts.isNotEmpty()) {
                if (
                  columnMapping.artistColumnIndex < parts.size &&
                    columnMapping.titleColumnIndex < parts.size
                ) {
                  val title = parts[columnMapping.titleColumnIndex].trim()
                  val artistStr = parts[columnMapping.artistColumnIndex].trim()
                  val url =
                    if (
                      columnMapping.urlColumnIndex >= 0 && columnMapping.urlColumnIndex < parts.size
                    ) {
                      parts[columnMapping.urlColumnIndex].trim()
                    } else {
                      ""
                    }

                  if (title.isNotEmpty() && artistStr.isNotEmpty()) {
                    val artists =
                      artistStr
                        .split(";", ",")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .map { ArtistEntity(id = "", name = it) }

                    val mockSong =
                      Song(
                        song =
                          SongEntity(
                            id = "",
                            title = title,
                          ),
                        artists = artists,
                      )
                    songs.add(mockSong)

                    val logEntry =
                      ConvertedSongLog(
                        title = title,
                        artists = artists.joinToString(", ") { it.name },
                      )
                    recentLogs.add(0, logEntry)
                    if (recentLogs.size > 3) {
                      recentLogs.removeAt(recentLogs.size - 1)
                    }
                  }
                }
              }

              if (linesToProcess > 0) {
                if (index % 50 == 0 || index == linesToProcess - 1) {
                  val progress = ((index + 1) * 100) / linesToProcess
                  val currentLogs = recentLogs.toList()
                  withContext(Dispatchers.Main) {
                    onLogUpdate(currentLogs)
                    onProgress(progress.coerceIn(0, 99))
                  }
                }
              }
            }
          }
        }
      }
        .onFailure {
          reportException(it)
          Timber.tag("CSV_IMPORT").e(it, "CSV import failed")
          withContext(Dispatchers.Main) {
            Toast.makeText(context, "Failed to import CSV file", Toast.LENGTH_SHORT).show()
          }
        }

      withContext(Dispatchers.Main) {
        if (songs.isEmpty()) {
          Toast.makeText(
              context,
              "No songs found. Invalid file, or perhaps no song matches were found.",
              Toast.LENGTH_SHORT,
            )
            .show()
        }
      }

      songs
    }

  suspend fun importPlaylistFromCsv(context: Context, uri: Uri): ArrayList<Song> {
    return importPlaylistFromCsv(context, uri, CsvImportState())
  }

  private fun parseCsvLine(line: String): List<String> {
    val result = mutableListOf<String>()
    var current = StringBuilder()
    var inQuotes = false

    for (char in line) {
      when {
        char == '"' -> inQuotes = !inQuotes
        char == ',' && !inQuotes -> {
          result.add(current.toString())
          current = StringBuilder()
        }
        else -> current.append(char)
      }
    }
    result.add(current.toString())
    return result.map { it.trim().trim('"') }
  }

  suspend fun loadM3UOnline(
    context: Context,
    uri: Uri,
  ): ArrayList<Song> =
    withContext(Dispatchers.IO) {
      val songs = ArrayList<Song>()

      runCatching {
        context.applicationContext.contentResolver.openInputStream(uri)?.use { stream ->
          stream.bufferedReader().useLines { linesSeq ->
            val lines = linesSeq.iterator()
            if (lines.hasNext() && lines.next().startsWith("#EXTM3U")) {
              while (lines.hasNext()) {
                val rawLine = lines.next()
                if (rawLine.startsWith("#EXTINF:")) {
                  val artists =
                    rawLine
                      .substringAfter("#EXTINF:")
                      .substringAfter(',')
                      .substringBefore(" - ")
                      .split(';')
                  val title =
                    rawLine.substringAfter("#EXTINF:").substringAfter(',').substringAfter(" - ")

                  val mockSong =
                    Song(
                      song =
                        SongEntity(
                          id = "",
                          title = title,
                        ),
                      artists = artists.map { ArtistEntity("", it) },
                    )
                  songs.add(mockSong)
                }
              }
            }
          }
        }
      }

      withContext(Dispatchers.Main) {
        if (songs.isEmpty()) {
          Toast.makeText(
              context,
              "No songs found. Invalid file, or perhaps no song matches were found.",
              Toast.LENGTH_SHORT,
            )
            .show()
        }
      }

      songs
    }

  companion object {
    const val SETTINGS_FILENAME = "settings.preferences_pb"
  }
}
