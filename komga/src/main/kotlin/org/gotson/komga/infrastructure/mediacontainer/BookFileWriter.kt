package org.gotson.komga.infrastructure.mediacontainer

import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.springframework.stereotype.Component
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.path.deleteIfExists
import kotlin.io.path.outputStream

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
   * Encrypts the [source] to a new temporary file inside the [directory]. The temporary file is ignored by library scans.
   *
   * The encrypted file is read again and compared to the [source], so that the [source] can be safely deleted afterwards.
   */
  fun encryptToTemporaryFile(
    source: Path,
    directory: Path,
    key: LibraryKey,
  ): Path {
    val temporaryFile = directory.resolve(".${UUID.randomUUID()}.komga-partial")
    try {
      val sourceDigest = MessageDigest.getInstance("SHA-256")
      DigestInputStream(bookFileReader.openStream(source), sourceDigest).use { input ->
        key.encrypt(temporaryFile.outputStream(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)).use { input.copyTo(it, BUFFER_SIZE) }
      }
      // make sure that everything is on the disk
      FileChannel.open(temporaryFile, StandardOpenOption.WRITE).use { it.force(true) }

      val encryptedDigest = MessageDigest.getInstance("SHA-256")
      key.open(temporaryFile).use { DigestInputStream(Channels.newInputStream(it), encryptedDigest).readAll() }
      if (!MessageDigest.isEqual(sourceDigest.digest(), encryptedDigest.digest())) throw BookEncryptionException("Encrypted book is different from the original: $source", "ERR_1041")
      return temporaryFile
    } catch (e: Exception) {
      temporaryFile.deleteIfExists()
      throw e
    }
  }

  private fun InputStream.readAll() {
    val buffer = ByteArray(BUFFER_SIZE)
    while (read(buffer) >= 0) Unit
  }
}
