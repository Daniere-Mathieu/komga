package org.gotson.komga.infrastructure.encryption

import io.github.oshai.kotlinlogging.KotlinLogging
import org.gotson.komga.domain.model.CodedException
import org.gotson.komga.domain.model.ConfigurationException
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import java.io.IOException
import java.nio.channels.Channels
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.setLastModifiedTime

private val logger = KotlinLogging.logger {}

/**
 * Command line tool to decrypt books to another directory, without starting Komga.
 *
 * It only needs the books, the library key file, and the passphrase, so that books can always be recovered.
 * The source is never modified, and existing files are never overwritten.
 */
class DecryptBooksCommand(
  private val environment: Map<String, String> = System.getenv(),
) {
  /**
   * @return the exit code: [SUCCESS], [FAILURE] if some books could not be decrypted, or [INVALID] if nothing could be done
   */
  fun run(args: List<String>): Int {
    val (source, destination, libraryKeyFile) =
      try {
        parse(args)
      } catch (e: IllegalArgumentException) {
        logger.error { "${e.message}\n$USAGE" }
        return INVALID
      }

    val libraryKeys =
      try {
        loadKeys(source, libraryKeyFile)
      } catch (e: CodedException) {
        logger.error { e.message }
        return INVALID
      } catch (e: ConfigurationException) {
        logger.error { e.message }
        return INVALID
      }

    return decrypt(source, destination, libraryKeys)
  }

  private data class Arguments(
    val source: Path,
    val destination: Path,
    val libraryKeyFile: Path?,
  )

  private fun parse(args: List<String>): Arguments {
    val optionIndex = args.indexOf(LIBRARY_KEY_OPTION)
    val libraryKeyFile = if (optionIndex >= 0) requireNotNull(args.getOrNull(optionIndex + 1)) { "Missing value for $LIBRARY_KEY_OPTION" } else null
    val paths = args.filterIndexed { index, _ -> optionIndex < 0 || index !in optionIndex..optionIndex + 1 }
    require(paths.size == 2 && paths.none { it.startsWith("--") }) { "Invalid arguments" }

    val source = Path(paths[0]).toAbsolutePath().normalize()
    val destination = Path(paths[1]).toAbsolutePath().normalize()
    require(source.exists()) { "Source does not exist: $source" }
    require(!destination.exists() || destination.isDirectory()) { "Destination is not a directory: $destination" }
    require(!destination.resolveLinks().startsWith(source.toRealPath())) { "Destination cannot be inside the source: $destination" }
    return Arguments(source, destination, libraryKeyFile?.let { Path(it) })
  }

  /**
   * Resolves symbolic links, even if the path doesn't exist yet
   */
  private fun Path.resolveLinks(): Path {
    val existing = generateSequence(this) { it.parent }.first { it.exists() }
    return existing.toRealPath().resolve(existing.relativize(this)).normalize()
  }

  private fun loadKeys(
    source: Path,
    libraryKeyFile: Path?,
  ): LibraryKeys {
    val properties =
      KomgaProperties().apply {
        encryption.key = environment["KOMGA_ENCRYPTION_KEY"]
        encryption.keyFile = environment["KOMGA_ENCRYPTION_KEYFILE"]
      }
    val libraryKeys = LibraryKeys(EncryptionKeys(properties))
    if (!libraryKeys.hasPassphrase) throw ConfigurationException("The encryption key must be set with the environment variable KOMGA_ENCRYPTION_KEY or KOMGA_ENCRYPTION_KEYFILE")
    // fail early if the passphrase is wrong
    (libraryKeyFile ?: libraryKeys.findKeyFiles(source).firstOrNull())?.let { libraryKeys.load(it) }
    return libraryKeys
  }

  private fun decrypt(
    source: Path,
    destination: Path,
    libraryKeys: LibraryKeys,
  ): Int {
    var decrypted = 0
    var skipped = 0
    var notEncrypted = 0
    var failed = 0

    Files.walkFileTree(
      source,
      setOf(FileVisitOption.FOLLOW_LINKS),
      Int.MAX_VALUE,
      object : SimpleFileVisitor<Path>() {
        override fun visitFile(
          file: Path,
          attrs: BasicFileAttributes,
        ): FileVisitResult {
          if (!attrs.isRegularFile || file.name == LibraryKey.KEY_FILE) return FileVisitResult.CONTINUE
          try {
            val keyId = LibraryKey.readIdFromBook(file)
            val target = if (file == source) destination.resolve(file.name) else destination.resolve(source.relativize(file))
            when {
              keyId == null -> {
                notEncrypted++
              }

              target.exists() -> {
                // files are complete if they exist, as they are renamed once decrypted
                logger.info { "Already exists, skipping: $target" }
                skipped++
              }

              else -> {
                decryptBook(file, target, libraryKeys.getKey(file, keyId))
                logger.info { "Decrypted: $target" }
                decrypted++
              }
            }
          } catch (e: IOException) {
            logger.error { "Could not decrypt: $file (${e.javaClass.simpleName}: ${e.message})" }
            failed++
          } catch (e: CodedException) {
            logger.error { "${e.message}" }
            failed++
          }
          return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(
          file: Path,
          exc: IOException,
        ): FileVisitResult {
          logger.error { "Could not access: $file (${exc.javaClass.simpleName})" }
          failed++
          return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(
          dir: Path,
          exc: IOException?,
        ): FileVisitResult {
          if (exc != null) {
            logger.error { "Could not list all files of: $dir (${exc.javaClass.simpleName})" }
            failed++
          }
          return FileVisitResult.CONTINUE
        }
      },
    )

    logger.info { "Done. Decrypted: $decrypted, already existing: $skipped, not encrypted and not copied: $notEncrypted, failed: $failed" }
    return if (failed > 0) FAILURE else SUCCESS
  }

  private fun decryptBook(
    source: Path,
    target: Path,
    key: LibraryKey,
  ) {
    target.parent.createDirectories()
    val temporaryFile = target.resolveSibling("${target.name}.komga-partial")
    try {
      key.open(source).use { channel ->
        temporaryFile.outputStream(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { Channels.newInputStream(channel).copyTo(it, 65_536) }
        if (temporaryFile.fileSize() != channel.size()) throw IOException("Decrypted file is not complete")
      }
      temporaryFile.setLastModifiedTime(source.getLastModifiedTime())
      temporaryFile.moveTo(target, StandardCopyOption.ATOMIC_MOVE)
    } finally {
      temporaryFile.deleteIfExists()
    }
  }

  companion object {
    const val NAME = "decrypt-books"
    const val SUCCESS = 0
    const val FAILURE = 1
    const val INVALID = 2

    private const val LIBRARY_KEY_OPTION = "--library-key"
    private const val USAGE =
      "Usage: $NAME <source> <destination> [$LIBRARY_KEY_OPTION <file>]\n" +
        "  <source>         an encrypted book, or a directory containing encrypted books\n" +
        "  <destination>    the directory to write the decrypted books to\n" +
        "  $LIBRARY_KEY_OPTION    the library key file, if '${LibraryKey.KEY_FILE}' is not in the source or its parent directories\n" +
        "The encryption key must be set with the environment variable KOMGA_ENCRYPTION_KEY or KOMGA_ENCRYPTION_KEYFILE"
  }
}
