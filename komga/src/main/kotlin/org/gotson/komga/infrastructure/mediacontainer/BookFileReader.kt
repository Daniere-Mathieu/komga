package org.gotson.komga.infrastructure.mediacontainer

import com.github.junrar.Archive
import com.github.junrar.UnrarCallback
import com.github.junrar.io.SeekableReadOnlyByteChannel
import com.github.junrar.volume.Volume
import com.github.junrar.volume.VolumeManager
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.pdfbox.Loader
import org.apache.pdfbox.io.RandomAccessRead
import org.apache.pdfbox.io.RandomAccessReadView
import org.apache.pdfbox.pdmodel.PDDocument
import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.gotson.komga.infrastructure.encryption.LibraryKeys
import org.gotson.komga.infrastructure.encryption.readFully
import org.springframework.core.io.AbstractResource
import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.Resource
import org.springframework.stereotype.Component
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.inputStream
import kotlin.io.path.name

/**
 * Gives access to the content of book files, whether they are encrypted or not.
 * Books should always be read using this class.
 *
 * Encrypted books are decrypted on the fly, the decrypted content is never written to disk.
 */
@Component
class BookFileReader(
  private val libraryKeys: LibraryKeys,
) {
  /**
   * Whether encrypted books could be read at all with the current configuration.
   */
  val canDecrypt = libraryKeys.hasPassphrase

  /**
   * Whether the [directory], or one of its parents, contains a library key. If not, its books cannot be encrypted.
   */
  fun mayContainEncryptedBooks(directory: Path): Boolean = libraryKeys.findKeyFiles(directory).any()

  /**
   * Whether the book is encrypted. This does not require the key.
   */
  fun isEncrypted(path: Path): Boolean =
    try {
      getKeyId(path) != null
    } catch (_: BookEncryptionException) {
      // encrypted with an unsupported version
      true
    }

  /**
   * Size of the original book. This does not require the key.
   */
  fun getSize(path: Path): Long = if (isEncrypted(path)) LibraryKey.originalSize(path.fileSize()) else path.fileSize()

  fun openStream(path: Path): InputStream = openEncrypted(path)?.let { Channels.newInputStream(it) } ?: path.inputStream()

  fun openChannel(path: Path): SeekableByteChannel = openEncrypted(path) ?: Files.newByteChannel(path)

  fun openZip(
    path: Path,
    configure: ZipFile.Builder.() -> Unit = {},
  ): ZipFile {
    val channel =
      openEncryptedIfConfigured(path) ?: return ZipFile
        .builder()
        .setPath(path)
        .apply(configure)
        .get()
    return channel.closeOnError {
      ZipFile
        .builder()
        .setSeekableByteChannel(channel)
        .apply(configure)
        .get()
    }
  }

  fun openRar(path: Path): Archive {
    val channel = openEncryptedIfConfigured(path) ?: return Archive(path.toFile())
    return channel.closeOnError { Archive(SingleVolume(BufferedChannel(channel)), null as UnrarCallback?, null) }
  }

  fun openPdf(path: Path): PDDocument {
    val channel = openEncryptedIfConfigured(path) ?: return Loader.loadPDF(path.toFile())
    return channel.closeOnError { Loader.loadPDF(PdfSource(BufferedChannel(channel))) }
  }

  fun getResource(path: Path): Resource = if (isEncrypted(path)) EncryptedBookResource(path) else FileSystemResource(path)

  /**
   * Pages are read very often, so the header of the file is only checked if there is a chance that it is encrypted.
   */
  private fun openEncryptedIfConfigured(path: Path): SeekableByteChannel? = if (canDecrypt) openEncrypted(path) else null

  private fun openEncrypted(path: Path): SeekableByteChannel? = getKeyId(path)?.let { libraryKeys.getKey(path, it).open(path) }

  private fun getKeyId(path: Path): String? =
    try {
      LibraryKey.readIdFromBook(path)
    } catch (_: NoSuchFileException) {
      null
    } catch (_: AccessDeniedException) {
      null
    }

  private inline fun <R> SeekableByteChannel.closeOnError(block: () -> R): R =
    try {
      block()
    } catch (e: Throwable) {
      close()
      throw e
    }

  private inner class EncryptedBookResource(
    private val path: Path,
  ) : AbstractResource() {
    override fun exists(): Boolean = path.exists()

    override fun getFilename(): String = path.name

    override fun getDescription(): String = "encrypted book [$path]"

    // opens the book, to make sure that it can be decrypted before starting a response
    override fun contentLength(): Long = openChannel(path).use { it.size() }

    override fun lastModified(): Long = Files.getLastModifiedTime(path).toMillis()

    override fun getInputStream(): InputStream = openStream(path)
  }
}

