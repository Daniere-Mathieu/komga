package org.gotson.komga.domain.service

import io.github.oshai.kotlinlogging.KotlinLogging
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.SearchCondition
import org.gotson.komga.domain.model.SearchContext
import org.gotson.komga.domain.model.SearchOperator
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.gotson.komga.infrastructure.mediacontainer.BookFileReader
import org.gotson.komga.infrastructure.mediacontainer.BookFileWriter
import org.gotson.komga.language.notEquals
import org.springframework.data.domain.Pageable
import org.springframework.stereotype.Service
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.io.path.exists
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.isWritable
import kotlin.io.path.notExists

private val logger = KotlinLogging.logger {}

/**
 * Encrypts or decrypts the existing books of a library.
 *
 * Each book is handled independently, so the operation can be interrupted at any time and resumed later on.
 */
@Service
class BookEncryptor(
  private val bookRepository: BookRepository,
  private val libraryRepository: LibraryRepository,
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

    if (!canReplace(book)) return
    if (bookFileReader.isEncrypted(book.path)) return logger.info { "Book is already encrypted, skipping: ${book.path}" }

    replaceFile(book, libraryEncryptionLifecycle.getKeyForWriting(library))
    logger.info { "Book encrypted: ${book.path}" }
  }

  fun decryptBook(book: Book) {
    if (libraryRepository.findById(book.libraryId).encryptBooks)
      return logger.info { "Encryption is enabled for the library, it may have changed since the task was submitted, skipping" }

    if (!canReplace(book)) return
    if (!bookFileReader.isEncrypted(book.path)) return logger.info { "Book is not encrypted, skipping: ${book.path}" }

    replaceFile(book, null)
    logger.info { "Book decrypted: ${book.path}" }
  }

  private fun findBooks(
    library: Library,
    encrypted: Boolean,
  ): Collection<Book> {
    if (!library.path.isWritable()) {
      logger.error { "Library is not writable, books cannot be encrypted or decrypted: ${library.path}" }
      return emptyList()
    }
    return bookRepository
      .findAll(SearchCondition.LibraryId(SearchOperator.Is(library.id)), SearchContext.empty(), Pageable.unpaged())
      .content
      .filter { it.deletedDate == null }
      .filter { book ->
        try {
          book.path.exists() && !book.path.isSymbolicLink() && bookFileReader.isEncrypted(book.path) == encrypted
        } catch (e: IOException) {
          logger.warn(e) { "Could not check if book is encrypted, skipping: ${book.path}" }
          false
        }
      }
  }

  private fun canReplace(book: Book): Boolean {
    if (book.path.notExists()) throw FileNotFoundException("File not found: ${book.path}")

    // the actual file may be outside the library, it should not be modified
    if (book.path.isSymbolicLink()) {
      logger.warn { "Book is a symbolic link, skipping: ${book.path}" }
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
