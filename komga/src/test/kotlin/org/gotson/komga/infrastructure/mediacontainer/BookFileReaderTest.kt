package org.gotson.komga.infrastructure.mediacontainer

import org.apache.commons.validator.routines.ISBNValidator
import org.apache.tika.config.TikaConfig
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.domain.model.BookWithMedia
import org.gotson.komga.domain.model.Media
import org.gotson.komga.domain.service.FileSystemScanner
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.gotson.komga.infrastructure.hash.Hasher
import org.gotson.komga.infrastructure.image.ImageAnalyzer
import org.gotson.komga.infrastructure.image.ImageType
import org.gotson.komga.infrastructure.koreader.KoreaderHasher
import org.gotson.komga.infrastructure.mediacontainer.divina.DivinaExtractor
import org.gotson.komga.infrastructure.mediacontainer.divina.RarExtractor
import org.gotson.komga.infrastructure.mediacontainer.divina.ZipExtractor
import org.gotson.komga.infrastructure.mediacontainer.pdf.PdfExtractor
import org.gotson.komga.infrastructure.metadata.epub.EpubMetadataProvider
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.FileSystemResource
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.fileSize
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val PASSPHRASE = "a long enough passphrase"

class BookFileReaderTest {
  @TempDir
  private lateinit var root: Path

  private lateinit var plainLibrary: Path
  private lateinit var encryptedLibrary: Path
  private val key = LibraryKey.generate()

  private val reader = bookFileReader(PASSPHRASE)
  private val contentDetector = ContentDetector(TikaConfig(), reader)

  @BeforeEach
  fun setup() {
    plainLibrary = root.resolve("plain").createDirectories()
    encryptedLibrary = root.resolve("encrypted").createDirectories()
    encryptedLibrary.resolve(LibraryKey.KEY_FILE).writeText(key.wrap(PASSPHRASE))
  }

  /**
   * @return the original and the encrypted book
   */
  private fun prepare(resource: String): Pair<Path, Path> {
    val original = ClassPathResource(resource).file.toPath()
    val plain = original.copyTo(plainLibrary.resolve(original.name))
    val encrypted = encryptedLibrary.resolve("series").createDirectories().resolve(original.name)
    key.encrypt(encrypted.outputStream()).use { it.write(original.readBytes()) }
    return plain to encrypted
  }

  @ParameterizedTest
  @ValueSource(strings = ["archives/zip.zip", "archives/zip-bzip2.zip", "archives/epub3.epub", "archives/rar4.rar", "archives/rar4-solid.rar", "archives/rar5.rar", "archives/rar5-solid.rar"])
  fun `given encrypted archive when reading it then content is the same as the original`(resource: String) {
    val (plain, encrypted) = prepare(resource)
    val extractor: DivinaExtractor =
      if (resource.endsWith("rar"))
        RarExtractor(contentDetector, ImageAnalyzer(), reader)
      else
        ZipExtractor(contentDetector, ImageAnalyzer(), reader)

    assertThat(contentDetector.detectMediaType(encrypted)).isEqualTo(contentDetector.detectMediaType(plain))

    val entries = extractor.getEntries(plain, true)
    assertThat(entries).isNotEmpty
    assertThat(extractor.getEntries(encrypted, true)).isEqualTo(entries)
    assertThat(entries).allSatisfy {
      assertThat(extractor.getEntryStream(encrypted, it.name)).isEqualTo(extractor.getEntryStream(plain, it.name))
    }
  }

  @Test
  fun `given encrypted pdf when reading it then content is the same as the original`() {
    val (plain, encrypted) = prepare("pdf/komga.pdf")
    val extractor = PdfExtractor(ImageType.JPEG, 500F, reader)

    assertThat(contentDetector.detectMediaType(encrypted)).isEqualTo("application/pdf")
    assertThat(extractor.getPages(encrypted, true)).isEqualTo(extractor.getPages(plain, true))
    assertThat(extractor.getPageContentAsImage(encrypted, 1).bytes).isEqualTo(extractor.getPageContentAsImage(plain, 1).bytes)
    assertThat(extractor.getPageContentAsPdf(encrypted, 1).bytes).isNotEmpty
  }

