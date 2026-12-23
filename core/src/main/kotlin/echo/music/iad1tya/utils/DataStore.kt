package echo.music.iad1tya.utils

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import echo.music.iad1tya.extensions.toEnum
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.properties.ReadOnlyProperty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private val Context.rawDataStore: DataStore<Preferences> by
  preferencesDataStore(name = "settings")

/**
 * Preference keys whose values are credentials and must never sit in the DataStore
 * file as plaintext: the YouTube login cookie and saved accounts, AI/translation
 * API keys, proxy credentials and third-party session tokens.
 */
private val SECRET_PREFERENCE_KEYS =
  setOf(
    "innerTubeCookie",
    "savedAccounts",
    "visitorData",
    "dataSyncId",
    "accountName",
    "accountEmail",
    "accountChannelHandle",
    "openRouterApiKey",
    "deeplApiKey",
    "proxyUsername",
    "proxyPassword",
    "listenTogetherSessionToken",
    "listenTogetherRoomCode",
    "discord_token",
    "discord_refresh_token",
    "lastfmSession",
    "listenbrainz_token",
  )

@Volatile private var wrappedDataStore: DataStore<Preferences>? = null
private val wrappedDataStoreLock = Any()

/**
 * The app settings store. Secret values (see [SECRET_PREFERENCE_KEYS]) are
 * transparently encrypted with a Keystore-backed key before they reach disk and
 * decrypted on read, so every existing caller — `dataStore.data`, `edit {}`,
 * `rememberPreference`, token login, AI Hub — keeps seeing plaintext while the
 * `settings.preferences_pb` file only ever holds ciphertext.
 *
 * Legacy plaintext secrets are migrated automatically: reads return them as-is,
 * and the first read (or any edit) rewrites them encrypted.
 */
val Context.dataStore: DataStore<Preferences>
  get() =
    wrappedDataStore
      ?: synchronized(wrappedDataStoreLock) {
        wrappedDataStore
          ?: EncryptedSecretsDataStore(applicationContext.rawDataStore).also {
            wrappedDataStore = it
          }
      }

private class EncryptedSecretsDataStore(
  private val delegate: DataStore<Preferences>,
) : DataStore<Preferences> {

  private val migrationScheduled = AtomicBoolean(false)

  /** Last decrypted snapshot, so synchronous get() reads do not re-read/re-decrypt. */
  @Volatile var latestPlain: Preferences? = null
    private set

  @Volatile private var lastStored: Preferences? = null
  @Volatile private var lastDecrypted: Preferences? = null

  override val data: Flow<Preferences> =
    delegate.data
      .map { stored ->
        if (stored.hasLegacyPlaintextSecret() && migrationScheduled.compareAndSet(false, true)) {
          // Rewrite once in the background so plaintext does not linger until the
          // next unrelated settings edit. updateData encrypts on the way through.
          CoroutineScope(Dispatchers.IO).launch {
            runCatching { updateData { it } }
              .onFailure { migrationScheduled.set(false) }
          }
        }
        stored.decryptSecrets().also { latestPlain = it }
      }
      .distinctUntilChanged()

  override suspend fun updateData(
    transform: suspend (t: Preferences) -> Preferences,
  ): Preferences {
    var plainResult: Preferences? = null
    delegate.updateData { stored ->
      val updated = transform(stored.decryptSecrets())
      plainResult = updated
      updated.encryptSecrets()
    }
    // Callers (e.g. edit {}) expect the preferences they wrote, i.e. plaintext.
    return (plainResult ?: data.first()).also { latestPlain = it }
  }

  private fun Preferences.hasLegacyPlaintextSecret(): Boolean =
    asMap().any { (key, value) ->
      key.name in SECRET_PREFERENCE_KEYS &&
        value is String &&
        value.isNotEmpty() &&
        !SecretCrypto.isEncrypted(value)
    }

  private fun Preferences.decryptSecrets(): Preferences {
    // Same stored snapshot as last time: reuse the decrypted copy instead of
    // decrypting every secret again on each read/emission.
    if (this == lastStored) lastDecrypted?.let { return it }
    val decrypted = decryptSecretsUncached()
    lastStored = this
    lastDecrypted = decrypted
    return decrypted
  }

  private fun Preferences.decryptSecretsUncached(): Preferences {
    val secrets =
      asMap().filterKeys { it.name in SECRET_PREFERENCE_KEYS }
    if (secrets.none { (_, value) -> value is String && SecretCrypto.isEncrypted(value) }) {
      return this
    }
    val mutable = toMutablePreferences()
    for ((key, value) in secrets) {
      if (value !is String || value.isEmpty()) continue
      // Undecryptable (e.g. restored on a new device without the Keystore key):
      // surface as empty so the user simply signs in / re-enters the key again,
      // instead of sending ciphertext as a cookie or API key.
      mutable[stringPreferencesKey(key.name)] =
        SecretCrypto.decrypt(value, key.name) ?: ""
    }
    return mutable
  }

  private fun Preferences.encryptSecrets(): Preferences {
    val secrets =
      asMap().filterKeys { it.name in SECRET_PREFERENCE_KEYS }
    if (
      secrets.none { (_, value) ->
        value is String && value.isNotEmpty() && !SecretCrypto.isEncrypted(value)
      }
    ) {
      return this
    }
    val mutable = toMutablePreferences()
    for ((key, value) in secrets) {
      if (value !is String || value.isEmpty()) continue
      mutable[stringPreferencesKey(key.name)] = SecretCrypto.encrypt(value, key.name)
    }
    return mutable
  }
}

operator fun <T> DataStore<Preferences>.get(key: Preferences.Key<T>): T? {
  // Fast path: a decrypted snapshot already exists, serve from memory instead
  // of blocking on a fresh DataStore read (and secret decryption) every time.
  (this as? EncryptedSecretsDataStore)?.latestPlain?.let { return it[key] }
  return runBlocking(Dispatchers.IO) {
    (try {
      data.first()[key]
    } catch (e: Exception) {
      null
    })
  }
}

fun <T> DataStore<Preferences>.get(
  key: Preferences.Key<T>,
  defaultValue: T,
): T = get(key) ?: defaultValue

fun <T> preference(
  context: Context,
  key: Preferences.Key<T>,
  defaultValue: T,
) =
  ReadOnlyProperty<Any?, T> { _, _ ->
    (try {
      context.dataStore[key]
    } catch (e: Exception) {
      null
    }) ?: defaultValue
  }

inline fun <reified T : Enum<T>> enumPreference(
  context: Context,
  key: Preferences.Key<String>,
  defaultValue: T,
) =
  ReadOnlyProperty<Any?, T> { _, _ ->
    (try {
        context.dataStore[key]
      } catch (e: Exception) {
        null
      })
      .toEnum(defaultValue)
  }
