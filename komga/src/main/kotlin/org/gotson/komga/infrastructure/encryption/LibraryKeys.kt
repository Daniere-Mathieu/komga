package org.gotson.komga.infrastructure.encryption

import org.gotson.komga.domain.model.BookEncryptionException
import org.springframework.stereotype.Component
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists

/**
 * Finds the [LibraryKey] needed to read encrypted books.
 */
@Component
class LibraryKeys(
  encryptionKeys: EncryptionKeys,
) {
  private val passphrases = listOfNotNull(encryptionKeys.current, encryptionKeys.previous)
  private val keys = ConcurrentHashMap<String, LibraryKey>()

  /**
   * Whether a passphrase is configured. If not, no encrypted book can be read.
   */
  val hasPassphrase = passphrases.isNotEmpty()

  /**
   * Gets the key with the given [keyId], from the first matching key file in the parent directories of the [book].
   */
  fun getKey(
    book: Path,
    keyId: String,
  ): LibraryKey =
    keys[keyId]
      ?: findKeyFiles(book).firstOrNull { LibraryKey.readId(it) == keyId }?.let { load(it) }
      ?: throw BookEncryptionException("Book is encrypted, but its library key was not found. The file '${LibraryKey.KEY_FILE}' may be missing from the library: $book")

  /**
   * Loads the key from a [keyFile], so that it can be used for any book encrypted with it.
   */
  fun load(keyFile: Path): LibraryKey {
    if (!hasPassphrase) throw BookEncryptionException("Books are encrypted, but no encryption key is configured: $keyFile")
    val key =
      passphrases.firstNotNullOfOrNull { LibraryKey.unwrap(keyFile, it) }
        ?: throw BookEncryptionException("The library key cannot be opened with the configured encryption key: $keyFile")
    keys[key.id] = key
    return key
  }

  /**
   * Finds the key files that apply to the [path], starting from the closest.
   */
  fun findKeyFiles(path: Path): Sequence<Path> =
    generateSequence(path.toAbsolutePath().normalize()) { it.parent }
      .map { it.resolve(LibraryKey.KEY_FILE) }
      .filter { it.exists() }
}
