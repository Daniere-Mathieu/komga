package org.gotson.komga.infrastructure.util

import org.apache.commons.compress.archivers.zip.ZipFile
import org.gotson.komga.domain.model.EntryNotFoundException
import org.gotson.komga.infrastructure.mediacontainer.BookFileReader
import java.io.InputStream
import java.nio.file.Path

fun ZipFile.getEntryInputStream(entryName: String): InputStream? = this.getEntry(entryName)?.let { entry -> this.getInputStream(entry) }

fun ZipFile.getEntryBytes(entryName: String): ByteArray? = this.getEntry(entryName)?.let { entry -> this.getInputStream(entry).use { it.readBytes() } }

fun BookFileReader.getZipEntryBytes(
  path: Path,
  entryName: String,
): ByteArray {
  // fast path. Only read central directory record and try to find entry in it
  val bytes =
    openZip(path) {
      setUseUnicodeExtraFields(true)
      setIgnoreLocalFileHeader(true)
    }.use { it.getEntryBytes(entryName) }
  if (bytes != null) return bytes

  // slow path. Entry with that name wasn't in central directory record
  // Iterate each entry and, if present, set name from Unicode extra field in local file header
  return openZip(path) {
    setUseUnicodeExtraFields(true)
    setIgnoreLocalFileHeader(false)
  }.use {
    it.getEntryBytes(entryName)
      ?: throw EntryNotFoundException("Entry does not exist: $entryName")
  }
}
