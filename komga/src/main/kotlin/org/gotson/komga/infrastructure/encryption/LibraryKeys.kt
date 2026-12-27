package org.gotson.komga.infrastructure.encryption

import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.domain.persistence.LibraryKeyRepository
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * Finds the [LibraryKey] needed to read encrypted books, and protects them with the configured passphrase.
 *
 * Keys are stored in the library, and in the database if there is one.
 */
@Component
class LibraryKeys(
  encryptionKeys: EncryptionKeys,
  private val libraryKeyRepository: LibraryKeyRepository? = null,
) {
  private val currentPassphrase = encryptionKeys.current
  private val passphrases = listOfNotNull(encryptionKeys.current, encryptionKeys.previous)
  private val keys = ConcurrentHashMap<String, LibraryKey>()

  /**
   * Whether a passphrase is configured. If not, no encrypted book can be read.
   */
  val hasPassphrase = passphrases.isNotEmpty()

  /**
   * Whether keys can be protected. This is not the case if only the previous passphrase is configured.
   */
  val canProtect = currentPassphrase != null

  /**
   * Gets the key with the given [keyId], from the database, or from the first matching key file in the parent directories of the [path].
   */
  fun getKey(
    path: Path,
    keyId: String,
  ): LibraryKey =
    keys[keyId]
      ?: libraryKeyRepository?.findByIdOrNull(keyId)?.let { tryUnlock(it.content, "database") }
      ?: findKeyFiles(path).firstOrNull { LibraryKey.readId(it.readContent(), it.toString()) == keyId }?.let { load(it) }
      ?: throw BookEncryptionException("Book is encrypted, but its library key was not found. The file '${LibraryKey.KEY_FILE}' may be missing from the library: $path")

  /**
   * Gets the key used to encrypt a [book], or null if the [book] is not encrypted.
   */
  fun getKeyOf(book: Path): LibraryKey? = LibraryKey.readIdFromBook(book)?.let { getKey(book, it) }

  /**
   * Gets the key from the key file located in the [directory], or null if there is no key file.
   */
  fun getKeyFromDirectory(directory: Path): LibraryKey? {
    val keyFile = directory.resolve(LibraryKey.KEY_FILE)
    if (!keyFile.exists()) return null
    return getKey(directory, LibraryKey.readId(keyFile.readContent(), keyFile.toString()))
  }

  /**
   * Loads the key from a [keyFile], so that it can be used for any book encrypted with it.
   */
  fun load(keyFile: Path): LibraryKey = unlock(keyFile.readContent(), keyFile.toString())

  /**
   * Opens a protected key, so that it can be used for any book encrypted with it.
   *
   * @param origin where the key comes from, for error messages
   */
  fun unlock(
    content: String,
    origin: String,
  ): LibraryKey {
    if (!hasPassphrase) throw BookEncryptionException("Books are encrypted, but no encryption key is configured: $origin")
    return tryUnlock(content, origin) ?: throw BookEncryptionException("The library key cannot be opened with the configured encryption key: $origin")
  }

  private fun tryUnlock(
    content: String,
    origin: String,
  ): LibraryKey? = passphrases.firstNotNullOfOrNull { LibraryKey.unwrap(content, it, origin) }?.also { keys[it.id] = it }

  /**
   * Protects the [key] with the current passphrase.
   */
  fun protect(key: LibraryKey): String = key.wrap(currentPassphrase ?: throw BookEncryptionException("Books can only be encrypted if an encryption key is configured", "ERR_1041"))

  /**
   * Whether the [content] of a key is protected with the current passphrase, and not with the previous one.
   */
  fun isUpToDate(content: String): Boolean = currentPassphrase != null && LibraryKey.unwrap(content, currentPassphrase, "database") != null

  /**
   * Finds the key files that apply to the [path], starting from the closest.
   */
  fun findKeyFiles(path: Path): Sequence<Path> =
    generateSequence(path.toAbsolutePath().normalize()) { it.parent }
      .map { it.resolve(LibraryKey.KEY_FILE) }
      .filter { it.exists() }

  private fun Path.readContent(): String =
    try {
      readText()
    } catch (e: IOException) {
      throw BookEncryptionException("Could not read library key: $this (${e.javaClass.simpleName})")
    }
}
