package org.gotson.komga.domain.service

import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.domain.model.Library
import org.gotson.komga.domain.model.ProtectedLibraryKey
import org.gotson.komga.domain.model.makeLibrary
import org.gotson.komga.domain.persistence.LibraryKeyRepository
import org.gotson.komga.domain.persistence.LibraryRepository
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.gotson.komga.infrastructure.encryption.EncryptionKeys
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.gotson.komga.infrastructure.encryption.LibraryKeys
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val OLD = "the old passphrase"
private const val NEW = "the new passphrase"

class LibraryEncryptionLifecycleTest {
  @TempDir
  private lateinit var root: Path

  private lateinit var library: Library
  private lateinit var keyFile: Path

  private class InMemoryRepository : LibraryKeyRepository {
    val keys = linkedMapOf<String, ProtectedLibraryKey>()

    override fun findByIdOrNull(keyId: String) = keys[keyId]

    override fun findLastByLibraryIdOrNull(libraryId: String) = keys.values.lastOrNull { it.libraryId == libraryId }

    override fun findAll() = keys.values.toList()

    override fun save(key: ProtectedLibraryKey) {
      keys[key.id] = key
    }
  }

  private val repository = InMemoryRepository()

  @BeforeEach
  fun setup() {
    repository.keys.clear()
    library = makeLibrary(url = root.toUri().toURL()).copy(encryptBooks = true)
    keyFile = root.resolve(LibraryKey.KEY_FILE)
  }

  /**
   * Same as restarting Komga with another configuration
   */
  private fun start(
    current: String?,
    previous: String? = null,
    repository: LibraryKeyRepository = this.repository,
  ): LibraryEncryptionLifecycle {
    val properties =
      KomgaProperties().apply {
        encryption.key = current
        encryption.previousKey = previous
      }
    val libraryRepository = mockk<LibraryRepository> { every { findAll() } returns listOf(library) }
    return LibraryEncryptionLifecycle(LibraryKeys(EncryptionKeys(properties), repository), repository, libraryRepository)
  }

  @Test
  fun `given library when enabling encryption then key is stored in the library and in the database`() {
    start(OLD).enable(library)

    assertThat(root.listDirectoryEntries().map { it.name }).containsExactly(LibraryKey.KEY_FILE)
    assertThat(repository.keys.values.map { it.content }).containsExactly(keyFile.readText())
    assertThat(LibraryKey.unwrap(keyFile.readText(), OLD, "test")).isNotNull
  }

  @Test
  fun `given library with a key when enabling encryption again then key is kept`() {
    start(OLD).enable(library)
    val content = keyFile.readText()

    start(OLD).enable(library)
    // the library was added again to a new database
    val newRepository = InMemoryRepository()
    start(OLD, repository = newRepository).enable(library.copy(id = "new"))

    assertThat(repository.keys).hasSize(1)
    assertThat(newRepository.keys.keys).isEqualTo(repository.keys.keys)
    assertThat(LibraryKey.readId(keyFile.readText(), "test")).isEqualTo(LibraryKey.readId(content, "test"))
  }

  @Test
  fun `given no encryption key or wrong encryption key when enabling encryption then exception is thrown`() {
    assertThatThrownBy { start(null).enable(library) }.isInstanceOf(BookEncryptionException::class.java)
    assertThatThrownBy { start(null, OLD).enable(library) }.isInstanceOf(BookEncryptionException::class.java)
    assertThat(keyFile.exists()).isFalse

    start(OLD).enable(library)
    val content = keyFile.readText()

    assertThatThrownBy { start(NEW).enable(library) }.isInstanceOf(BookEncryptionException::class.java)
    assertThatThrownBy { start(NEW, repository = InMemoryRepository()).enable(library) }.isInstanceOf(BookEncryptionException::class.java)
    assertThat(keyFile.readText()).isEqualTo(content)
  }

