package echo.music.iad1tya.data.sources.extra

import android.util.Base64
import com.music.echo.extensions.AddonStreamResponse
import com.music.echo.extensions.TrackMatcher
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

data class ExtraStreamResult(
  val url: String,
  val sourceName: String,
  val qualityLabel: String,
  val codec: String,
)

/**
 * Built-in extra audio source (JioSaavn). Monochrome source removed in KD Music v1.0.5
 * (its UI was removed in v1.0.3 and it was forced off).
 * Uses Echo's OkHttp + kotlinx.serialization stack with no external account required.
 */
object ExtraAudioSources {
  private val json = Json { ignoreUnknownKeys = true }

  private val httpClient =
    OkHttpClient.Builder()
      .connectTimeout(10, TimeUnit.SECONDS)
      .readTimeout(20, TimeUnit.SECONDS)
      .build()

  private const val SAAVN_API = "https://www.jiosaavn.com/api.php"
  private const val SAAVN_MEDIA_KEY = "38346591"
  private const val USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

  suspend fun testJioSaavn(): Result<String> =
    withContext(Dispatchers.IO) {
      runCatching {
        val url =
          "$SAAVN_API?__call=search.getResults&_format=json&_marker=0&api_version=4&ctx=android&p=1&n=1&q=test"
        val req =
          Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .header("Cookie", "explicit_content=1")
            .build()
        httpClient.newCall(req).execute().use { resp ->
          if (!resp.isSuccessful) error("HTTP ${resp.code}")
          "JioSaavn reachable (AAC up to 320 kbps)"
        }
      }
    }

  suspend fun resolveAsAddonStream(
    title: String?,
    artist: String?,
    durationMs: Long? = null,
    enableJioSaavn: Boolean,
  ): AddonStreamResponse? {
    val result =
      resolveStream(
        title = title.orEmpty(),
        artist = artist.orEmpty(),
        durationMs = durationMs,
        enableJioSaavn = enableJioSaavn,
      ) ?: return null
    val isFlac = result.codec.equals("FLAC", ignoreCase = true)
    return AddonStreamResponse(
      url = result.url,
      format = if (isFlac) "flac" else "aac",
      quality = result.qualityLabel,
      streamQuality = result.qualityLabel,
      audioQuality = if (isFlac) "LOSSLESS" else "HIGH",
      codec = result.codec,
    )
  }

  suspend fun resolveStream(
    title: String,
    artist: String,
    durationMs: Long? = null,
    enableJioSaavn: Boolean,
  ): ExtraStreamResult? =
    withContext(Dispatchers.IO) {
      if (title.isBlank() || artist.isBlank()) return@withContext null
      val queries = TrackMatcher.buildSearchQueries(title, artist)
      if (queries.isEmpty()) return@withContext null

      if (enableJioSaavn) {
        resolveJioSaavn(queries, durationMs)?.let { return@withContext it }
      }
      null
    }

  private fun resolveJioSaavn(
    queries: List<Triple<String, String, String>>,
    durationMs: Long?,
  ): ExtraStreamResult? =
    runCatching {
      var matchedSong: JsonObject? = null
      for ((query, wantTitle, wantArtist) in queries) {
        val url =
          "$SAAVN_API?__call=search.getResults&_format=json&_marker=0&api_version=4&ctx=android&p=1&n=5&q=${encode(query)}"
        val req =
          Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .header("Cookie", "explicit_content=1")
            .build()
        val body =
          httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
          } ?: continue

        val root = json.parseToJsonElement(body) as? JsonObject ?: continue
        val results = root["results"] as? JsonArray ?: continue
        val candidates =
          results.mapNotNull { el ->
            val song = el as? JsonObject ?: return@mapNotNull null
            val more = song["more_info"] as? JsonObject ?: return@mapNotNull null
            val encrypted =
              (more["encrypted_media_url"] as? JsonPrimitive)?.contentOrNull?.takeIf {
                it.isNotBlank()
              } ?: return@mapNotNull null
            if (decryptSaavnUrl(encrypted) == null) return@mapNotNull null

            val songTitle =
              decodeHtmlEntities(
                (song["title"] as? JsonPrimitive)?.contentOrNull
                  ?: (song["song"] as? JsonPrimitive)?.contentOrNull
                  ?: return@mapNotNull null,
              )
            val songArtist = decodeHtmlEntities(extractSaavnArtist(song, more))
            val durSec =
              (more["duration"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: (more["duration"] as? JsonPrimitive)?.intOrNull
            TrackMatcher.MatchCandidate(song, songTitle, songArtist, durSec)
          }
        matchedSong = TrackMatcher.selectBestMatch(candidates, wantTitle, wantArtist, durationMs)
        if (matchedSong != null) break
      }

      val song = matchedSong ?: return@runCatching null
      val more = song["more_info"] as? JsonObject ?: return@runCatching null
      val encrypted =
        (more["encrypted_media_url"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
          ?: return@runCatching null
      val decrypted = decryptSaavnUrl(encrypted) ?: return@runCatching null
      val has320 =
        (more["320kbps"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true)
      val bestUrl = if (has320) upgradeSaavnBitrate(decrypted, 320) else decrypted
      ExtraStreamResult(
        url = bestUrl,
        sourceName = "JioSaavn",
        qualityLabel = if (has320) "AAC 320" else "AAC 160",
        codec = "AAC",
      )
    }.getOrNull()

  private fun extractSaavnArtist(song: JsonObject, more: JsonObject): String {
    val artistMap = more["artistMap"] as? JsonObject
    val primary = artistMap?.get("primary_artists") as? JsonArray
    val primaryNames =
      primary
        ?.mapNotNull { el ->
          ((el as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull?.takeIf {
            it.isNotBlank()
          }
        }
        .orEmpty()
    if (primaryNames.isNotEmpty()) return primaryNames.joinToString(", ")

    val singers = (more["singers"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    if (singers != null) return singers

    return (song["subtitle"] as? JsonPrimitive)?.contentOrNull.orEmpty()
  }

  private fun decodeHtmlEntities(value: String): String =
    value
      .replace("&amp;", "&")
      .replace("&quot;", "\"")
      .replace("&#039;", "'")
      .replace("&apos;", "'")
      .replace("&lt;", "<")
      .replace("&gt;", ">")

  private fun decryptSaavnUrl(encrypted: String): String? =
    runCatching {
      val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
      cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(SAAVN_MEDIA_KEY.toByteArray(), "DES"))
      val rawBytes = Base64.decode(encrypted.trim(), Base64.DEFAULT)
      String(cipher.doFinal(rawBytes), Charsets.UTF_8).trim()
    }.getOrNull()?.takeIf { it.startsWith("http") }

  private fun upgradeSaavnBitrate(url: String, kbps: Int): String {
    val pattern = Regex("_(12|48|96|160|320)\\.(mp4|m4a|aac|mp3)(?=[?#]|$)", RegexOption.IGNORE_CASE)
    val match = pattern.find(url) ?: return url
    val candidate = url.replaceRange(match.range, "_$kbps.${match.groupValues[2]}")
    val req =
      Request.Builder()
        .url(candidate)
        .header("User-Agent", USER_AGENT)
        .header("Range", "bytes=0-1")
        .build()
    val ok = runCatching { httpClient.newCall(req).execute().use { it.isSuccessful } }.getOrDefault(false)
    return if (ok) candidate else url
  }

  private fun encode(text: String): String =
    URLEncoder.encode(text, "UTF-8").replace("+", "%20")
}
