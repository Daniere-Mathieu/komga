package org.gotson.komga.interfaces.scheduler

import org.gotson.komga.domain.service.LibraryEncryptionLifecycle
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Profile
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

@Profile("!test")
@Component
class LibraryEncryptionController(
  private val libraryEncryptionLifecycle: LibraryEncryptionLifecycle,
) {
  @EventListener(ApplicationReadyEvent::class)
  fun synchronizeKeys() {
    libraryEncryptionLifecycle.synchronizeKeys()
  }
}
