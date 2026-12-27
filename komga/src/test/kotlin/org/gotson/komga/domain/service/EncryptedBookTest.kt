package org.gotson.komga.domain.service

import com.ninjasquad.springmockk.MockkBean
import io.mockk.every
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.BookPageNumbered
import org.gotson.komga.domain.model.Media
import org.gotson.komga.domain.model.makeLibrary
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import java.nio.file.Path
import java.time.LocalDateTime
import kotlin.io.path.deleteExisting
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

private const val PASSPHRASE = "a long enough passphrase"

@SpringBootTest(properties = ["komga.encryption.previous-key=$PASSPHRASE", "komga.encryption.key=another long enough passphrase"])
class EncryptedBookTest(
  @Autowired private val bookAnalyzer: BookAnalyzer,
  @Autowired private val bookConverter: BookConverter,
  @Autowired private val bookPageEditor: BookPageEditor,
) {
  @MockkBean
  private lateinit var libraryRepository: LibraryRepository

  @MockkBean
  private lateinit var bookRepository: BookRepository

  @TempDir
  private lateinit var root: Path

  @BeforeEach
  fun setup() {
    every { libraryRepository.findById(any()) } returns makeLibrary().copy(convertToCbz = true)
  }

  private fun encrypt(resource: String): Book {
    val key = LibraryKey.generate()
    root.resolve(LibraryKey.KEY_FILE).writeBytes(key.wrap(PASSPHRASE))
    val original = ClassPathResource(resource).file.toPath()
    val encrypted = root.resolve(original.name)
    key.encrypt(encrypted.outputStream()).use { it.write(original.readBytes()) }
    return Book("book", encrypted.toUri().toURL(), LocalDateTime.now())
  }

  @ParameterizedTest
  @CsvSource("archives/rar4.rar", "archives/rar5-solid.rar", "archives/zip.zip", "archives/epub3.epub", "pdf/komga.pdf")
  fun `given encrypted book when analyzing then result is the same as the original`(resource: String) {
    val encrypted = encrypt(resource)
    val original = Book("book", ClassPathResource(resource).url, LocalDateTime.now())

    val media = bookAnalyzer.analyze(encrypted, true)

    val expected = bookAnalyzer.analyze(original, true)
    assertThat(media.status).isEqualTo(expected.status)
    assertThat(media.mediaType).isEqualTo(expected.mediaType)
    assertThat(media.comment).isEqualTo(expected.comment)
    assertThat(media.pages).usingRecursiveComparison().isEqualTo(expected.pages)
    assertThat(media.files).usingRecursiveComparison().isEqualTo(expected.files)
  }

  @Test
  fun `given encrypted book without library key when analyzing then error is specific`() {
    val book = encrypt("archives/zip.zip")
    root.resolve(LibraryKey.KEY_FILE).deleteExisting()

    val media = bookAnalyzer.analyze(book, false)

    assertThat(media.status).isEqualTo(Media.Status.ERROR)
    assertThat(media.comment).isEqualTo("ERR_1040")
  }

  @Test
  fun `given encrypted books when converting or removing pages then books are not written unencrypted`() {
    val book = encrypt("archives/rar4.rar")
    val before = root.listDirectoryEntries().associate { it.name to it.readBytes().toList() }

    bookConverter.convertToCbz(book)
    val action = bookPageEditor.removeHashedPages(book, listOf(BookPageNumbered("1.jpg", "image/jpeg", fileHash = "hash", pageNumber = 1)))

    assertThat(action).isNull()
    assertThat(root.listDirectoryEntries().associate { it.name to it.readBytes().toList() }).isEqualTo(before)
    verify(exactly = 0) { bookRepository.update(any<Book>()) }
  }
}
