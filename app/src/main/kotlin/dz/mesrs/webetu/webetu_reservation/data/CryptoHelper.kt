package dz.mesrs.webetu.webetu_reservation.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pure Kotlin RFC 4648 Base64 codec supporting API 24+ and plain JVM unit tests identically.
 */
object Base64Compat {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE_TABLE = IntArray(256) { -1 }.apply {
        for (i in ALPHABET.indices) {
            this[ALPHABET[i].code] = i
        }
        // Also accept URL-safe variants transparently if encountered
        this['-'.code] = 62
        this['_'.code] = 63
    }

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val hasB1 = i + 1 < data.size
            val hasB2 = i + 2 < data.size
            val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0
            val triplet = (b0 shl 16) or (b1 shl 8) or b2

            sb.append(ALPHABET[(triplet shr 18) and 0x3F])
            sb.append(ALPHABET[(triplet shr 12) and 0x3F])
            sb.append(if (hasB1) ALPHABET[(triplet shr 6) and 0x3F] else '=')
            sb.append(if (hasB2) ALPHABET[triplet and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    fun decode(input: String): ByteArray {
        if (input.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream((input.length * 3) / 4)
        var buffer = 0
        var bitsCollected = 0
        for (ch in input) {
            if (ch == '=') break
            if (ch.isWhitespace()) continue
            val code = ch.code
            if (code >= DECODE_TABLE.size) continue
            val val6 = DECODE_TABLE[code]
            if (val6 < 0) continue
            buffer = (buffer shl 6) or val6
            bitsCollected += 6
            if (bitsCollected >= 8) {
                bitsCollected -= 8
                out.write((buffer shr bitsCollected) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

interface SecretCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(stored: String): String
}

/**
 * Deterministic test cipher for plain JVM unit tests where AndroidKeyStore does not exist.
 */
class PlaintextTestCipher : SecretCipher {
    override fun encrypt(plaintext: String): String = plaintext
    override fun decrypt(stored: String): String = stored
}

/**
 * Encrypts sensitive strings (PROGRES passwords and session tokens) at rest using
 * an AES-256-GCM key backed by AndroidKeyStore.
 */
class AndroidKeyStoreCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : SecretCipher {

    override fun encrypt(plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        return try {
            encryptWithKey(plaintext, getOrCreateKey(forceRecreate = false))
        } catch (_: Exception) {
            encryptWithKey(plaintext, getOrCreateKey(forceRecreate = true))
        }
    }

    private fun encryptWithKey(plaintext: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return ENC_V1_PREFIX + Base64Compat.encode(combined)
    }

    override fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(ENC_V1_PREFIX)) {
            return stored
        }
        return try {
            val payload = Base64Compat.decode(stored.removePrefix(ENC_V1_PREFIX))
            if (payload.size <= GCM_IV_LENGTH) return ""
            val iv = payload.copyOfRange(0, GCM_IV_LENGTH)
            val ciphertext = payload.copyOfRange(GCM_IV_LENGTH, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(forceRecreate = false), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    @Synchronized
    private fun getOrCreateKey(forceRecreate: Boolean = false): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (forceRecreate) {
            runCatching { keyStore.deleteEntry(keyAlias) }
        } else {
            val existing = try {
                keyStore.getKey(keyAlias, null) as? SecretKey
            } catch (_: Exception) {
                runCatching { keyStore.deleteEntry(keyAlias) }
                null
            }
            if (existing != null) return existing
        }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "dz.mesrs.webetu.webetu_reservation.secrets_key_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val ENC_V1_PREFIX = "enc_v1:"
        const val GCM_IV_LENGTH = 12
        const val GCM_TAG_BITS = 128

        fun generateHexNonce(byteLength: Int = 16): String {
            val bytes = ByteArray(byteLength)
            SecureRandom().nextBytes(bytes)
            val hex = StringBuilder(byteLength * 2)
            for (b in bytes) {
                hex.append(String.format("%02x", b.toInt() and 0xFF))
            }
            return hex.toString()
        }
    }
}