  @Test
  fun `given encrypted epub when getting metadata then it is the same as the original`() {
    val (plain, encrypted) = prepare("epub/The Incomplete Theft - Ralph Burke.epub")
    val provider = EpubMetadataProvider(ISBNValidator(true), reader)
    val scanner = FileSystemScanner(emptyList(), emptyList(), reader)

    fun getMetadata(path: Path) = provider.getBookMetadataFromBook(BookWithMedia(scanner.scanFile(path)!!, Media(Media.Status.READY, mediaType = "application/epub+zip")))

    assertThat(getMetadata(plain)?.title).isNotBlank
    assertThat(getMetadata(encrypted)).isEqualTo(getMetadata(plain))
  }

  @Test
  fun `given encrypted book when hashing then hashes are the same as the original`() {
    val (plain, encrypted) = prepare("epub/The Incomplete Theft - Ralph Burke.epub")

    assertThat(Hasher(reader).computeHash(encrypted)).isEqualTo(Hasher(reader).computeHash(plain))
    assertThat(KoreaderHasher(reader).computeHash(encrypted)).isEqualTo(KoreaderHasher(reader).computeHash(plain))
  }

  @Test
  fun `given encrypted book when downloading or scanning then content and size are those of the original`() {
    val (plain, encrypted) = prepare("archives/zip.zip")

    val resource = reader.getResource(encrypted)
    assertThat(resource.exists()).isTrue
    assertThat(resource.filename).isEqualTo("zip.zip")
    assertThat(resource.contentLength()).isEqualTo(plain.fileSize())
    assertThat(resource.inputStream.use { it.readBytes() }).isEqualTo(plain.readBytes())
    assertThat(reader.getResource(plain)).isInstanceOf(FileSystemResource::class.java)

    val scanner = FileSystemScanner(emptyList(), emptyList(), reader)
    assertThat(encrypted.fileSize()).isNotEqualTo(plain.fileSize())
    assertThat(scanner.scanFile(encrypted)!!.fileSize).isEqualTo(plain.fileSize())
    val books =
      scanner
        .scanRootFolder(encryptedLibrary)
        .series.values
        .flatten()
    assertThat(books.map { it.fileSize }).containsExactly(plain.fileSize())
  }

  @Test
  fun `given key cannot be obtained when reading encrypted book then exception is thrown`() {
    val (_, encrypted) = prepare("archives/zip.zip")

    fun assertFails(reader: BookFileReader) {
      assertThat(reader.isEncrypted(encrypted)).isTrue
      listOf<() -> Any>(
        { ContentDetector(TikaConfig(), reader).detectMediaType(encrypted) },
        { Hasher(reader).computeHash(encrypted) },
        { reader.getResource(encrypted).contentLength() },
      ).forEach { assertThatThrownBy { it() }.isInstanceOf(BookEncryptionException::class.java) }
    }

    assertFails(bookFileReader(null))
    assertFails(bookFileReader("another long passphrase"))

    encryptedLibrary.resolve(LibraryKey.KEY_FILE).deleteExisting()
    assertFails(bookFileReader(PASSPHRASE))
  }

  @Test
  fun `given missing file when reading then original exceptions are kept`() {
    val missing = root.resolve("missing.cbz")

    assertThat(reader.isEncrypted(missing)).isFalse
    assertThat(reader.getResource(missing).exists()).isFalse
    assertThatThrownBy { reader.openZip(missing) }.isInstanceOf(NoSuchFileException::class.java)
    assertThatThrownBy { reader.openStream(missing) }.isInstanceOf(NoSuchFileException::class.java)
  }
}
