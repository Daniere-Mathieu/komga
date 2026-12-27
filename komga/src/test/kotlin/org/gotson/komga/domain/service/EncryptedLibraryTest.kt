package org.gotson.komga.domain.service

import com.ninjasquad.springmockk.MockkBean
import io.mockk.clearMocks
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.application.tasks.TaskEmitter
import org.gotson.komga.domain.model.Book
import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.domain.model.BookPageNumbered
import org.gotson.komga.domain.model.CodedException
import org.gotson.komga.domain.model.CopyMode
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.Media
import org.gotson.komga.domain.model.Series
import org.gotson.komga.domain.model.ThumbnailBook
import org.gotson.komga.domain.model.makeLibrary
import org.gotson.komga.domain.model.makeSeries
import org.gotson.komga.domain.persistence.BookRepository
import org.gotson.komga.domain.persistence.LibraryKeyRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.domain.persistence.MediaRepository
import org.gotson.komga.domain.persistence.SeriesRepository
import org.gotson.komga.domain.persistence.SidecarRepository
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.gotson.komga.infrastructure.mediacontainer.BookFileReader
import org.gotson.komga.infrastructure.metadata.mylar.MylarSeriesProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.createLinkPointingTo
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val SERIES_JSON = """{"metadata": {"type": "comicSeries", "publisher": "DC", "imprint": null, "name": "Sandman", "comicid": 12345, "year": 1990, "description_text": "Summary", "description_formatted": null, "volume": null, "booktype": "Print", "age_rating": null, "comic_image": "unused", "total_issues": 2, "publication_run": "unused", "status": "Ended"}}"""

