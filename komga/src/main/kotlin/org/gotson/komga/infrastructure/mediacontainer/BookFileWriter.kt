package org.gotson.komga.infrastructure.mediacontainer

import io.github.oshai.kotlinlogging.KotlinLogging
import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.springframework.stereotype.Component
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.path.deleteIfExists
import kotlin.io.path.fileAttributesViewOrNull
import kotlin.io.path.inputStream
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readAttributes
import kotlin.io.path.setLastModifiedTime

private val logger = KotlinLogging.logger {}
private const val BUFFER_SIZE = 65_536

/**
 * Writes the content of book files, encrypted or not.
 * Books should always be written using this class.
 */
@Component
class BookFileWriter(
  private val bookFileReader: BookFileReader,
) {
  /**
   * @param key the key to encrypt the book with, or null to not encrypt it
   */
  fun openStream(
    path: Path,
    key: LibraryKey?,
  ): OutputStream {
    val stream = path.outputStream()
    return try {
      key?.encrypt(stream) ?: stream
    } catch (e: Exception) {
      stream.close()
      throw e
    }
  }

  /**
   * Copies the content of the [source] to a temporary file next to the [target], encrypted with the [key], or not encrypted if it is null.
   * The temporary file is ignored by library scans.
   *
   * The temporary file is read again and compared to the [source], so that the [source] can be safely deleted afterwards.
   */
  fun copyToTemporaryFile(
    source: Path,
    target: Path,
    key: LibraryKey?,
  ): Path {
    val temporaryFile = getTemporaryFile(target)
    try {
      val sourceDigest = MessageDigest.getInstance("SHA-256")
      DigestInputStream(bookFileReader.openStream(source), sourceDigest).use { input ->
        openStream(temporaryFile, key).use { input.copyTo(it, BUFFER_SIZE) }
      }
      flushToDisk(temporaryFile)

      val copyDigest = MessageDigest.getInstance("SHA-256")
      DigestInputStream(key?.let { Channels.newInputStream(it.open(temporaryFile)) } ?: temporaryFile.inputStream(), copyDigest).use { it.readAll() }
      if (!MessageDigest.isEqual(sourceDigest.digest(), copyDigest.digest())) throw BookEncryptionException("Copy is different from the original: $source", "ERR_1041")
      return temporaryFile
    } catch (e: Exception) {
      temporaryFile.deleteIfExists()
      throw e
    }
  }

  /**
   * Writes the [content] to a temporary file next to the [target], encrypted with the [key], or not encrypted if it is null.
   * The temporary file is ignored by library scans.
   */
  fun writeToTemporaryFile(
    content: InputStream,
    target: Path,
    key: LibraryKey?,
  ): Path {
    val temporaryFile = getTemporaryFile(target)
    try {
      openStream(temporaryFile, key).use { content.copyTo(it, BUFFER_SIZE) }
      flushToDisk(temporaryFile)
      return temporaryFile
    } catch (e: Exception) {
      temporaryFile.deleteIfExists()
      throw e
    }
  }

  /**
   * The name is always the same for a [target], so that a file left by an interruption is replaced by the next attempt
   */
  private fun getTemporaryFile(target: Path): Path = target.resolveSibling(".${UUID.nameUUIDFromBytes(target.name.toByteArray())}.komga-partial")

  private fun flushToDisk(file: Path) {
    FileChannel.open(file, StandardOpenOption.WRITE).use { it.force(true) }
  }

  /**
   * Replaces a [book] by the same content, encrypted with the [key], or not encrypted if it is null.
   *
   * At any time, the [book] is either the original file, or the complete new one.
   */
  fun rewrite(
    book: Path,
    key: LibraryKey?,
  ) {
    val attributes = book.readAttributes<BasicFileAttributes>()
    val temporaryFile = copyToTemporaryFile(book, book, key)
    try {
      copyOwnership(book, temporaryFile)
      temporaryFile.setLastModifiedTime(attributes.lastModifiedTime())

      val currentAttributes = book.readAttributes<BasicFileAttributes>()
      if (currentAttributes.lastModifiedTime() != attributes.lastModifiedTime() || currentAttributes.size() != attributes.size())
        throw BookEncryptionException("Book was modified by another program, it is not replaced: $book", "ERR_1041")

      temporaryFile.moveTo(book, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
      temporaryFile.deleteIfExists()
    }
  }

  /**
   * Copies the permissions, group, and owner if possible. Only an administrator can usually change the owner.
   */
  private fun copyOwnership(
    source: Path,
    target: Path,
  ) {
    val from = source.fileAttributesViewOrNull<PosixFileAttributeView>() ?: return
    val to = target.fileAttributesViewOrNull<PosixFileAttributeView>() ?: return
    val attributes = from.readAttributes()
    val current = to.readAttributes()
    listOf(
      "group" to { if (current.group() != attributes.group()) to.setGroup(attributes.group()) },
      "owner" to { if (current.owner() != attributes.owner()) to.owner = attributes.owner() },
      // changing the owner may reset some permissions, so this needs to be last
      "permissions" to { to.setPermissions(attributes.permissions()) },
    ).forEach { (name, copy) ->
      try {
        copy()
      } catch (e: IOException) {
        logger.warn { "Could not keep the $name of the file: $source (${e.javaClass.simpleName})" }
      }
    }
  }

  private fun InputStream.readAll() {
    val buffer = ByteArray(BUFFER_SIZE)
    while (read(buffer) >= 0) Unit
  }
}
