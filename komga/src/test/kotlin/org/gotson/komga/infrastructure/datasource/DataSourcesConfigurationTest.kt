package org.gotson.komga.infrastructure.datasource

import org.assertj.core.api.Assertions.assertThat
import org.gotson.komga.infrastructure.configuration.KomgaProperties
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import javax.sql.DataSource
import kotlin.io.path.Path
import kotlin.io.path.readBytes

class DataSourcesConfigurationTest {
  @SpringBootTest
  @Nested
  inner class WalMode(
    @Autowired private val dataSourceRW: DataSource,
    @Autowired @Qualifier("sqliteDataSourceRO") private val dataSourceRO: DataSource,
    @Autowired @Qualifier("tasksDataSourceRW") private val tasksDataSourceRW: DataSource,
    @Autowired @Qualifier("tasksDataSourceRO") private val tasksDataSourceRO: DataSource,
  ) {
    @Test
    fun `given wal mode when autoriwiring beans then bean instances are different between RW and RO`() {
      assertThat(dataSourceRW).isNotSameAs(dataSourceRO)
      assertThat(tasksDataSourceRW).isNotSameAs(tasksDataSourceRO)
    }
  }

  @SpringBootTest(properties = ["komga.encryption.key=a long enough encryption key"])
  @Nested
  inner class Encrypted(
    @Autowired private val komgaProperties: KomgaProperties,
  ) {
    @Test
    fun `given encryption key when application is started then all databases are encrypted`() {
      val files = with(komgaProperties) { listOf(database, tasksDb, sessionsDb).map { Path(it.file) } }

      assertThat(files).allSatisfy {
        assertThat(it).isNotEmptyFile
        assertThat(String(it.readBytes(), Charsets.ISO_8859_1)).doesNotStartWith("SQLite format 3").doesNotContain("CREATE TABLE")
      }
    }
  }

  @SpringBootTest
  @ActiveProfiles("test", "memorydb")
  @Nested
  inner class MemoryMode(
    @Autowired private val dataSourceRW: DataSource,
    @Autowired @Qualifier("sqliteDataSourceRO") private val dataSourceRO: DataSource,
    @Autowired @Qualifier("tasksDataSourceRW") private val tasksDataSourceRW: DataSource,
    @Autowired @Qualifier("tasksDataSourceRO") private val tasksDataSourceRO: DataSource,
  ) {
    @Test
    fun `given wal mode when autoriwiring beans then bean instances are the same between RW and RO`() {
      assertThat(dataSourceRW).isSameAs(dataSourceRO)
      assertThat(tasksDataSourceRW).isSameAs(tasksDataSourceRO)
    }
  }
}
