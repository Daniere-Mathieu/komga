package org.gotson.komga.infrastructure.datasource

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.gotson.komga.domain.model.ConfigurationException
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.gotson.komga.infrastructure.encryption.EncryptionKeys
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import org.sqlite.SQLiteException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeBytes

private const val MARKER = "PLAINTEXT_MARKER"

// contains characters that have a meaning in SQL or in URI
private const val KEY1 = "it's a k\u00e9y & 100% s#cret? +1"
private const val KEY2 = "another long enough key"

class SqliteEncryptionTest {
  @TempDir
  private lateinit var root: Path

  private lateinit var file: Path

  @BeforeEach
  fun setup() {
    file = root.resolve("dir with 100% 'special' #chars?").createDirectories().resolve("database.sqlite")
  }

  private fun keys(
    current: String? = null,
    previous: String? = null,
  ) = EncryptionKeys(
    KomgaProperties().apply {
      encryption.key = current
      encryption.previousKey = previous
    },
  )

  private fun connect(
    key: String?,
    path: Path = file,
  ): Connection =
    SQLiteDataSource()
      .apply {
        url = "jdbc:sqlite:$path"
        if (key != null) SqliteEncryption.configure(this, key)
        setJournalMode("WAL")
      }.connection

  private fun create(key: String?) =
    connect(key).use { connection ->
      connection.createStatement().use {
        it.execute("create table test (id integer primary key, value varchar)")
        it.execute("with recursive n(i) as (select 1 union all select i + 1 from n where i < 1000) insert into test select i, '$MARKER' || i from n")
      }
    }

  private fun count(key: String?) =
    connect(key).use { connection ->
      connection.createStatement().use { it.executeQuery("select count(*) from test where value like '$MARKER%'").getInt(1) }
    }

  private fun Path.containsMarker() = String(readBytes(), Charsets.ISO_8859_1).contains(MARKER)

  private fun assertNothingLeftBehind() = assertThat(file.parent.listDirectoryEntries().map { it.name }).containsExactly(file.name)

  @Test
  fun `given missing database when preparing then nothing is created`() {
    SqliteEncryption.prepareDatabase(file, keys(KEY1))

    assertThat(file.exists()).isFalse
  }

  @Test
  fun `given new encrypted database when writing then neither the database nor the WAL are readable`() {
    connect(KEY1).use { connection ->
      connection.createStatement().use {
        it.execute("create table test (value varchar)")
        it.execute("insert into test values ('$MARKER')")
      }

      val wal = file.resolveSibling("${file.name}-wal")
      assertThat(wal.readBytes()).isNotEmpty
      assertThat(wal.containsMarker()).isFalse
    }

    assertThat(file.containsMarker()).isFalse
    assertThat(count(KEY1)).isEqualTo(1)
  }

  @Test
  fun `given plaintext database when preparing with a key then database is encrypted`() {
    create(null)
    file.setPosixFilePermissions(PosixFilePermissions.fromString("rw-------"))
    assertThat(file.containsMarker()).isTrue

    SqliteEncryption.prepareDatabase(file, keys(KEY1))

    assertThat(file.containsMarker()).isFalse
    assertThat(count(KEY1)).isEqualTo(1000)
    assertThat(PosixFilePermissions.toString(file.getPosixFilePermissions())).isEqualTo("rw-------")
    assertThatThrownBy { connect(null) }.isInstanceOf(SQLiteException::class.java)
    assertNothingLeftBehind()
  }

  @Test
  fun `given plaintext database with a different page size when preparing with a key then database is encrypted`() {
    connect(null).use { connection ->
      connection.createStatement().use {
        it.execute("pragma journal_mode = delete")
        it.execute("pragma page_size = 8192")
        it.execute("vacuum")
      }
    }
    create(null)

    SqliteEncryption.prepareDatabase(file, keys(KEY1))

    assertThat(count(KEY1)).isEqualTo(1000)
  }

  @Test
  fun `given plaintext database with data in the WAL when preparing with a key then all data is encrypted`() {
    create(null)
    val copy = root.resolve("copy").createDirectories().resolve("database.sqlite")
    // copy while the connection is open, to simulate a crash
    connect(null).use { connection ->
      connection.createStatement().use { it.execute("insert into test values (1001, '${MARKER}1001')") }
      listOf("", "-wal").forEach { copy.resolveSibling(copy.name + it).writeBytes(file.resolveSibling(file.name + it).readBytes()) }
    }
    file = copy

    SqliteEncryption.prepareDatabase(file, keys(KEY1))

    assertNothingLeftBehind()
    assertThat(count(KEY1)).isEqualTo(1001)
  }

  @Test
  fun `given database in use when preparing with a key then it fails and database is untouched`() {
    create(null)

    connect(null).use {
      it.createStatement().use { statement -> statement.executeQuery("select * from test").next() }
      assertThatThrownBy { SqliteEncryption.prepareDatabase(file, keys(KEY1)) }
    }

    assertThat(count(null)).isEqualTo(1000)
    assertNothingLeftBehind()
  }

  @Test
  fun `given symbolic link when preparing with a key then target is encrypted`() {
    create(null)
    val link = root.resolve("link.sqlite").createSymbolicLinkPointingTo(file)

    SqliteEncryption.prepareDatabase(link, keys(KEY1))

    assertThat(link.isSymbolicLink()).isTrue
    assertThat(count(KEY1)).isEqualTo(1000)
  }

  @Test
  fun `given encrypted database when preparing with the same key then database is untouched`() {
    create(KEY1)
    val before = file.readBytes()

    SqliteEncryption.prepareDatabase(file, keys(KEY1))

    assertThat(file.readBytes()).isEqualTo(before)
  }

  @Test
  fun `given encrypted database when preparing with a new key and the previous key then key is changed`() {
    create(KEY1)

    SqliteEncryption.prepareDatabase(file, keys(KEY2, KEY1))

    assertThat(count(KEY2)).isEqualTo(1000)
    assertThatThrownBy { connect(KEY1) }.isInstanceOf(SQLiteException::class.java)

    // the previous key can be left in the configuration
    SqliteEncryption.prepareDatabase(file, keys(KEY2, KEY1))
    assertThat(count(KEY2)).isEqualTo(1000)
  }

  @Test
  fun `given encrypted database when preparing with only the previous key then database is decrypted`() {
    create(KEY1)

    SqliteEncryption.prepareDatabase(file, keys(null, KEY1))

    assertThat(file.containsMarker()).isTrue
    assertThat(count(null)).isEqualTo(1000)
  }

  @Test
  fun `given encrypted database when preparing without the right key then exception is thrown and database is untouched`() {
    create(KEY1)
    val before = file.readBytes()

    listOf(keys(), keys(KEY2), keys(null, KEY2), keys(KEY2, KEY2)).forEach {
      assertThatThrownBy { SqliteEncryption.prepareDatabase(file, it) }.isInstanceOf(ConfigurationException::class.java)
    }

    assertThat(file.readBytes()).isEqualTo(before)
  }
}
