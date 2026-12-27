package org.gotson.komga.domain.service

import io.github.oshai.kotlinlogging.KotlinLogging
import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.domain.model.CodedException
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.ProtectedLibraryKey
import org.gotson.komga.domain.persistence.LibraryKeyRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.gotson.komga.infrastructure.encryption.LibraryKeys
import org.springframework.stereotype.Service
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.useDirectoryEntries
import kotlin.io.path.writeText

private val logger = KotlinLogging.logger {}

/**
 * Manages the keys used to encrypt the books of each library.
 *
 * Losing a key means losing the books, so:
 * - each key is stored twice: in a file at the root of the library, and in the database
 * - a new key is only generated when encryption is enabled for a library that never had any. If the key is missing
 *   later on, books are not written at all.
 */
@Service
class LibraryEncryptionLifecycle(
  private val libraryKeys: LibraryKeys,
  private val libraryKeyRepository: LibraryKeyRepository,
  private val libraryRepository: LibraryRepository,
) {
  /**
   * Prepares the [library] to store encrypted books. The existing key of the library is used if there is one.
   */
  @Synchronized
  fun enable(library: Library) {
    if (!libraryKeys.canProtect) throw BookEncryptionException("Books can only be encrypted if an encryption key is configured", "ERR_1041")

    val key =
      findKey(library)
        ?: LibraryKey.generate().also { logger.info { "Generated a new key to encrypt the books of library: ${library.name}" } }
    try {
      storeKey(library, key)
    } catch (e: IOException) {
      throw BookEncryptionException("Could not write '${LibraryKey.KEY_FILE}' in the library (${e.javaClass.simpleName}): ${library.path}", "ERR_1041")
    }
  }

  /**
   * Gets the key to use to write a book in the [library].
   *
   * Content that was encrypted always stays encrypted, even if encryption was later disabled for the [library].
   *
   * @param replaces the existing book that will be replaced
   * @return the key, or null if the book should not be encrypted
   */
  fun getKeyForWriting(
    library: Library,
    replaces: Path? = null,
  ): LibraryKey? =
    if (library.encryptBooks)
      findKey(library) ?: throw BookEncryptionException("The library key is missing, books cannot be encrypted. Restore the file '${LibraryKey.KEY_FILE}' in the library: ${library.path}", "ERR_1041")
    else
      replaces?.let { libraryKeys.getKeyOf(it) }

  /**
   * Protects all the keys with the current encryption key.
   */
  fun synchronizeKeys() {
    val storedKeys = libraryKeyRepository.findAll()
    if (!libraryKeys.canProtect) {
      if (storedKeys.isNotEmpty())
        logger.warn { "Some libraries may contain encrypted books, which stay encrypted when encryption is disabled. Do not lose the encryption key, or the books cannot be recovered" }
      return
    }

    storedKeys.filterNot { libraryKeys.isUpToDate(it.content) }.forEach {
      try {
        libraryKeyRepository.save(it.copy(content = libraryKeys.protect(libraryKeys.unlock(it.content, "database"))))
        logger.info { "Library key is now protected by the new encryption key: ${it.id}" }
      } catch (e: CodedException) {
        logger.error { "Library key cannot be protected by the current encryption key: ${it.id} (${e.message})" }
      }
    }

    libraryRepository.findAll().forEach { synchronizeKey(it) }
  }

  /**
   * Makes sure that the key of the [library] is in the database and in the library, and protected with the current encryption key.
   */
  @Synchronized
  fun synchronizeKey(library: Library) {
    if (!libraryKeys.canProtect) return
    try {
      // the directory is empty if the volume is not mounted
      if (!library.path.isDirectory() || library.path.useDirectoryEntries { it.none() }) return
      val key = findKey(library)
      if (key != null)
        storeKey(library, key)
      else if (library.encryptBooks)
        logger.error { "The library key is missing, new books cannot be encrypted. Restore the file '${LibraryKey.KEY_FILE}' in the library: ${library.path}" }
    } catch (e: IOException) {
      logger.error(e) { "Could not write the library key in the library: ${library.path}" }
    } catch (e: CodedException) {
      logger.error { "Could not check the library key: ${e.message}" }
    }
  }

  private fun findKey(library: Library): LibraryKey? =
    libraryKeys.getKeyFromDirectory(library.path)
      ?: libraryKeyRepository.findLastByLibraryIdOrNull(library.id)?.let { libraryKeys.unlock(it.content, "database") }

  private fun storeKey(
    library: Library,
    key: LibraryKey,
  ) {
    val storedKey = libraryKeyRepository.findByIdOrNull(key.id)
    val content = storedKey?.content?.takeIf { libraryKeys.isUpToDate(it) } ?: libraryKeys.protect(key)
    val updatedKey = ProtectedLibraryKey(key.id, library.id, content)
    if (storedKey != updatedKey) libraryKeyRepository.save(updatedKey)

    val keyFile = library.path.resolve(LibraryKey.KEY_FILE)
    if (!keyFile.exists() || keyFile.readText() != content) {
      logger.info { "Writing library key: $keyFile" }
      writeKeyFile(keyFile, content)
    }
  }

  private fun writeKeyFile(
    keyFile: Path,
    content: String,
  ) {
    val temporaryFile = keyFile.resolveSibling("${LibraryKey.KEY_FILE}.tmp")
    try {
      temporaryFile.writeText(content)
      FileChannel.open(temporaryFile, StandardOpenOption.WRITE).use { it.force(true) }
      temporaryFile.moveTo(keyFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
      temporaryFile.deleteIfExists()
    }
  }
}
