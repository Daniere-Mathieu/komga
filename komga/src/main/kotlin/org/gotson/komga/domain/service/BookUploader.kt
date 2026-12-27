package org.gotson.komga.domain.service

import io.github.oshai.kotlinlogging.KotlinLogging
import org.gotson.komga.application.tasks.TaskEmitter
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.domain.model.BookUploadException
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.MediaType
import org.gotson.komga.domain.model.Series
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.gotson.komga.infrastructure.mediacontainer.BookFileReader
import org.gotson.komga.infrastructure.mediacontainer.BookFileWriter
import org.gotson.komga.infrastructure.mediacontainer.ContentDetector
import org.springframework.stereotype.Service
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.io.path.pathString
import kotlin.io.path.readAttributes

private val logger = KotlinLogging.logger {}

/**
 * Adds books sent by a client to a library.
 *
 * The content is written directly in the library folder, encrypted if needed, and only gets its final name once it is
 * complete. The book is then added to the database by a task, so that it does not interfere with a library scan.
 */
@Service
class BookUploader(
  private val bookRepository: BookRepository,
  private val seriesRepository: SeriesRepository,
  private val seriesLifecycle: SeriesLifecycle,
  private val fileSystemScanner: FileSystemScanner,
  private val contentDetector: ContentDetector,
  private val bookFileReader: BookFileReader,
  private val bookFileWriter: BookFileWriter,
  private val libraryEncryptionLifecycle: LibraryEncryptionLifecycle,
  private val taskEmitter: TaskEmitter,
) {
  private val ongoingUploads: MutableSet<Path> = ConcurrentHashMap.newKeySet()

  /**
   * Uploads a book to the folder of an existing [series].
   */
  fun uploadToSeries(
    library: Library,
    series: Series,
    fileName: String,
    content: InputStream,
  ): Path {
    if (series.oneshot || series.libraryId != library.id || series.deletedDate != null) throw BookUploadException("Books cannot be uploaded to this series: $series", "ERR_1044")
    if (!series.path.isDirectory()) throw BookUploadException("Series folder does not exist: ${series.path}", "ERR_1045")
    return upload(library, series.path, fileName, content)
  }

  /**
   * Uploads a book to a [folder] at the root of the [library]. The folder is created if it doesn't exist.
   */
  fun uploadToFolder(
    library: Library,
    folder: String,
    fileName: String,
    content: InputStream,
  ): Path {
    val directory = library.path.resolveName(folder)
    if (library.scanDirectoryExclusions.any { directory.pathString.contains(it, true) }) throw BookUploadException("Folder is excluded from the library: $folder", "ERR_1044")
    return upload(library, directory, fileName, content)
  }

  private fun upload(
    library: Library,
    directory: Path,
    fileName: String,
    content: InputStream,
  ): Path {
    val target = directory.resolveName(fileName)
    if (target.extension.lowercase() !in fileSystemScanner.getBookExtensions(library.scanCbx, library.scanPdf, library.scanEpub))
      throw BookUploadException("File type is not supported by the library: $fileName", "ERR_1043")
    // the library may be on a drive that is not connected
    if (!library.path.isDirectory()) throw BookUploadException("Library folder does not exist: ${library.path}", "ERR_1045")

    if (!ongoingUploads.add(target)) throw alreadyExists(target)
    try {
      if (target.exists()) throw alreadyExists(target)
      val key = libraryEncryptionLifecycle.getKeyForWriting(library)

      writeFile(directory, target, key, content)
    } finally {
      ongoingUploads.remove(target)
    }

    logger.info { "Uploaded book: $target" }
    taskEmitter.addUploadedBook(library.id, target)
    return target
  }

  private fun writeFile(
    directory: Path,
    target: Path,
    key: LibraryKey?,
    content: InputStream,
  ) {
    var createdDirectory = false
    var temporaryFile: Path? = null
    try {
      if (directory.notExists()) {
        // another upload could create it at the same time
        createdDirectory =
          try {
            directory.createDirectory()
            true
          } catch (_: FileAlreadyExistsException) {
            false
          }
      }
      temporaryFile = bookFileWriter.writeToTemporaryFile(content, target, key)

      if (key == null && bookFileReader.isEncrypted(temporaryFile)) throw BookEncryptionException("Cannot upload an encrypted book: ${target.name}", "ERR_1042")
      if (MediaType.fromMediaType(contentDetector.detectMediaType(temporaryFile)) == null) throw BookUploadException("File content is not a supported book: ${target.name}", "ERR_1043")

      temporaryFile.moveTo(target)
    } catch (_: FileAlreadyExistsException) {
      throw alreadyExists(target)
    } catch (e: IOException) {
      // this also happens when the client cancels the upload
      throw BookUploadException("Could not write the file: $target ($e)", "ERR_1045")
    } finally {
      try {
        temporaryFile?.deleteIfExists()
        if (createdDirectory && directory.listDirectoryEntries().isEmpty()) directory.deleteIfExists()
      } catch (e: IOException) {
        logger.warn(e) { "Could not clean up after upload: $target" }
      }
    }
  }

  /**
   * Adds an uploaded book to the database.
   *
   * @return the added book, or null if there is nothing to do because the library was scanned in the meantime
   */
  fun addToLibrary(
    library: Library,
    path: Path,
  ): Book? {
    if (path.notExists() || !path.startsWith(library.path)) {
      logger.warn { "Uploaded book is not in the library anymore, skipping: $path" }
      return null
    }
    if (bookRepository.findNotDeletedByLibraryIdAndUrlOrNull(library.id, path.toUri().toURL()) != null) {
      logger.info { "Uploaded book was already added, skipping: $path" }
      return null
    }

    val directory = path.parent
    // same logic as for library scans
    val oneshot = library.oneshotsDirectory.let { !it.isNullOrBlank() && directory.pathString.contains(it, true) }
    val book = fileSystemScanner.scanFile(path)?.copy(libraryId = library.id, oneshot = oneshot) ?: return null

    val seriesUrl = if (oneshot) book.url else directory.toUri().toURL()
    val series =
      seriesRepository.findNotDeletedByLibraryIdAndUrlOrNull(library.id, seriesUrl)
        ?: seriesLifecycle.createSeries(
          Series(
            name = if (oneshot) book.name else directory.name,
            url = seriesUrl,
            // use an older date, so that the next scan checks if there are other files in the folder
            fileLastModified = if (oneshot) book.fileLastModified else directory.readAttributes<BasicFileAttributes>().getUpdatedTime().minusSeconds(1),
            libraryId = library.id,
            oneshot = oneshot,
          ),
        )

    seriesLifecycle.addBooks(series, listOf(book))
    seriesLifecycle.sortBooks(series)
    return bookRepository.findByIdOrNull(book.id)
  }

  private fun alreadyExists(path: Path) = BookUploadException("File already exists: $path", "ERR_1021")

  /**
   * Resolves a single file or folder name, making sure that it stays directly inside this directory.
   */
  private fun Path.resolveName(name: String): Path {
    val resolved =
      try {
        if (name.isBlank() || name != name.trim() || name.startsWith(".") || name.any { it == '/' || it == '\\' || it.isISOControl() }) null else resolve(name)
      } catch (_: InvalidPathException) {
        null
      }
    if (resolved == null || resolved.parent != this || resolved.name != name) throw BookUploadException("Invalid file or folder name: $name", "ERR_1044")
    return resolved
  }
}