  @Test
  fun `given deleted key file when synchronizing then it is restored from the database`() {
    start(OLD).enable(library)
    val content = keyFile.readText()
    root.resolve("series").createDirectory()
    keyFile.deleteExisting()

    val lifecycle = start(OLD)
    assertThat(lifecycle.getKeyForWriting(library)!!.id).isEqualTo(repository.keys.keys.single())
    lifecycle.synchronizeKey(library)

    assertThat(keyFile.readText()).isEqualTo(content)
  }

  @Test
  fun `given empty directory when synchronizing then key file is not written`() {
    start(OLD).enable(library)
    keyFile.deleteExisting()

    start(OLD).synchronizeKeys()

    assertThat(root.listDirectoryEntries()).isEmpty()
  }

  @Test
  fun `given key missing everywhere when writing then exception is thrown and no other key is generated`() {
    start(OLD).enable(library)
    root.resolve("series").createDirectory()
    keyFile.deleteExisting()
    repository.keys.clear()

    val lifecycle = start(OLD)
    lifecycle.synchronizeKeys()

    assertThatThrownBy { lifecycle.getKeyForWriting(library) }.isInstanceOf(BookEncryptionException::class.java)
    assertThat(keyFile.exists()).isFalse
    assertThat(repository.keys).isEmpty()
  }

  @Test
  fun `given new encryption key when synchronizing then keys are protected by the new one only`() {
    start(OLD).enable(library)
    val keyId = repository.keys.keys.single()

    start(NEW, OLD).synchronizeKeys()

    assertThat(LibraryKey.unwrap(keyFile.readText(), OLD, "test")).isNull()
    assertThat(LibraryKey.unwrap(keyFile.readText(), NEW, "test")!!.id).isEqualTo(keyId)
    assertThat(
      repository.keys.values
        .single()
        .content,
    ).isEqualTo(keyFile.readText())
    assertThat(start(NEW).getKeyForWriting(library)!!.id).isEqualTo(keyId)
  }

  @Test
  fun `given unavailable library when changing the encryption key then key file is updated later`() {
    start(OLD).enable(library)
    val content = keyFile.readText()
    root.resolve("series").createDirectory()
    keyFile.deleteExisting()
    val available = library
    library = library.copy(root = root.resolve("unmounted").toUri().toURL())
    start(NEW, OLD).synchronizeKeys()

    // the library is back with the old key file, and the old encryption key is not configured anymore
    library = available
    keyFile.writeText(content)
    val lifecycle = start(NEW)
    assertThat(lifecycle.getKeyForWriting(library)).isNotNull
    lifecycle.synchronizeKey(library)

    assertThat(LibraryKey.unwrap(keyFile.readText(), NEW, "test")).isNotNull
  }

  @Test
  fun `given library with a key file and a new database when synchronizing then key is saved in the database`() {
    start(OLD).enable(library)
    val newRepository = InMemoryRepository()

    start(OLD, repository = newRepository).synchronizeKeys()

    assertThat(newRepository.keys.keys).isEqualTo(repository.keys.keys)
  }

  @Test
  fun `given library with encryption disabled when writing then only replaced encrypted books stay encrypted`() {
    val lifecycle = start(OLD)
    lifecycle.enable(library)
    val encrypted = root.resolve("encrypted.cbz")
    lifecycle
      .getKeyForWriting(library)!!
      .encrypt(encrypted.outputStream())
      .use { it.write("content".toByteArray()) }
    val plain = root.resolve("plain.cbz").apply { writeText("content") }

    val disabled = library.copy(encryptBooks = false)
    assertThat(lifecycle.getKeyForWriting(disabled)).isNull()
    assertThat(lifecycle.getKeyForWriting(disabled, plain)).isNull()
    assertThat(lifecycle.getKeyForWriting(disabled, encrypted)!!.id).isEqualTo(repository.keys.keys.single())
    assertThat(lifecycle.getKeyForWriting(library, plain)).isNotNull
  }
}
