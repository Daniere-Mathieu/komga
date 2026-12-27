package org.gotson.komga.infrastructure.search

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import org.apache.lucene.store.BufferedIndexInput
import org.apache.lucene.store.Directory
import org.apache.lucene.store.FilterDirectory
import org.apache.lucene.store.IOContext
import org.apache.lucene.store.IndexInput
import org.apache.lucene.store.IndexOutput
import org.apache.lucene.store.OutputStreamIndexOutput
import java.io.EOFException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel

private const val SEGMENT_SIZE = 4096
private const val BUFFER_SIZE = 4096
private val NO_ASSOCIATED_DATA = ByteArray(0)

/**
 * A Lucene [Directory] that encrypts the content of all the files it stores in the [delegate].
 * File names are not encrypted.
 *
 * Files are encrypted with AES-256-GCM in small segments, so they can be read at random positions.
 * Each file uses its own key, derived from the [key] and a random salt.
 */
class EncryptedDirectory(
  delegate: Directory,
  key: ByteArray,
) : FilterDirectory(delegate) {
  private val streamingAead = AesGcmHkdfStreaming(key, "HmacSha256", 32, SEGMENT_SIZE, 0)

  override fun createOutput(
    name: String,
    context: IOContext,
  ): IndexOutput = encrypt(`in`.createOutput(name, context))

  override fun createTempOutput(
    prefix: String,
    suffix: String,
    context: IOContext,
  ): IndexOutput = encrypt(`in`.createTempOutput(prefix, suffix, context))

  override fun openInput(
    name: String,
    context: IOContext,
  ): IndexInput {
    val input = `in`.openInput(name, context)
    try {
      val channel = streamingAead.newSeekableDecryptingChannel(IndexInputChannel(input), NO_ASSOCIATED_DATA)
      return DecryptingIndexInput("EncryptedIndexInput($input)", channel)
    } catch (e: Exception) {
      input.close()
      throw e
    }
  }

  override fun fileLength(name: String): Long = openInput(name, IOContext.READONCE).use { it.length() }

  private fun encrypt(output: IndexOutput): IndexOutput {
    try {
      val stream = streamingAead.newEncryptingStream(IndexOutputStream(output), NO_ASSOCIATED_DATA)
      return OutputStreamIndexOutput("EncryptedIndexOutput($output)", output.name, stream, BUFFER_SIZE)
    } catch (e: Exception) {
      output.close()
      throw e
    }
  }

  private class DecryptingIndexInput(
    description: String,
    private val channel: SeekableByteChannel,
  ) : BufferedIndexInput(description, BUFFER_SIZE) {
    private val length = channel.size()
    private var isClone = false

    override fun length(): Long = length

    override fun readInternal(buffer: ByteBuffer) {
      // the channel is shared with the clones, which can be used by other threads
      synchronized(channel) {
        channel.position(filePointer)
        while (buffer.hasRemaining()) {
          if (channel.read(buffer) < 0) throw EOFException("read past EOF: $this")
        }
      }
    }

    override fun seekInternal(pos: Long) {
      if (pos > length) throw EOFException("read past EOF: pos=$pos vs length=$length: $this")
    }

    override fun clone(): BufferedIndexInput = (super.clone() as DecryptingIndexInput).apply { isClone = true }

    override fun close() {
      if (!isClone) channel.close()
    }
  }

  private class IndexOutputStream(
    private val output: IndexOutput,
  ) : OutputStream() {
    override fun write(b: Int) = output.writeByte(b.toByte())

    override fun write(
      b: ByteArray,
      off: Int,
      len: Int,
    ) = output.writeBytes(b, off, len)

    override fun close() = output.close()
  }

  private class IndexInputChannel(
    private val input: IndexInput,
  ) : SeekableByteChannel {
    private var open = true

    override fun read(dst: ByteBuffer): Int {
      val remaining = input.length() - input.filePointer
      if (remaining <= 0) return -1
      val bytes = ByteArray(minOf(dst.remaining().toLong(), remaining).toInt())
      input.readBytes(bytes, 0, bytes.size)
      dst.put(bytes)
      return bytes.size
    }

    override fun position(): Long = input.filePointer

    override fun position(newPosition: Long): SeekableByteChannel = apply { input.seek(newPosition) }

    override fun size(): Long = input.length()

    override fun isOpen(): Boolean = open

    override fun close() {
      open = false
      input.close()
    }

    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()

    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
  }
}
