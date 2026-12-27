package org.gotson.komga.domain.service

import io.github.oshai.kotlinlogging.KotlinLogging
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.SearchCondition
import org.gotson.komga.domain.model.SearchContext
import org.gotson.komga.domain.model.SearchOperator
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.SidecarRepository
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.gotson.komga.infrastructure.mediacontainer.BookFileReader
import org.gotson.komga.infrastructure.mediacontainer.BookFileWriter
import org.gotson.komga.language.notEquals
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Service
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.isWritable
import kotlin.io.path.notExists
import kotlin.io.path.readAttributes
import kotlin.io.path.toPath

private val logger = KotlinLogging.logger {}

/**
 * Encrypts or decrypts the existing books of a library, and their sidecars.
 *
 * Each file is handled independently, so the operation can be interrupted at any time and resumed later on.
 */
@Service
class BookEncryptor(
  private val bookRepository: BookRepository,
  private val libraryRepository: LibraryRepository,
  private val sidecarRepository: SidecarRepository,
  private val fileSystemScanner: FileSystemScanner,
  private val bookFileReader: BookFileReader,
  private val bookFileWriter: BookFileWriter,
  private val libraryEncryptionLifecycle: LibraryEncryptionLifecycle,
) {
  fun getBooksToEncrypt(library: Library): Collection<Book> {
    if (!library.encryptBooks) return emptyList()
    return findBooks(library, encrypted = false).also { logger.info { "Found ${it.size} books to encrypt" } }
  }

  fun getBooksToDecrypt(library: Library): Collection<Book> {
    // books would be encrypted again after the next scan
    if (library.encryptBooks) {
      logger.info { "Encryption is enabled for the library, books cannot be decrypted, skipping" }
      return emptyList()
    }
    return findBooks(library, encrypted = true).also { logger.info { "Found ${it.size} books to decrypt" } }
  }

  fun encryptBook(book: Book) {
    val library = libraryRepository.findById(book.libraryId)
    if (!library.encryptBooks)
      return logger.info { "Encryption is disabled for the library, it may have changed since the task was submitted, skipping" }

    if (!canReplace(book, library)) return
    if (bookFileReader.isEncrypted(book.path)) return logger.info { "Book is already encrypted, skipping: ${book.path}" }

    replaceFile(book, libraryEncryptionLifecycle.getKeyForWriting(library))
    logger.info { "Book encrypted: ${book.path}" }
  }

  fun decryptBook(book: Book) {
    val library = libraryRepository.findById(book.libraryId)
    if (library.encryptBooks)
      return logger.info { "Encryption is enabled for the library, it may have changed since the task was submitted, skipping" }

    if (!canReplace(book, library)) return
    if (!bookFileReader.isEncrypted(book.path)) return logger.info { "Book is not encrypted, skipping: ${book.path}" }

    replaceFile(book, null)
    logger.info { "Book decrypted: ${book.path}" }
  }

  fun encryptSidecars(library: Library) = replaceSidecars(library, true)

  fun decryptSidecars(library: Library) = replaceSidecars(library, false)

  private fun replaceSidecars(
    library: Library,
    encrypt: Boolean,
  ) {
    if (!library.path.isWritable()) return logger.error { "Library is not writable, sidecars cannot be encrypted or decrypted: ${library.path}" }

    var replaced = 0
    var failed = 0
    val key by lazy { if (encrypt) libraryEncryptionLifecycle.getKeyForWriting(library) else null }

    for (sidecar in sidecarRepository.findAllByLibraryId(library.id)) {
      if (libraryRepository.findByIdOrNull(library.id)?.encryptBooks != encrypt) {
        logger.info { "Encryption setting is different for the library, it may have changed since the task was submitted, skipping" }
        break
      }

      val path = sidecar.url.toURI().toPath()
      try {
        if (path.notExists() || !path.isInside(library) || bookFileReader.isEncrypted(path) == encrypt) continue
        // it will be handled after the next scan
        if (path.getUpdatedTime().notEquals(sidecar.lastModifiedTime)) continue

        bookFileWriter.rewrite(path, key)
        // the content is the same, update the sidecar so that the next scan does not consider it as changed
        sidecarRepository.updateLastModifiedTime(sidecar.url, path.getUpdatedTime())
        replaced++
      } catch (e: IOException) {
        logger.warn(e) { "Could not replace sidecar: $path" }
        failed++
      }
    }
    logger.info { "${if (encrypt) "Encrypted" else "Decrypted"} $replaced sidecars, failed: $failed" }
  }

  private fun Path.getUpdatedTime() = readAttributes<BasicFileAttributes>().getUpdatedTime()

  /**
   * Whether the actual file is in the [library]. Files outside the library should not be modified, they can only be reached with symbolic links.
   */
  private fun Path.isInside(library: Library): Boolean = !isSymbolicLink() && toRealPath().startsWith(library.path.toRealPath())

  private fun findBooks(
    library: Library,
    encrypted: Boolean,
  ): Collection<Book> {
    if (!library.path.isWritable()) {
      logger.error { "Library is not writable, books cannot be encrypted or decrypted: ${library.path}" }
      return emptyList()
    }
    var outside = 0
    return bookRepository
      .findAll(SearchCondition.LibraryId(SearchOperator.Is(library.id)), SearchContext.empty(), Pageable.unpaged())
      .content
      .filter { it.deletedDate == null }
      .filter { book ->
        try {
          when {
            book.path.notExists() || bookFileReader.isEncrypted(book.path) != encrypted -> false

            !book.path.isInside(library) -> {
              outside++
              false
            }

            else -> true
          }
        } catch (e: IOException) {
          logger.warn(e) { "Could not check if book is encrypted, skipping: ${book.path}" }
          false
        }
      }.also {
        if (outside > 0) logger.warn { "$outside books are outside the library because of symbolic links, they will not be encrypted or decrypted: ${library.path}" }
      }
  }

  private fun canReplace(
    book: Book,
    library: Library,
  ): Boolean {
    if (book.path.notExists()) throw FileNotFoundException("File not found: ${book.path}")

    if (!book.path.isInside(library)) {
      logger.warn { "Book is outside the library because of a symbolic link, skipping: ${book.path}" }
      return false
    }

    if (fileSystemScanner.scanFile(book.path)?.fileLastModified?.notEquals(book.fileLastModified) != false) {
      logger.info { "Book has changed on disk, skipping: ${book.path}" }
      return false
    }
    return true
  }

  private fun replaceFile(
    book: Book,
    key: LibraryKey?,
  ) {
    bookFileWriter.rewrite(book.path, key)

    // the content is the same, update the book so that the next scan does not consider it as changed
    val scannedBook = fileSystemScanner.scanFile(book.path) ?: throw FileNotFoundException("File not found: ${book.path}")
    bookRepository.findByIdOrNull(book.id)?.let {
      bookRepository.update(it.copy(fileLastModified = scannedBook.fileLastModified, fileSize = scannedBook.fileSize))
    }
  }
}
