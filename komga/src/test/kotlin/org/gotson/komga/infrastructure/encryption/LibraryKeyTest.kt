package org.gotson.komga.infrastructure.encryption

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.domain.model.BookEncryptionException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.nio.channels.Channels
import java.nio.file.Path
import kotlin.io.path.fileSize
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.random.Random

class LibraryKeyTest {
  @TempDir
  private lateinit var root: Path

  private val key = LibraryKey.generate()

  private fun encrypt(content: ByteArray): Path = root.resolve("book.cbz").apply { key.encrypt(outputStream()).use { it.write(content) } }

  private fun decrypt(book: Path): ByteArray = key.open(book).use { Channels.newInputStream(it).readBytes() }

  // the first segment contains 65455 bytes, the others 65520 bytes
  @ParameterizedTest
  @ValueSource(ints = [0, 1, 65_454, 65_455, 65_456, 65_536, 130_974, 130_975, 130_976, 500_000])
  fun `given content when encrypting then it can be decrypted and size can be computed`(size: Int) {
    val content = Random.nextBytes(size)

    val book = encrypt(content)

    assertThat(decrypt(book)).isEqualTo(content)
    assertThat(LibraryKey.originalSize(book.fileSize())).isEqualTo(size.toLong())
    assertThat(LibraryKey.readIdFromBook(book)).isEqualTo(key.id)
  }

  @Test
  fun `given encrypted book when any part is altered then it cannot be read`() {
    val book = encrypt(Random.nextBytes(100_000))
    val original = book.readBytes()

    // version, key identifier, salt, content of the first segment, end of the last segment
    listOf(8, 10, 30, 1_000, original.size - 1).forEach { index ->
      book.writeBytes(original.copyOf().also { it[index] = (it[index] + 1).toByte() })
      if (index > 24) {
        assertThatThrownBy { decrypt(book) }.isInstanceOf(IOException::class.java)
      } else if (index == 8) {
        assertThatThrownBy { LibraryKey.readIdFromBook(book) }.isInstanceOf(BookEncryptionException::class.java)
      } else {
        assertThat(LibraryKey.readIdFromBook(book)).isNotEqualTo(key.id)
      }
    }

    // truncated at the end of a segment
    book.writeBytes(original.copyOf(65_536))
    assertThatThrownBy { decrypt(book) }.isInstanceOf(IOException::class.java)
  }

  @Test
  fun `given files that are not encrypted when reading key then it is null`() {
    listOf(ByteArray(0), "KOMGA".toByteArray(), Random.nextBytes(100)).forEach {
      assertThat(LibraryKey.readIdFromBook(root.resolve("file").apply { writeBytes(it) })).isNull()
    }
  }

  @Test
  fun `given key file when reading it then the right passphrase is needed`() {
    val book = encrypt("content".toByteArray())
    val keyFile = root.resolve(LibraryKey.KEY_FILE).apply { writeText(key.wrap("the passphrase")) }

    assertThat(LibraryKey.readId(keyFile.readText(), "test")).isEqualTo(key.id)
    assertThat(LibraryKey.unwrap(keyFile.readText(), "another passphrase", "test")).isNull()
    val unwrapped = LibraryKey.unwrap(keyFile.readText(), "the passphrase", "test")!!
    assertThat(unwrapped.open(book).use { Channels.newInputStream(it).readBytes() }.decodeToString()).isEqualTo("content")
  }

  @Test
  fun `given invalid key file when reading it then exception is thrown`() {
    listOf("", "{}", "not json", key.wrap("the passphrase").replace("\"version\" : 1", "\"version\" : 2")).forEach {
      assertThatThrownBy { LibraryKey.unwrap(it, "the passphrase", "test") }.isInstanceOf(BookEncryptionException::class.java)
    }
  }
}
