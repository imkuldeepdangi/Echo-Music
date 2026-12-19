package echo.music.iad1tya.utils

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts small secret strings (login cookie, API keys, tokens) at rest with an
 * AES-256-GCM key that never leaves the Android Keystore. No extra dependency.
 *
 * Stored form: `enc:v1:` + Base64(12-byte random IV || ciphertext+tag).
 * Values without the prefix are legacy plaintext: [decrypt] returns them as-is so
 * callers can migrate transparently by re-saving through [encrypt].
 *
 * The [context] string is bound as GCM additional authenticated data, so a
 * ciphertext copied to a different preference key will not decrypt there.
 *
 * Never log values passed to or returned from this object.
 */
object SecretCrypto {
  private const val TAG = "SecretCrypto"
  private const val PREFIX = "enc:v1:"
  private const val KEY_ALIAS = "kd_music_secret_key_v1"
  private const val TRANSFORMATION = "AES/GCM/NoPadding"
  private const val GCM_TAG_BITS = 128
  private const val IV_BYTES = 12

  fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)

  /**
   * Returns the encrypted form of [plain]. Empty and already-encrypted values are
   * returned unchanged. If the Keystore is unavailable the plaintext is returned
   * unchanged (and encryption retried on the next save) rather than failing the
   * caller's settings write; cloud/device-transfer backup of the store is excluded
   * in the backup rules as a second line of defence.
   */
  fun encrypt(plain: String, context: String): String {
    if (plain.isEmpty() || isEncrypted(plain)) return plain
    return try {
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
      cipher.updateAAD(context.toByteArray(Charsets.UTF_8))
      val iv = cipher.iv
      val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
      PREFIX + Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    } catch (e: Exception) {
      Log.w(TAG, "Encryption unavailable for $context, storing as-is for now", e)
      plain
    }
  }

  /**
   * Decrypts [value]. Legacy plaintext is returned as-is. Returns null only when
   * the value claims to be encrypted but cannot be decrypted (e.g. Keystore key
   * lost after a device restore) — callers must treat that as "no secret stored"
   * and must never use the ciphertext itself as a credential.
   */
  fun decrypt(value: String, context: String): String? {
    if (!isEncrypted(value)) return value
    return try {
      val raw = Base64.decode(value.removePrefix(PREFIX), Base64.NO_WRAP)
      if (raw.size <= IV_BYTES) return null
      val iv = raw.copyOfRange(0, IV_BYTES)
      val ciphertext = raw.copyOfRange(IV_BYTES, raw.size)
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
      cipher.updateAAD(context.toByteArray(Charsets.UTF_8))
      String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    } catch (e: Exception) {
      Log.w(TAG, "Could not decrypt stored secret for $context", e)
      null
    }
  }

  @Synchronized
  private fun getOrCreateKey(): SecretKey {
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
      return it.secretKey
    }
    val generator =
      KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(
      KeyGenParameterSpec.Builder(
          KEY_ALIAS,
          KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    )
    return generator.generateKey()
  }
}
