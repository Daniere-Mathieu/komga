package org.gotson.komga.infrastructure.encryption

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import org.gotson.komga.domain.model.BookEncryptionException
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.HexFormat
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The random key used to encrypt the books of a library.
 *
 * The key is stored in the [KEY_FILE] at the root of the library, encrypted with the passphrase.
 * Changing the passphrase only requires to change the [KEY_FILE], and not every book.
 *
 * Format of an encrypted book:
 * - [MAGIC] (8 bytes)
 * - version (1 byte)
 * - identifier of the key (16 bytes)
 * - AES-256-GCM segments of [SEGMENT_SIZE], as defined by Tink's AesGcmHkdfStreaming. The first segment is shorter,
 *   so that the end of each segment is aligned to a multiple of [SEGMENT_SIZE]. The header is the associated data.
 */
class LibraryKey private constructor(
  val id: String,
  private val key: ByteArray,
) {
  private val header = MAGIC + VERSION + HexFormat.of().parseHex(id)
  private val streamingAead = AesGcmHkdfStreaming(key, "HmacSha256", 32, SEGMENT_SIZE, HEADER_SIZE)

  /**
   * Encrypts everything written to the returned stream. The stream must be closed for the content to be valid.
   */
  fun encrypt(destination: OutputStream): OutputStream {
    destination.write(header)
    return streamingAead.newEncryptingStream(destination, header)
  }

  /**
   * Opens an encrypted book for random access. The returned channel gives access to the original content.
   */
  fun open(book: Path): SeekableByteChannel {
    val channel = Files.newByteChannel(book)
    try {
      return streamingAead.newSeekableDecryptingChannel(channel, header)
    } catch (e: Exception) {
      channel.close()
      throw e
    }
  }

  /**
   * Returns the content of the [KEY_FILE] for this key, encrypted with the [passphrase].
   */
  fun wrap(passphrase: String): String {
    val salt = randomBytes(32)
    val nonce = randomBytes(NONCE_SIZE)
    val encryptedKey = cipher(Cipher.ENCRYPT_MODE, passphrase, salt, KeyDerivation.ITERATIONS, nonce, id).doFinal(key)
    return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(WrappedKey(VERSION.toInt(), id, KeyDerivation.ALGORITHM, KeyDerivation.ITERATIONS, salt, nonce, encryptedKey))
  }

  private class WrappedKey(
    val version: Int,
    val keyId: String,
    val kdf: String,
    val iterations: Int,
    val salt: ByteArray,
    val nonce: ByteArray,
    val encryptedKey: ByteArray,
  )

  companion object {
    const val KEY_FILE = ".komga-encryption"

    private const val VERSION: Byte = 1
    private const val KEY_ID_SIZE = 16
    private const val KEY_SIZE = 32
    private const val NONCE_SIZE = 12
    private const val TAG_SIZE = 16
    private const val MAX_ITERATIONS = 100_000_000
    private const val SEGMENT_SIZE = 65_536
    private val MAGIC = "KOMGAENC".toByteArray()
    private val HEADER_SIZE = MAGIC.size + 1 + KEY_ID_SIZE

    // size of the key, size of the salt, size of the nonce prefix
    private const val STREAM_HEADER_SIZE = 1 + 32 + 7

    private val mapper = jacksonObjectMapper()

    fun generate() = LibraryKey(HexFormat.of().formatHex(randomBytes(KEY_ID_SIZE)), randomBytes(KEY_SIZE))

    /**
     * Reads the identifier of the key from the [content] of a key file
     */
    fun readId(
      content: String,
      origin: String,
    ): String = readWrappedKey(content, origin).keyId

    /**
     * Reads the key from the [content] of a key file
     *
     * @return the key, or null if the [passphrase] is wrong
     */
    fun unwrap(
      content: String,
      passphrase: String,
      origin: String,
    ): LibraryKey? =
      with(readWrappedKey(content, origin)) {
        try {
          LibraryKey(keyId, cipher(Cipher.DECRYPT_MODE, passphrase, salt, iterations, nonce, keyId).doFinal(encryptedKey))
        } catch (_: GeneralSecurityException) {
          null
        }
      }

    /**
     * Reads the identifier of the key used to encrypt a [book]
     *
     * @return the identifier of the key, or null if the [book] is not encrypted
     */
    fun readIdFromBook(book: Path): String? {
      val header = Files.newByteChannel(book).use { channel -> ByteArray(HEADER_SIZE).also { if (channel.readFully(it) < HEADER_SIZE) return null } }
      if (!header.copyOf(MAGIC.size).contentEquals(MAGIC)) return null
      if (header[MAGIC.size] != VERSION) throw BookEncryptionException("Book is encrypted with an unsupported version (${header[MAGIC.size]}): $book")
      return HexFormat.of().formatHex(header, MAGIC.size + 1, HEADER_SIZE)
    }

    /**
     * Computes the size of the original book from the size of the encrypted one. This does not require the key.
     */
    fun originalSize(encryptedSize: Long): Long {
      val segments = (encryptedSize + SEGMENT_SIZE - 1) / SEGMENT_SIZE
      return (encryptedSize - HEADER_SIZE - STREAM_HEADER_SIZE - segments * TAG_SIZE).coerceAtLeast(0)
    }

    private fun readWrappedKey(
      content: String,
      origin: String,
    ): WrappedKey {
      val wrappedKey =
        try {
          mapper.readValue<WrappedKey>(content)
        } catch (e: IOException) {
          throw BookEncryptionException("Could not read library key: $origin (${e.javaClass.simpleName})")
        }
      if (wrappedKey.version != VERSION.toInt() || wrappedKey.kdf != KeyDerivation.ALGORITHM || wrappedKey.iterations !in 1..MAX_ITERATIONS || wrappedKey.salt.isEmpty())
        throw BookEncryptionException("Library key format is not supported: $origin")
      return wrappedKey
    }

    private fun cipher(
      mode: Int,
      passphrase: String,
      salt: ByteArray,
      iterations: Int,
      nonce: ByteArray,
      keyId: String,
    ): Cipher =
      Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(KeyDerivation.derive(passphrase, salt, KEY_SIZE, iterations), "AES"), GCMParameterSpec(TAG_SIZE * 8, nonce))
        updateAAD(keyId.toByteArray())
      }

    private fun randomBytes(size: Int) = ByteArray(size).also { SecureRandom().nextBytes(it) }
  }
}

/**
 * Reads until the [buffer] is full, or the end of the channel is reached.
 *
 * @return the number of bytes read
 */
internal fun SeekableByteChannel.readFully(
  buffer: ByteArray,
  offset: Int = 0,
  length: Int = buffer.size,
): Int {
  val target = ByteBuffer.wrap(buffer, offset, length)
  while (target.hasRemaining() && position() < size()) {
    if (read(target) < 0) break
  }
  return length - target.remaining()
}
