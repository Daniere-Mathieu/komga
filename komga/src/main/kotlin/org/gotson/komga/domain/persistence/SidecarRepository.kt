package org.gotson.komga.domain.persistence

import org.gotson.komga.domain.model.Sidecar
import org.gotson.komga.domain.model.SidecarStored
import java.net.URL
import java.time.LocalDateTime

interface SidecarRepository {
  fun findAll(): Collection<SidecarStored>

  fun findAllByLibraryId(libraryId: String): Collection<SidecarStored>

  fun save(
    libraryId: String,
    sidecar: Sidecar,
  )

  fun updateLastModifiedTime(
    url: URL,
    lastModifiedTime: LocalDateTime,
  )

  fun deleteByLibraryIdAndUrls(
    libraryId: String,
    urls: Collection<URL>,
  )

  fun deleteByLibraryId(libraryId: String)

  fun countGroupedByLibraryId(): Map<String, Int>
}
