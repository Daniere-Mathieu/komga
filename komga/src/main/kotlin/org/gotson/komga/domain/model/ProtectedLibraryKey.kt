package org.gotson.komga.domain.model

/**
 * The key used to encrypt the books of a library, protected by the encryption key.
 *
 * @property content identical to the content of the key file stored in the library
 */
data class ProtectedLibraryKey(
  val id: String,
  val libraryId: String,
  val content: String,
) {
  override fun toString(): String = "ProtectedLibraryKey(id='$id', libraryId='$libraryId')"
}
