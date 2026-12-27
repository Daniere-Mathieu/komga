package org.gotson.komga.domain.persistence

import org.gotson.komga.domain.model.ProtectedLibraryKey

interface LibraryKeyRepository {
  fun findByIdOrNull(keyId: String): ProtectedLibraryKey?

  /**
   * Finds the last key added for a library
   */
  fun findLastByLibraryIdOrNull(libraryId: String): ProtectedLibraryKey?

  fun findAll(): Collection<ProtectedLibraryKey>

  fun save(key: ProtectedLibraryKey)
}
