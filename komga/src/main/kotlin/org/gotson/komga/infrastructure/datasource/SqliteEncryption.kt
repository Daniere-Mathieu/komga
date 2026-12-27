package org.gotson.komga.infrastructure.datasource

import io.github.oshai.kotlinlogging.KotlinLogging
import org.gotson.komga.domain.model.ConfigurationException
import org.gotson.komga.infrastructure.encryption.EncryptionKeys
import org.sqlite.SQLiteConfig.TempStore
import org.sqlite.SQLiteDataSource
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException
import org.sqlite.mc.SQLiteMCSqlCipherConfig
import java.net.URLEncoder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.sql.Connection
import kotlin.io.path.createFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileAttributesViewOrNull
import kotlin.io.path.fileSize
import kotlin.io.path.inputStream
import kotlin.io.path.moveTo
import kotlin.io.path.name

private val logger = KotlinLogging.logger {}

/**
 * Encryption of SQLite databases, using the SQLCipher 4 format: AES-256 with HMAC-SHA512 for each page.
 * The encryption key is derived from the passphrase and a random salt, which is stored in the database file.
 *
 * Encrypted databases can be opened with any SQLCipher 4 compatible tool, using the default settings.
 */
object SqliteEncryption {
  private val PLAINTEXT_HEADER = "SQLite format 3\u0000".toByteArray()

  /**
   * Configures the [dataSource] to use the [key].
   * This overwrites the existing configuration of the [dataSource].
   */
  fun configure(
    dataSource: SQLiteDataSource,
    key: String,
  ) {
    dataSource.config = SQLiteMCSqlCipherConfig.getV4Defaults().withKey(key).build()
    // the journal and WAL are encrypted, but temporary files are not
    dataSource.config.setTempStore(TempStore.MEMORY)
  }

  /**
   * Ensures that the database [file] can be opened with the current key.
   * The database will be encrypted, encrypted with another key, or decrypted, if necessary.
   *
   * This must be called before any connection is made to the database.
   *
   * @throws ConfigurationException if the database is encrypted, and none of the keys can open it
   */
  fun prepareDatabase(
    file: Path,
    keys: EncryptionKeys,
  ) {
    if (!file.exists() || file.fileSize() == 0L) return

    if (isPlaintext(file)) {
      if (keys.current != null) {
        logger.info { "Encrypting database: $file" }
        convert(file, null, keys.current)
      }
      return
    }

    if (keys.current != null && canOpen(file, keys.current)) return

    if (keys.previous != null && canOpen(file, keys.previous)) {
      if (keys.current != null)
        logger.info { "Changing the encryption key of database: $file" }
      else
        logger.warn { "Removing the encryption of database: $file" }
      convert(file, keys.previous, keys.current)
      return
    }

    val message =
      if (keys.current == null && keys.previous == null)
        "The database is encrypted, but no encryption key is configured: $file"
      else
        "The database cannot be opened with the configured encryption key, the key is wrong or the file is corrupted: $file"
    logger.error { message }
    throw ConfigurationException(message)
  }

  private fun isPlaintext(file: Path): Boolean = file.inputStream().use { it.readNBytes(PLAINTEXT_HEADER.size) }.contentEquals(PLAINTEXT_HEADER)

  private fun canOpen(
    file: Path,
    key: String,
  ): Boolean =
    try {
      connect(file, key).close()
      true
    } catch (e: SQLiteException) {
      if (e.resultCode != SQLiteErrorCode.SQLITE_NOTADB) throw e
      false
    }

  /**
   * Rewrites the database to a new file, which then replaces the original.
   * The original is left untouched if anything fails.
   */
  private fun convert(
    file: Path,
    fromKey: String?,
    toKey: String?,
  ) {
    // resolve symbolic links, so that the target is replaced and not the link
    val source = file.toRealPath()
    val destination = source.resolveSibling("${source.name}.converting")
    try {
      destination.deleteIfExists()
      destination.createFile()
      source.fileAttributesViewOrNull<PosixFileAttributeView>()?.let {
        destination.fileAttributesViewOrNull<PosixFileAttributeView>()?.setPermissions(it.readAttributes().permissions())
      }

      connect(source, fromKey).use { connection ->
        // prevent any other process from writing to the database during the conversion
        connection.querySingle("PRAGMA locking_mode = EXCLUSIVE")
        // merge the WAL in the database file, this fails if the database is in use
        val journalMode = connection.querySingle("PRAGMA journal_mode = DELETE")
        check(journalMode == "delete") { "Could not get exclusive access to database: $source" }
        connection.createStatement().use { it.execute("PRAGMA temp_store = MEMORY") }
        // the default page size of SQLCipher 4
        connection.createStatement().use { it.execute("PRAGMA page_size = 4096") }

        val parameters = if (toKey != null) "cipher=sqlcipher&legacy=4&key=${uriEncode(toKey)}" else "key="
        connection.prepareStatement("VACUUM INTO ?").use {
          it.setString(1, "${destination.toUri()}?$parameters")
          it.execute()
        }
      }

      connect(destination, toKey).use {
        val result = it.querySingle("PRAGMA integrity_check")
        check(result == "ok") { "Integrity check failed after conversion of database: $source, $result" }
      }
      check(isPlaintext(destination) == (toKey == null)) { "Unexpected format after conversion of database: $source" }

      FileChannel.open(destination, StandardOpenOption.WRITE).use { it.force(true) }
      destination.moveTo(source, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
      destination.deleteIfExists()
    }
    logger.info { "Database converted: $file" }
  }

  private fun connect(
    file: Path,
    key: String?,
  ): Connection =
    // use the custom datasource, as VACUUM requires any custom collation used by the database
    SqliteUdfDataSource()
      .apply {
        url = "jdbc:sqlite:$file"
        if (key != null) configure(this, key)
      }.connection

  private fun Connection.querySingle(sql: String): String? =
    createStatement().use { statement ->
      statement.executeQuery(sql).use { if (it.next()) it.getString(1) else null }
    }

  private fun uriEncode(value: String) = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
}