@SpringBootTest(properties = ["komga.encryption.key=a long enough passphrase"])
class EncryptedLibraryTest(
  @Autowired private val bookImporter: BookImporter,
  @Autowired private val bookConverter: BookConverter,
  @Autowired private val bookPageEditor: BookPageEditor,
  @Autowired private val bookEncryptor: BookEncryptor,
  @Autowired private val libraryContentLifecycle: LibraryContentLifecycle,
  @Autowired private val bookLifecycle: BookLifecycle,
  @Autowired private val libraryLifecycle: LibraryLifecycle,
  @Autowired private val seriesLifecycle: SeriesLifecycle,
  @Autowired private val bookRepository: BookRepository,
  @Autowired private val mediaRepository: MediaRepository,
  @Autowired private val libraryRepository: LibraryRepository,
  @Autowired private val libraryKeyRepository: LibraryKeyRepository,
  @Autowired private val bookFileReader: BookFileReader,
  @Autowired private val localArtworkLifecycle: LocalArtworkLifecycle,
  @Autowired private val mylarSeriesProvider: MylarSeriesProvider,
  @Autowired private val seriesRepository: SeriesRepository,
  @Autowired private val sidecarRepository: SidecarRepository,
) {
  @MockkBean(relaxed = true)
  private lateinit var taskEmitter: TaskEmitter

  @TempDir
  private lateinit var root: Path

  private lateinit var library: Library
  private lateinit var series: Series
  private lateinit var seriesDir: Path
  private lateinit var sourceDir: Path

  @BeforeEach
  fun setup() {
    sourceDir = root.resolve("downloads").createDirectory()
    seriesDir = root.resolve("library/series").createDirectories()
    library =
      libraryLifecycle.addLibrary(
        makeLibrary(url = seriesDir.parent.toUri().toURL()).copy(encryptBooks = true, convertToCbz = true, hashPages = true),
      )
    series = seriesLifecycle.createSeries(makeSeries("series", library.id, seriesDir.toUri().toURL()))
  }

  @AfterEach
  fun teardown() {
    libraryRepository.findAll().forEach { libraryLifecycle.deleteLibrary(it) }
  }

  private fun source(
    resource: String,
    name: String = resource.substringAfterLast("/"),
  ): Path = ClassPathResource(resource).file.toPath().copyTo(sourceDir.resolve(name), true)

  private fun readContent(path: Path): ByteArray = bookFileReader.openStream(path).use { it.readBytes() }

  private fun assertEncrypted(path: Path) {
    assertThat(LibraryKey.readIdFromBook(path)).isEqualTo(libraryKeyRepository.findLastByLibraryIdOrNull(library.id)!!.id)
  }

  private fun importAndAnalyze(source: Path): Book {
    val imported = bookImporter.importBook(source, series, CopyMode.COPY)
    bookLifecycle.analyzeAndPersist(imported)
    return bookRepository.findByIdOrNull(imported.id)!!
  }

  @Test
  fun `given library when encryption is enabled then it is persisted along with the key`() {
    assertThat(library.encryptBooks).isTrue
    assertThat(library.path.resolve(LibraryKey.KEY_FILE)).hasContent(libraryKeyRepository.findLastByLibraryIdOrNull(library.id)!!.content)
  }

  @ParameterizedTest
  @EnumSource(CopyMode::class)
  fun `given encrypted library when importing then only the book in the library is encrypted`(copyMode: CopyMode) {
    val source = source("archives/zip.zip", "book.cbz")
    val sidecar = sourceDir.resolve("book.jpg").apply { writeText("artwork") }
    source.setLastModifiedTime(FileTime.fromMillis(1_000_000))
    val content = source.readBytes()

    val imported = bookImporter.importBook(source, series, copyMode)

    assertThat(imported.path).isEqualTo(seriesDir.resolve("book.cbz"))
    assertEncrypted(imported.path)
    assertThat(readContent(imported.path)).isEqualTo(content)
    assertThat(imported.fileSize).isEqualTo(content.size.toLong()).isNotEqualTo(imported.path.fileSize())
    assertThat(seriesDir.listDirectoryEntries().map { it.name }).containsExactlyInAnyOrder("book.cbz", "book.jpg")
    assertEncrypted(seriesDir.resolve("book.jpg"))
    assertThat(readContent(seriesDir.resolve("book.jpg"))).isEqualTo("artwork".toByteArray())
    if (copyMode == CopyMode.MOVE) {
      assertThat(source.exists()).isFalse
      assertThat(sidecar.exists()).isFalse
      assertThat(imported.path.getLastModifiedTime().toMillis()).isEqualTo(1_000_000)
    } else {
      assertThat(source.readBytes()).isEqualTo(content)
      assertThat(sidecar.readBytes()).isEqualTo("artwork".toByteArray())
    }
  }

  @Test
  fun `given existing book when it is replaced then the new one is encrypted`() {
    val existing = importAndAnalyze(source("archives/zip.zip", "book.cbz"))
    val source = source("archives/zip-bzip2.zip", "book.cbz")

    val imported = bookImporter.importBook(source, series, CopyMode.COPY, upgradeBookId = existing.id)

    assertEncrypted(imported.path)
    assertThat(readContent(imported.path)).isEqualTo(source.readBytes())
    assertThat(bookRepository.findByIdOrNull(existing.id)).isNull()
  }

  @Test
  fun `given library key is not usable when replacing a book then nothing is changed`() {
    val existing = importAndAnalyze(source("archives/zip.zip", "book.cbz"))
    val content = existing.path.readBytes()
    library.path.resolve(LibraryKey.KEY_FILE).writeText("corrupted")
    val source = source("archives/zip-bzip2.zip", "book.cbz")

    assertThatThrownBy { bookImporter.importBook(source, series, CopyMode.MOVE, upgradeBookId = existing.id) }.isInstanceOf(BookEncryptionException::class.java)

    assertThat(source.exists()).isTrue
    assertThat(seriesDir.listDirectoryEntries()).containsExactly(existing.path)
    assertThat(existing.path.readBytes()).isEqualTo(content)
  }

  @Test
  fun `given book encrypted with the key of another library when importing then it is encrypted with the key of this library`() {
    val otherKey = LibraryKey.generate()
    sourceDir.resolve(LibraryKey.KEY_FILE).writeText(otherKey.wrap("a long enough passphrase"))
    val source = sourceDir.resolve("book.cbz")
    val content = ClassPathResource("archives/zip.zip").file.readBytes()
    otherKey.encrypt(source.outputStream()).use { it.write(content) }

    val imported = bookImporter.importBook(source, series, CopyMode.COPY)

    assertEncrypted(imported.path)
    assertThat(readContent(imported.path)).isEqualTo(content)

    // it cannot be imported to a library that is not encrypted
    libraryLifecycle.updateLibrary(library.copy(encryptBooks = false))
    assertThatThrownBy { bookImporter.importBook(source, series, CopyMode.COPY, destinationName = "other") }
      .isInstanceOfSatisfying(CodedException::class.java) { assertThat(it.code).isEqualTo("ERR_1042") }
  }

  @ParameterizedTest
  @ValueSource(booleans = [true, false])
  fun `given encrypted book when converting and removing pages then it stays encrypted, even if encryption was disabled since`(encryptBooks: Boolean) {
    val book = importAndAnalyze(source("archives/rar4.rar", "book.cbr"))
    val pages = (1..3).map { bookLifecycle.getBookPage(book, it).bytes.toList() }
    libraryLifecycle.updateLibrary(library.copy(encryptBooks = encryptBooks))

    bookConverter.convertToCbz(book)

    val converted = bookRepository.findByIdOrNull(book.id)!!
    assertThat(seriesDir.listDirectoryEntries().map { it.name }).containsExactly("book.cbz")
    assertEncrypted(converted.path)
    assertThat(mediaRepository.findById(book.id).status).isEqualTo(Media.Status.READY)
    assertThat((1..3).map { bookLifecycle.getBookPage(converted, it).bytes.toList() }).isEqualTo(pages)

    bookLifecycle.hashPagesAndPersist(converted)
    val toDelete = mediaRepository.findById(book.id).pages[1]
    bookPageEditor.removeHashedPages(converted, listOf(BookPageNumbered(toDelete.fileName, toDelete.mediaType, fileHash = toDelete.fileHash, pageNumber = 2)))

    val edited = bookRepository.findByIdOrNull(book.id)!!
    assertThat(seriesDir.listDirectoryEntries().map { it.name }).containsExactly("book.cbz")
    assertEncrypted(edited.path)
    assertThat(mediaRepository.findById(book.id).pages.map { it.fileName }).containsExactly("komga-1.png", "komga-3.png")
    assertThat((1..2).map { bookLifecycle.getBookPage(edited, it).bytes.toList() }).isEqualTo(listOf(pages[0], pages[2]))
  }

  @Test
  fun `given book that is not encrypted in an encrypted library when converting then converted book is encrypted`() {
    libraryLifecycle.updateLibrary(library.copy(encryptBooks = false))
    val book = importAndAnalyze(source("archives/rar4.rar", "book.cbr"))
    assertThat(bookFileReader.isEncrypted(book.path)).isFalse
    libraryLifecycle.updateLibrary(library)

    bookConverter.convertToCbz(book)

    assertEncrypted(seriesDir.resolve("book.cbz"))
    assertThat(book.path.exists()).isFalse
  }

  @Test
  fun `given library is deleted when adding it again then encrypted books can still be read`() {
    val book = importAndAnalyze(source("archives/zip.zip", "book.cbz"))
    val keyId = LibraryKey.readIdFromBook(book.path)
    libraryLifecycle.deleteLibrary(library)

    val added = libraryLifecycle.addLibrary(makeLibrary(url = seriesDir.parent.toUri().toURL()).copy(encryptBooks = true))

    assertThat(libraryKeyRepository.findLastByLibraryIdOrNull(added.id)!!.id).isEqualTo(keyId)
  }

  @Test
  fun `given library that is not encrypted when importing then book is not encrypted`() {
    libraryLifecycle.updateLibrary(library.copy(encryptBooks = false))
    val source = source("archives/zip.zip", "book.cbz")
    val copy = root.resolve("copy").apply { writeBytes(source.readBytes()) }

    val imported = bookImporter.importBook(source, series, CopyMode.MOVE)

    assertThat(imported.path.readBytes()).isEqualTo(copy.readBytes())
  }

  /**
   * Adds a book to the library folder, and scans the library
   */
  private fun drop(
    resource: String,
    name: String,
  ): Book {
    source(resource, name).copyTo(seriesDir.resolve(name))
    libraryContentLifecycle.scanRootFolder(libraryRepository.findById(library.id))
    val book = bookRepository.findAll().single { it.path.name == name }
    bookLifecycle.analyzeAndPersist(book)
    bookLifecycle.hashAndPersist(book)
    return bookRepository.findByIdOrNull(book.id)!!
  }

  private fun assertUnchangedByScan(book: Book) {
    val before = bookRepository.findByIdOrNull(book.id)!!
    libraryContentLifecycle.scanRootFolder(libraryRepository.findById(library.id), true)
    val after = bookRepository.findByIdOrNull(book.id)!!
    assertThat(after.fileLastModified).isEqualTo(before.fileLastModified)
    assertThat(after.fileHash).isEqualTo(book.fileHash).isNotBlank
    assertThat(after.fileSize).isEqualTo(book.fileSize)
    assertThat(after.deletedDate).isNull()
    assertThat(mediaRepository.findById(book.id).status).isEqualTo(Media.Status.READY)
  }

  @ParameterizedTest
  @ValueSource(strings = ["archives/zip.zip", "archives/rar5-solid.rar", "archives/epub3.epub", "pdf/komga.pdf"])
  fun `given existing book when encrypting then decrypting then content and attributes are kept, and scan has nothing to do`(resource: String) {
    val book = drop(resource, "book.${resource.substringAfterLast(".").replace("zip", "cbz").replace("rar", "cbr")}")
    val content = book.path.readBytes()
    book.path.setPosixFilePermissions(PosixFilePermissions.fromString("rw-rw-r--"))
    val lastModified = book.path.getLastModifiedTime()

    val toEncrypt = bookEncryptor.getBooksToEncrypt(library)
    assertThat(toEncrypt.map { it.id }).containsExactly(book.id)
    toEncrypt.forEach { bookEncryptor.encryptBook(it) }

    assertEncrypted(book.path)
    assertThat(readContent(book.path)).isEqualTo(content)
    assertThat(PosixFilePermissions.toString(book.path.getPosixFilePermissions())).isEqualTo("rw-rw-r--")
    assertThat(book.path.getLastModifiedTime()).isEqualTo(lastModified)
    assertThat(seriesDir.listDirectoryEntries()).containsExactly(book.path)
    assertUnchangedByScan(book)
    assertThat(bookEncryptor.getBooksToEncrypt(library)).isEmpty()
    assertThat(bookEncryptor.getBooksToDecrypt(library)).isEmpty()

    val disabled = library.copy(encryptBooks = false)
    libraryLifecycle.updateLibrary(disabled)
    val toDecrypt = bookEncryptor.getBooksToDecrypt(disabled)
    assertThat(toDecrypt.map { it.id }).containsExactly(book.id)
    toDecrypt.forEach { bookEncryptor.decryptBook(it) }

    assertThat(book.path.readBytes()).isEqualTo(content)
    assertThat(PosixFilePermissions.toString(book.path.getPosixFilePermissions())).isEqualTo("rw-rw-r--")
    assertThat(book.path.getLastModifiedTime()).isEqualTo(lastModified)
    assertThat(seriesDir.listDirectoryEntries()).containsExactly(book.path)
    assertUnchangedByScan(book)
    assertThat(bookEncryptor.getBooksToDecrypt(disabled)).isEmpty()
    assertThat(bookEncryptor.getBooksToEncrypt(disabled)).isEmpty()
  }

  @Test
  fun `given setting changed or book changed since the task was submitted then book is not replaced`() {
    val book = drop("archives/zip.zip", "book.cbz")
    val content = book.path.readBytes()

    libraryLifecycle.updateLibrary(library.copy(encryptBooks = false))
    bookEncryptor.encryptBook(book)
    assertThat(book.path.readBytes()).isEqualTo(content)

    libraryLifecycle.updateLibrary(library)
    book.path.setLastModifiedTime(FileTime.from(Instant.now().plusSeconds(10)))
    bookEncryptor.encryptBook(book)
    assertThat(book.path.readBytes()).isEqualTo(content)

    // scan to acknowledge the change
    libraryContentLifecycle.scanRootFolder(library, true)
    val changed = bookRepository.findByIdOrNull(book.id)!!
    bookEncryptor.encryptBook(changed)
    assertEncrypted(book.path)

    // decryption is refused while encryption is enabled
    bookEncryptor.decryptBook(bookRepository.findByIdOrNull(book.id)!!)
    assertEncrypted(book.path)
  }

  @Test
  fun `given links when encrypting then files outside the library are not modified`() {
    val linked = source("archives/zip.zip", "linked.cbz")
    val content = linked.readBytes()
    seriesDir.resolve("hard.cbz").createLinkPointingTo(linked)
    seriesDir.resolve("symbolic.cbz").createSymbolicLinkPointingTo(linked)
    libraryContentLifecycle.scanRootFolder(library)
    val books = bookRepository.findAll()
    assertThat(books).hasSize(2)

    assertThat(bookEncryptor.getBooksToEncrypt(library).map { it.path.name }).containsExactly("hard.cbz")
    books.forEach { bookEncryptor.encryptBook(it) }

    assertEncrypted(seriesDir.resolve("hard.cbz"))
    assertThat(seriesDir.resolve("symbolic.cbz").isSymbolicLink()).isTrue
    assertThat(linked.readBytes()).isEqualTo(content)
  }

  @Test
  fun `given library key is missing when encrypting then book is not modified`() {
    val book = drop("archives/zip.zip", "book.cbz")
    val content = book.path.readBytes()
    library.path.resolve(LibraryKey.KEY_FILE).writeText("corrupted")

    assertThatThrownBy { bookEncryptor.encryptBook(book) }.isInstanceOf(BookEncryptionException::class.java)

    assertThat(book.path.readBytes()).isEqualTo(content)
    assertThat(seriesDir.listDirectoryEntries()).containsExactly(book.path)
  }

  /**
   * Adds a book and its sidecars to the library folder
   *
   * @return the content of the sidecars
   */
  private fun dropWithSidecars(): Map<Path, ByteArray> {
    val image = ClassPathResource("hashpage/e-z.jpeg/1.jpg").file.toPath()
    val sidecars = listOf("book.jpg", "book-1.jpg", "cover.jpg").map { image.copyTo(seriesDir.resolve(it)) } + listOf(seriesDir.resolve("series.json").apply { writeText(SERIES_JSON) })
    seriesDir.resolve("notes.txt").writeText("not a sidecar")
    drop("archives/zip.zip", "book.cbz")
    return sidecars.associateWith { it.readBytes() }
  }

  @Test
  fun `given sidecars when encrypting then decrypting then they can be used, and scan has nothing to do`() {
    val sidecars = dropWithSidecars()
    val lastModified = sidecars.keys.associateWith { it.getLastModifiedTime() }
    val book = bookRepository.findAll().single()
    val droppedSeries = seriesRepository.findByIdOrNull(book.seriesId)!!

    listOf(true, false).forEach { encrypt ->
      val updated = library.copy(encryptBooks = encrypt)
      libraryLifecycle.updateLibrary(updated)
      if (encrypt) bookEncryptor.encryptSidecars(updated) else bookEncryptor.decryptSidecars(updated)

      sidecars.forEach { (path, content) ->
        if (encrypt) assertEncrypted(path) else assertThat(path.readBytes()).isEqualTo(content)
        assertThat(readContent(path)).isEqualTo(content)
        assertThat(path.getLastModifiedTime()).isEqualTo(lastModified[path])
      }
      assertThat(seriesDir.resolve("notes.txt")).hasContent("not a sidecar")
      assertThat(seriesDir.listDirectoryEntries()).hasSize(6)

      clearMocks(taskEmitter)
      libraryContentLifecycle.scanRootFolder(libraryRepository.findById(library.id), true)
      verify(exactly = 0) { taskEmitter.refreshBookLocalArtwork(any<Book>(), any()) }
      verify(exactly = 0) { taskEmitter.refreshSeriesLocalArtwork(any<String>(), any()) }

      localArtworkLifecycle.refreshLocalArtwork(book)
      localArtworkLifecycle.refreshLocalArtwork(droppedSeries)
      val artwork = sidecars.getValue(seriesDir.resolve("cover.jpg"))
      with(bookLifecycle.getThumbnail(book.id)!!) {
        assertThat(type).isEqualTo(ThumbnailBook.Type.SIDECAR)
        assertThat(fileSize).isEqualTo(artwork.size.toLong())
        assertThat(mediaType).isEqualTo("image/jpeg")
        assertThat(dimension.width).isGreaterThan(0)
        assertThat(bookLifecycle.getThumbnailBytesByThumbnailId(id)!!.bytes).isEqualTo(artwork)
      }
      assertThat(bookLifecycle.getThumbnailBytes(book.id)!!.bytes).isEqualTo(artwork)
      assertThat(bookLifecycle.getThumbnailBytes(book.id, 50)!!.bytes).isNotEmpty
      assertThat(seriesLifecycle.getThumbnailBytes(droppedSeries.id, "")).isEqualTo(artwork)
      assertThat(mylarSeriesProvider.getSeriesMetadata(droppedSeries)?.title).isNotBlank
    }
  }

  @Test
  fun `given sidecar changed or setting changed when encrypting sidecars then they are not replaced`() {
    val sidecars = dropWithSidecars()
    val changed = seriesDir.resolve("cover.jpg").apply { setLastModifiedTime(FileTime.from(Instant.now().plusSeconds(10))) }

    bookEncryptor.encryptSidecars(library.also { libraryLifecycle.updateLibrary(it.copy(encryptBooks = false)) })
    sidecars.forEach { (path, content) -> assertThat(path.readBytes()).isEqualTo(content) }

    libraryLifecycle.updateLibrary(library)
    bookEncryptor.encryptSidecars(library)
    assertThat(sidecars.keys.filterNot { bookFileReader.isEncrypted(it) }).containsExactly(changed)

    libraryContentLifecycle.scanRootFolder(library)
    bookEncryptor.encryptSidecars(library)
    assertEncrypted(changed)

    // decryption is refused while encryption is enabled
    bookEncryptor.decryptSidecars(library)
    sidecars.keys.forEach { assertEncrypted(it) }
  }

  @Test
  fun `given directory is a symbolic link when encrypting then files outside the library are not modified`() {
    val outside = root.resolve("outside").createDirectory()
    val files = listOf("archives/zip.zip" to "book.cbz", "hashpage/e-z.jpeg/1.jpg" to "book.jpg").map { (resource, name) -> source(resource).copyTo(outside.resolve(name)) }.associateWith { it.readBytes() }
    library.path.resolve("linked").createSymbolicLinkPointingTo(outside)
    libraryContentLifecycle.scanRootFolder(library)
    val book = bookRepository.findAll().single()
    assertThat(sidecarRepository.findAllByLibraryId(library.id)).hasSize(1)

    assertThat(bookEncryptor.getBooksToEncrypt(library)).isEmpty()
    bookEncryptor.encryptBook(book)
    bookEncryptor.encryptSidecars(library)

    files.forEach { (path, content) -> assertThat(path.readBytes()).isEqualTo(content) }
  }
}
