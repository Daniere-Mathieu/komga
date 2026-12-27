package org.gotson.komga.infrastructure.mediacontainer

import io.mockk.every
import io.mockk.spyk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.domain.model.BookEncryptionException
import org.gotson.komga.infrastructure.encryption.LibraryKey
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.file.Path
import kotlin.io.path.appendBytes
import kotlin.io.path.inputStream
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random

class BookFileWriterTest {
  @TempDir
  private lateinit var root: Path

  private val key = LibraryKey.generate()
  private val content = Random.nextBytes(300_000)

  @Test
  fun `given book modified while it is encrypted then it is not replaced`() {
    val book = root.resolve("book.cbz").apply { writeBytes(content) }
    val reader =
      spyk(bookFileReader()) {
        every { openStream(book) } answers {
          val stream = content.inputStream()
          book.appendBytes(byteArrayOf(1))
          stream
        }
      }

    assertThatThrownBy { BookFileWriter(reader).rewrite(book, key) }.isInstanceOf(BookEncryptionException::class.java)

    assertThat(book.readBytes()).isEqualTo(content + 1)
    assertThat(root.listDirectoryEntries()).containsExactly(book)
  }

  @Test
  fun `given read error when encrypting then book is not replaced and temporary file is deleted`() {
    val book = root.resolve("book.cbz").apply { writeBytes(content) }
    val failing =
      object : InputStream() {
        override fun read(): Int = throw IOException("disk error")
      }
    val reader = spyk(bookFileReader()) { every { openStream(book) } answers { SequenceInputStream(book.inputStream(), failing) } }

    assertThatThrownBy { BookFileWriter(reader).rewrite(book, key) }.isInstanceOf(IOException::class.java)

    assertThat(book.readBytes()).isEqualTo(content)
    assertThat(root.listDirectoryEntries()).containsExactly(book)
  }

  @Test
  fun `given temporary file left by an interruption when encrypting again then it is replaced`() {
    val book = root.resolve("book.cbz").apply { writeBytes(content) }
    val writer = BookFileWriter(bookFileReader())
    val leftover = writer.copyToTemporaryFile(book, book, key)
    leftover.writeBytes(Random.nextBytes(1_000_000))

    writer.rewrite(book, key)

    assertThat(root.listDirectoryEntries()).containsExactly(book)
    assertThat(LibraryKey.originalSize(book.readBytes().size.toLong())).isEqualTo(content.size.toLong())
  }
}
