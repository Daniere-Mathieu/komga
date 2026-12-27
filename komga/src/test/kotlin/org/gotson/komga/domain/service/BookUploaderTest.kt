package org.gotson.komga.domain.service

import com.ninjasquad.springmockk.MockkBean
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.application.tasks.TaskEmitter
import org.gotson.komga.domain.model.CodedException
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.Media
import org.gotson.komga.domain.model.makeLibrary
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.MediaRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.gotson.komga.infrastructure.mediacontainer.BookFileReader
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes

@SpringBootTest(properties = ["komga.encryption.key=a long enough passphrase"])
class BookUploaderTest(
  @Autowired private val bookUploader: BookUploader,
  @Autowired private val libraryLifecycle: LibraryLifecycle,
  @Autowired private val libraryContentLifecycle: LibraryContentLifecycle,
  @Autowired private val bookLifecycle: BookLifecycle,
  @Autowired private val libraryRepository: LibraryRepository,
  @Autowired private val seriesRepository: SeriesRepository,
  @Autowired private val bookRepository: BookRepository,
  @Autowired private val mediaRepository: MediaRepository,
  @Autowired private val bookFileReader: BookFileReader,
) {
  @MockkBean(relaxed = true)
  private lateinit var taskEmitter: TaskEmitter

  @TempDir
  private lateinit var root: Path

  private lateinit var library: Library

  private val zip = ClassPathResource("archives/zip.zip").contentAsByteArray

  @BeforeEach
  fun setup() {
    val directory = root.resolve("library").createDirectory()
    library = libraryLifecycle.addLibrary(makeLibrary(url = directory.toUri().toURL()).copy(oneshotsDirectory = "_oneshots", scanDirectoryExclusions = setOf("#recycle"), scanPdf = false))
  }

  @AfterEach
  fun teardown() {
    libraryRepository.findAll().forEach { libraryLifecycle.deleteLibrary(it) }
  }

  private fun assertCode(
    code: String,
    block: () -> Unit,
  ) {
    assertThatThrownBy { block() }.isInstanceOfSatisfying(CodedException::class.java) { assertThat(it.code).isEqualTo(code) }
  }

  private fun assertUnchangedByScan() {
    val before = bookRepository.findAll().map { it.id }
    val series = seriesRepository.findAll().map { it.id }
    libraryContentLifecycle.scanRootFolder(library)
    assertThat(bookRepository.findAll().map { it.id }).containsExactlyInAnyOrderElementsOf(before)
    assertThat(seriesRepository.findAll().map { it.id }).containsExactlyInAnyOrderElementsOf(series)
    assertThat((bookRepository.findAll()).filter { it.deletedDate != null }).isEmpty()
  }

  @ParameterizedTest
  @ValueSource(booleans = [true, false])
  fun `given books uploaded to a new folder then to its series when adding them then they are readable, and scan has nothing to do`(encrypt: Boolean) {
    libraryLifecycle.updateLibrary(library.copy(encryptBooks = encrypt))
    library = libraryRepository.findById(library.id)
    val epub = ClassPathResource("archives/epub3.epub").contentAsByteArray

    val first = bookUploader.uploadToFolder(library, "Batman: Year One", "book 1.cbz", ByteArrayInputStream(zip))
    val second = bookUploader.uploadToFolder(library, "Batman: Year One", "book 2.epub", ByteArrayInputStream(epub))
    verify(exactly = 1) { taskEmitter.addUploadedBook(library.id, first, any()) }
    listOf(first, second).forEach { assertThat(bookUploader.addToLibrary(library, it)).isNotNull }

    val series = seriesRepository.findAll().single()
    assertThat(series.name).isEqualTo("Batman: Year One")
    val third = bookUploader.uploadToSeries(library, series, "book 3.CBR", ClassPathResource("archives/rar4.rar").inputStream)
    val added = bookUploader.addToLibrary(library, third)!!

    assertThat(added.number).isEqualTo(3)
    assertThat(series.path.listDirectoryEntries()).containsExactlyInAnyOrder(first, second, third)
    assertThat(listOf(first, second, third)).allMatch { (LibraryKey.readIdFromBook(it) != null) == encrypt }
    assertThat(bookFileReader.openStream(first).use { it.readBytes() }).isEqualTo(zip)
    assertThat(first.fileSize() == zip.size.toLong()).isEqualTo(!encrypt)
    val books = bookRepository.findAllBySeriesId(series.id)
    assertThat(books.map { it.path }).containsExactlyInAnyOrder(first, second, third)
    assertThat(books.single { it.path == second }.fileSize).isEqualTo(epub.size.toLong())
    books.forEach {
      bookLifecycle.analyzeAndPersist(it)
      assertThat(mediaRepository.findById(it.id).status).isEqualTo(Media.Status.READY)
    }
    assertUnchangedByScan()
  }

  @Test
  fun `given library was scanned before the task when adding book then it is not added twice`() {
    val path = bookUploader.uploadToFolder(library, "series", "book.cbz", ByteArrayInputStream(zip))
    libraryContentLifecycle.scanRootFolder(library)

    assertThat(bookUploader.addToLibrary(library, path)).isNull()
    assertThat(bookRepository.findAll()).hasSize(1)
  }

  @Test
  fun `given one-shots folder when uploading then a series is created for each book`() {
    listOf("one.cbz", "two.cbz").forEach { bookUploader.addToLibrary(library, bookUploader.uploadToFolder(library, "_oneshots", it, ByteArrayInputStream(zip))) }

    assertThat(seriesRepository.findAll().map { it.name to it.oneshot }).containsExactlyInAnyOrder("one" to true, "two" to true)
    assertThat(bookRepository.findAll()).allMatch { it.oneshot }
    assertUnchangedByScan()
    assertCode("ERR_1044") { bookUploader.uploadToSeries(library, seriesRepository.findAll().first(), "book.cbz", ByteArrayInputStream(zip)) }
  }

  @ParameterizedTest
  @CsvSource(
    "series,../book.cbz,ERR_1044",
    "series,..\\book.cbz,ERR_1044",
    "series,/tmp/book.cbz,ERR_1044",
    "series,.hidden.cbz,ERR_1044",
    "series,'',ERR_1044",
    "..,book.cbz,ERR_1044",
    ".,book.cbz,ERR_1044",
    "'',book.cbz,ERR_1044",
    "a/b,book.cbz,ERR_1044",
    "/tmp,book.cbz,ERR_1044",
    "#Recycle,book.cbz,ERR_1044",
    "series,.komga-encryption,ERR_1044",
    "series,book.exe,ERR_1043",
    "series,book,ERR_1043",
    "series,book.pdf,ERR_1043",
  )
  fun `given invalid names when uploading then nothing is written`(
    folder: String,
    fileName: String,
    code: String,
  ) {
    assertCode(code) { bookUploader.uploadToFolder(library, folder, fileName, ByteArrayInputStream(zip)) }

    assertThat(root.listDirectoryEntries().map { it.name }).containsExactly("library")
    assertThat(library.path.listDirectoryEntries()).isEmpty()
  }

  @Test
  fun `given invalid content or interrupted upload then nothing is left`() {
    assertCode("ERR_1043") { bookUploader.uploadToFolder(library, "series", "book.cbz", "not a book".byteInputStream()) }
    assertCode("ERR_1043") { bookUploader.uploadToFolder(library, "series", "book.cbz", InputStream.nullInputStream()) }
    val interrupted =
      object : InputStream() {
        private var position = 0

        override fun read(): Int = if (position < 1000) zip[position++].toInt() and 0xFF else throw EOFException()
      }
    assertCode("ERR_1045") { bookUploader.uploadToFolder(library, "series", "book.cbz", interrupted) }

    assertThat(library.path.listDirectoryEntries()).isEmpty()
  }

  @Test
  fun `given existing book when uploading then it is not replaced`() {
    val existing = bookUploader.uploadToFolder(library, "series", "book.cbz", ByteArrayInputStream(zip))

    assertCode("ERR_1021") { bookUploader.uploadToFolder(library, "series", "book.cbz", ClassPathResource("archives/zip-bzip2.zip").inputStream) }

    assertThat(existing.readBytes()).isEqualTo(zip)
    assertThat(existing.parent.listDirectoryEntries()).containsExactly(existing)
  }

  @Test
  fun `given encrypted book when uploading to a library that is not encrypted then it is refused`() {
    val encrypted = root.resolve("encrypted")
    LibraryKey.generate().encrypt(java.io.FileOutputStream(encrypted.toFile())).use { it.write(zip) }

    assertCode("ERR_1042") { bookUploader.uploadToFolder(library, "series", "book.cbz", ByteArrayInputStream(encrypted.readBytes())) }

    assertThat(library.path.listDirectoryEntries()).isEmpty()
  }
}
