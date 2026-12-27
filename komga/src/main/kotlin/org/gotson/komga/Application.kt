package org.gotson.komga

import org.gotson.komga.infrastructure.encryption.DecryptBooksCommand
import org.gotson.komga.infrastructure.util.checkTempDirectory
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@EnableScheduling
class Application

fun main(args: Array<String>) {
  // the Docker image adds its own arguments before
  val decryptBooks = args.indexOf(DecryptBooksCommand.NAME)
  if (decryptBooks >= 0) {
    System.exit(DecryptBooksCommand().run(args.drop(decryptBooks + 1)))
    return
  }

  checkTempDirectory()

  System.setProperty("org.jooq.no-logo", "true")
  System.setProperty("org.jooq.no-tips", "true")

  runApplication<Application>(*args)
}
