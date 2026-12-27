package org.gotson.komga.infrastructure.search

import io.github.oshai.kotlinlogging.KotlinLogging
import org.apache.lucene.index.IndexFileNames
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

private val logger = KotlinLogging.logger {}

/**
 * Manages the key used to encrypt the Lucene index.
 *
 * The key is derived from the passphrase and a random salt. The salt is stored along the index,
 * with a verifier that is used to detect if the passphrase has changed.
 */
object LuceneIndexEncryption {
  const val METADATA_FILE = "komga-encryption"

  private const val ITERATIONS = 210_000
  private const val SALT_SIZE = 32
  private const val KEY_SIZE = 32
  private const val VERIFIER_SIZE = 32

  /**
   * Ensures that the content of the index [directory] matches the [passphrase].
   * An index that is not encrypted as expected is deleted, as it can be rebuilt from the database.
   *
   * @return the key to be used to encrypt the index, or null if [passphrase] is null
   */
  fun prepareIndex(
    directory: Path,
    passphrase: String?,
  ): ByteArray? {
    val metadataFile = directory.resolve(METADATA_FILE)

    if (passphrase == null) {
      if (metadataFile.exists()) {
        logger.info { "Search index is encrypted, but encryption is disabled. The index will be rebuilt" }
        deleteIndex(directory)
        metadataFile.deleteIfExists()
      }
      return null
    }

    if (metadataFile.exists()) {
      val metadata = metadataFile.readBytes()
      if (metadata.size == SALT_SIZE + VERIFIER_SIZE) {
        val (key, verifier) = derive(passphrase, metadata.copyOfRange(0, SALT_SIZE))
        if (MessageDigest.isEqual(verifier, metadata.copyOfRange(SALT_SIZE, metadata.size))) return key
      }
    }

    logger.info { "Search index is not encrypted with the current key. The index will be rebuilt" }
    deleteIndex(directory)
    val salt = ByteArray(SALT_SIZE).also { SecureRandom().nextBytes(it) }
    val (key, verifier) = derive(passphrase, salt)
    directory.createDirectories()
    val temporaryFile = directory.resolve("$METADATA_FILE.tmp")
    temporaryFile.writeBytes(salt + verifier)
    temporaryFile.moveTo(metadataFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    return key
  }

  private fun derive(
    passphrase: String,
    salt: ByteArray,
  ): Pair<ByteArray, ByteArray> {
    val derived =
      SecretKeyFactory
        .getInstance("PBKDF2WithHmacSHA512")
        .generateSecret(PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, (KEY_SIZE + VERIFIER_SIZE) * 8))
        .encoded
    return derived.copyOfRange(0, KEY_SIZE) to derived.copyOfRange(KEY_SIZE, derived.size)
  }

  // only delete files created by Lucene, in case the directory contains something else
  private fun deleteIndex(directory: Path) {
    if (!directory.isDirectory()) return
    directory
      .listDirectoryEntries()
      .filter { it.isRegularFile() && it.isIndexFile() }
      .forEach { it.deleteExisting() }
  }

  private fun Path.isIndexFile() =
    IndexFileNames.CODEC_FILE_PATTERN.matcher(name).matches() ||
      name.startsWith(IndexFileNames.SEGMENTS) ||
      name.startsWith(IndexFileNames.PENDING_SEGMENTS)
}
