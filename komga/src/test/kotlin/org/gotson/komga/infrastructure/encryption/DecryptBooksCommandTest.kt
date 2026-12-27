package org.gotson.komga.infrastructure.encryption

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isRegularFile
import kotlin.io.path.moveTo
import kotlin.io.path.outputStream
import kotlin.io.path.pathString
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val PASSPHRASE = "a long enough passphrase"

class DecryptBooksCommandTest {
  @TempDir
  private lateinit var root: Path

  private lateinit var library: Path
  private lateinit var destination: Path
  private lateinit var keyFile: Path

  private val command = DecryptBooksCommand(mapOf("KOMGA_ENCRYPTION_KEY" to PASSPHRASE))

  @BeforeEach
  fun setup() {
    val key = LibraryKey.generate()
    library = root.resolve("library")
    destination = root.resolve("destination")
    listOf("series 1/book 1.cbz", "series 1/book 2.cbz", "series 2/book 1.epub").forEach {
      val book = library.resolve(it)
      book.parent.createDirectories()
      key.encrypt(book.outputStream()).use { stream -> stream.write(it.toByteArray()) }
      book.setLastModifiedTime(FileTime.fromMillis(1_000_000))
    }
    library.resolve("series 1/cover.jpg").writeText("cover")
    keyFile = library.resolve(LibraryKey.KEY_FILE).apply { writeBytes(key.wrap(PASSPHRASE)) }
  }

  private fun run(vararg args: Any) = command.run(args.map { it.toString() })

  private fun Path.content(): Map<String, String> =
    Files.walk(this).use { stream ->
      stream
        .filter { it.isRegularFile() }
        .toList()
        .associate { relativize(it).pathString to it.readBytes().contentToString() }
    }

  @Test
  fun `given library when decrypting then books are decrypted and source is untouched`() {
    val before = library.content()

    assertThat(run(library, destination)).isEqualTo(DecryptBooksCommand.SUCCESS)

    assertThat(destination.content().keys).containsExactlyInAnyOrder("series 1/book 1.cbz", "series 1/book 2.cbz", "series 2/book 1.epub")
    assertThat(destination.resolve("series 1/book 2.cbz").readText()).isEqualTo("series 1/book 2.cbz")
    assertThat(destination.resolve("series 1/book 2.cbz").getLastModifiedTime().toMillis()).isEqualTo(1_000_000)
    assertThat(library.content()).isEqualTo(before)
  }

  @Test
  fun `given a single book when decrypting then key is found in the parent directories`() {
    assertThat(run(library.resolve("series 1/book 1.cbz"), destination)).isEqualTo(DecryptBooksCommand.SUCCESS)

    assertThat(destination.content().keys).containsExactly("book 1.cbz")
  }

  @Test
  fun `given key file stored elsewhere when decrypting then it can be specified`() {
    val copy = root.resolve("backup of key")
    keyFile.moveTo(copy)

    assertThat(run(library, destination)).isEqualTo(DecryptBooksCommand.FAILURE)
    assertThat(run(library, "--library-key", copy, destination)).isEqualTo(DecryptBooksCommand.SUCCESS)

    assertThat(destination.content()).hasSize(3)
  }

  @Test
  fun `given corrupted book and existing files when decrypting then other books are decrypted and nothing is overwritten`() {
    val corrupted = library.resolve("series 1/book 1.cbz")
    corrupted.writeBytes(corrupted.readBytes().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
    destination
      .resolve("series 1")
      .createDirectories()
      .resolve("book 2.cbz")
      .writeText("existing")

    assertThat(run(library, destination)).isEqualTo(DecryptBooksCommand.FAILURE)

    assertThat(destination.content().keys).containsExactlyInAnyOrder("series 1/book 2.cbz", "series 2/book 1.epub")
    assertThat(destination.resolve("series 1/book 2.cbz").readText()).isEqualTo("existing")
  }

  @Test
  fun `given invalid arguments or passphrase when decrypting then nothing is done`() {
    assertThat(run()).isEqualTo(DecryptBooksCommand.INVALID)
    assertThat(run(library)).isEqualTo(DecryptBooksCommand.INVALID)
    assertThat(run(root.resolve("missing"), destination)).isEqualTo(DecryptBooksCommand.INVALID)
    assertThat(run(library, library.resolve("decrypted"))).isEqualTo(DecryptBooksCommand.INVALID)
    val link = Files.createSymbolicLink(root.resolve("link"), library)
    assertThat(run(library, link.resolve("decrypted"))).isEqualTo(DecryptBooksCommand.INVALID)
    assertThat(run(library, destination, "--library-key")).isEqualTo(DecryptBooksCommand.INVALID)
    assertThat(run(library, destination, "--unknown")).isEqualTo(DecryptBooksCommand.INVALID)
    listOf(emptyMap(), mapOf("KOMGA_ENCRYPTION_KEY" to "the wrong passphrase")).forEach {
      assertThat(DecryptBooksCommand(it).run(listOf(library.pathString, destination.pathString))).isEqualTo(DecryptBooksCommand.INVALID)
    }

    assertThat(destination.exists()).isFalse
  }
}
