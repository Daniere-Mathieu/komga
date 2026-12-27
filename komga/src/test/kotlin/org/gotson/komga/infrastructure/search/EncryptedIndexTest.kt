package org.gotson.komga.infrastructure.search

import org.apache.lucene.analysis.standard.StandardAnalyzer
import org.apache.lucene.document.Document
import org.apache.lucene.document.Field
import org.apache.lucene.document.TextField
import org.apache.lucene.index.DirectoryReader
import org.apache.lucene.index.IndexWriter
import org.apache.lucene.index.IndexWriterConfig
import org.apache.lucene.index.Term
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.search.TermQuery
import org.apache.lucene.store.ByteBuffersDirectory
import org.apache.lucene.store.Directory
import org.apache.lucene.store.FSDirectory
import org.apache.lucene.store.IOContext
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.stream.IntStream
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.random.Random

private const val MARKER = "plaintextmarker"
private const val KEY1 = "a long enough passphrase"
private const val KEY2 = "another long enough passphrase"

class EncryptedIndexTest {
  @TempDir
  private lateinit var root: Path

  private fun open(passphrase: String?): Directory {
    val key = LuceneIndexEncryption.prepareIndex(root, passphrase)
    return FSDirectory.open(root).let { if (key != null) EncryptedDirectory(it, key) else it }
  }

  private fun write(directory: Directory) =
    IndexWriter(directory, IndexWriterConfig(StandardAnalyzer())).use { writer ->
      repeat(500) {
        writer.addDocument(Document().apply { add(TextField("title", "$MARKER number$it", Field.Store.YES)) })
        // create multiple segments
        if (it % 100 == 0) writer.commit()
      }
      writer.forceMerge(1)
    }

  private fun search(
    directory: Directory,
    text: String,
  ) = DirectoryReader.open(directory).use { IndexSearcher(it).count(TermQuery(Term("title", text))) }

  private fun containsMarker() = root.listDirectoryEntries().filter { it.isRegularFile() }.any { String(it.readBytes(), Charsets.ISO_8859_1).contains(MARKER) }

  @Test
  fun `given encryption when indexing then index is searchable after reopening and is not readable`() {
    open(KEY1).use { write(it) }

    open(KEY1).use {
      assertThat(search(it, MARKER)).isEqualTo(500)
      assertThat(search(it, "number42")).isEqualTo(1)
    }
    assertThat(containsMarker()).isFalse
  }

  @Test
  fun `given index when changing the encryption then index is discarded and other files are kept`() {
    root.resolve("other.txt").writeText("other")
    root.resolve("directory").createDirectories()

    // null to KEY1 encrypts, KEY1 to KEY2 changes the key, KEY2 to null removes encryption
    listOf(null, KEY1, KEY2, null).forEach { passphrase ->
      open(passphrase).use {
        assertThat(DirectoryReader.indexExists(it)).isFalse
        write(it)
        assertThat(search(it, MARKER)).isEqualTo(500)
      }
      assertThat(containsMarker()).isEqualTo(passphrase == null)
      assertThat(root.resolve(LuceneIndexEncryption.METADATA_FILE).exists()).isEqualTo(passphrase != null)
    }

    assertThat(root.listDirectoryEntries().map { it.name }).contains("other.txt", "directory")
  }

  @Test
  fun `given encrypted file when reading at random positions from multiple threads then content is correct`() {
    val directory = EncryptedDirectory(ByteBuffersDirectory(), Random.nextBytes(32))
    val sizes = listOf(0, 1, 4000, 4096, 8192, 100_000)

    assertThat(sizes).allSatisfy { size ->
      val content = Random.nextBytes(size)
      directory.createOutput("file$size", IOContext.DEFAULT).use { it.writeBytes(content, size) }

      assertThat(directory.fileLength("file$size")).isEqualTo(size.toLong())
      directory.openInput("file$size", IOContext.DEFAULT).use { input ->
        assertThat(ByteArray(size).also { input.readBytes(it, 0, size) }).isEqualTo(content)
        assertThatThrownBy { input.readByte() }.isInstanceOf(IOException::class.java)

        IntStream.range(0, 200).parallel().forEach {
          val from = Random.nextInt(size + 1)
          val to = Random.nextInt(from, size + 1)
          val slice = input.slice("slice", from.toLong(), (to - from).toLong())
          val read = ByteArray(to - from).also { slice.readBytes(it, 0, it.size) }
          assertThat(read).isEqualTo(content.copyOfRange(from, to))
        }
      }
    }
  }

  @Test
  fun `given encrypted file when it is altered then reading fails`() {
    open(KEY1).use { directory ->
      directory.createOutput("file", IOContext.DEFAULT).use { it.writeString(MARKER) }

      val file = root.resolve("file")
      file.writeBytes(file.readBytes().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })

      assertThatThrownBy { directory.openInput("file", IOContext.DEFAULT).use { it.readString() } }.isInstanceOf(IOException::class.java)
    }
  }
}