/**
 * Adds a buffer to a channel, to make small reads efficient.
 */
private class BufferedChannel(
  private val channel: SeekableByteChannel,
) {
  private val buffer = ByteArray(8192)
  private var bufferStart = 0L
  private var bufferSize = 0

  val size: Long = channel.size()
  var position = 0L
  var isClosed = false
    private set

  fun read(): Int {
    if (!fill()) return -1
    return buffer[(position++ - bufferStart).toInt()].toInt() and 0xFF
  }

  fun read(
    destination: ByteArray,
    offset: Int,
    length: Int,
  ): Int {
    if (length == 0) return 0
    if (position >= size) return -1
    var read = 0
    while (read < length && position < size) {
      val count =
        if (length - read >= buffer.size) {
          // large reads don't need the buffer
          channel.position(position)
          channel.readFully(destination, offset + read, length - read)
        } else {
          fill()
          val bufferOffset = (position - bufferStart).toInt()
          minOf(length - read, bufferSize - bufferOffset).also { buffer.copyInto(destination, offset + read, bufferOffset, bufferOffset + it) }
        }
      if (count <= 0) break
      read += count
      position += count
    }
    return read
  }

  fun close() {
    isClosed = true
    channel.close()
  }

  /**
   * Ensures that the buffer contains the current position
   *
   * @return false if the end of the channel is reached
   */
  private fun fill(): Boolean {
    if (position >= size) return false
    if (position < bufferStart || position >= bufferStart + bufferSize) {
      channel.position(position)
      bufferSize = channel.readFully(buffer)
      bufferStart = position
    }
    return bufferSize > 0
  }
}

private class SingleVolume(
  private val source: BufferedChannel,
) : VolumeManager {
  override fun nextVolume(
    archive: Archive?,
    lastVolume: Volume?,
  ): Volume? =
    if (lastVolume != null)
      null
    else
      object : Volume {
        override fun getChannel(): SeekableReadOnlyByteChannel = RarSource(source)

        override fun getLength(): Long = source.size

        override fun getArchive(): Archive? = archive
      }
}

private class RarSource(
  private val source: BufferedChannel,
) : SeekableReadOnlyByteChannel {
  override fun getPosition(): Long = source.position

  override fun setPosition(pos: Long) {
    source.position = pos
  }

  override fun read(): Int = source.read()

  override fun read(
    buffer: ByteArray,
    off: Int,
    count: Int,
  ): Int = source.read(buffer, off, count)

  override fun readFully(
    buffer: ByteArray,
    count: Int,
  ): Int = source.read(buffer, 0, count)

  override fun close() = source.close()
}

private class PdfSource(
  private val source: BufferedChannel,
) : RandomAccessRead {
  override fun read(): Int = source.read()

  override fun read(
    b: ByteArray,
    offset: Int,
    length: Int,
  ): Int = source.read(b, offset, length)

  override fun getPosition(): Long = source.position

  override fun seek(position: Long) {
    source.position = position
  }

  override fun length(): Long = source.size

  override fun isClosed(): Boolean = source.isClosed

  override fun isEOF(): Boolean = source.position >= source.size

  override fun createView(
    startPosition: Long,
    streamLength: Long,
  ): RandomAccessReadView = RandomAccessReadView(this, startPosition, streamLength)

  override fun close() = source.close()
}
