package org.gotson.komga.infrastructure.datasource

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class SqliteUdfDataSourceTest {
  @Test
  fun `given built-in regexp function when using regexp then the custom function is used`() {
    val dataSource = SqliteUdfDataSource().apply { url = "jdbc:sqlite::memory:" }

    dataSource.connection.use { connection ->
      connection.createStatement().use {
        // case insensitivity and lookahead are not supported by the built-in function
        assertThat(it.executeQuery("select 'The Batman' regexp '^the (?=bat)'").getInt(1)).isEqualTo(1)
        assertThat(it.executeQuery("select 'The Batman' regexp '^bat'").getInt(1)).isEqualTo(0)
      }
    }
  }
}
